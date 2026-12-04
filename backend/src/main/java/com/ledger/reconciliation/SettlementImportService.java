package com.ledger.reconciliation;

import com.ledger.common.LedgerExceptions.ConflictException;
import com.ledger.common.LedgerExceptions.InvalidRequestException;
import com.ledger.reconciliation.ReconciliationTypes.Channel;
import com.ledger.reconciliation.ReconciliationTypes.ImportResult;
import com.ledger.reconciliation.ReconciliationTypes.IncomingSettlement;
import com.ledger.reconciliation.ReconciliationTypes.RowError;
import com.ledger.reconciliation.ReconciliationTypes.Settlement;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Ingests bank settlements from CSV files and webhooks. Ingestion is idempotent: a line whose
 * (source, external_reference) is already stored is counted as a duplicate, not re-inserted.
 * Invalid CSV rows are rejected individually with a reason; valid rows still import.
 */
@Service
public class SettlementImportService {

    public static final List<String> REQUIRED_COLUMNS =
            List.of("external_reference", "currency", "amount_minor_units", "settlement_date");
    public static final String OPTIONAL_LEDGER_REFERENCE = "ledger_reference";

    private static final Pattern SOURCE = Pattern.compile("[A-Z0-9_]{1,50}");

    private final SettlementStore store;
    private final ReconciliationProperties props;

    public SettlementImportService(SettlementStore store, ReconciliationProperties props) {
        this.store = store;
        this.props = props;
    }

    public record WebhookResult(UUID settlementId, boolean duplicate) {
    }

    @Transactional
    public ImportResult importCsv(String source, String fileName, InputStream content, String actor) {
        requireValidSource(source);
        Set<String> currencies = store.knownCurrencies();
        UUID importId = store.createImport(source, Channel.CSV, fileName, actor);

        int total = 0;
        int accepted = 0;
        int duplicates = 0;
        List<RowError> errors = new ArrayList<>();

        CSVFormat format = CSVFormat.DEFAULT.builder()
                .setHeader()
                .setSkipHeaderRecord(true)
                .setTrim(true)
                .setIgnoreEmptyLines(true)
                .get();
        try (Reader reader = new InputStreamReader(content, StandardCharsets.UTF_8);
             CSVParser parser = format.parse(reader)) {
            List<String> header = parser.getHeaderNames();
            List<String> missing = REQUIRED_COLUMNS.stream().filter(c -> !header.contains(c)).toList();
            if (!missing.isEmpty()) {
                throw new InvalidRequestException("CSV header is missing required columns " + missing
                        + "; expected " + REQUIRED_COLUMNS + " plus optional " + OPTIONAL_LEDGER_REFERENCE);
            }
            boolean hasLedgerRef = header.contains(OPTIONAL_LEDGER_REFERENCE);

            for (CSVRecord record : parser) {
                total++;
                if (total > props.maxCsvRows()) {
                    throw new InvalidRequestException("file has more than " + props.maxCsvRows() + " rows; split it");
                }
                int row = (int) record.getRecordNumber();
                try {
                    IncomingSettlement s = parseRow(record, hasLedgerRef, currencies);
                    if (store.insertIfNew(importId, source, s, actor).isPresent()) {
                        accepted++;
                    } else {
                        duplicates++;
                    }
                } catch (RowException e) {
                    errors.add(new RowError(row, e.getMessage()));
                }
            }
        } catch (IOException | UncheckedIOException | IllegalStateException | IllegalArgumentException e) {
            throw new InvalidRequestException("unreadable CSV: " + e.getMessage());
        }

        store.finishImport(importId, total, accepted, duplicates, errors);
        return store.getImport(importId);
    }

    /**
     * Stores one settlement pushed by a bank. A re-delivery of the same event is acknowledged
     * as a duplicate; the same reference with DIFFERENT content is a conflict worth a human look.
     */
    @Transactional
    public WebhookResult ingestWebhook(String source, IncomingSettlement s) {
        requireValidSource(source);
        if (!store.knownCurrencies().contains(s.currency())) {
            throw new InvalidRequestException("unsupported currency " + s.currency());
        }
        Optional<Settlement> existing = store.findBySourceAndReference(source, s.externalReference());
        if (existing.isPresent()) {
            return duplicateOrConflict(existing.get(), s);
        }
        String actor = "webhook:" + source;
        UUID importId = store.createImport(source, Channel.WEBHOOK, null, actor);
        Optional<UUID> id = store.insertIfNew(importId, source, s, actor);
        store.finishImport(importId, 1, id.isPresent() ? 1 : 0, id.isPresent() ? 0 : 1, List.of());
        if (id.isEmpty()) {
            // Lost a race with a concurrent delivery of the same event.
            return duplicateOrConflict(store.findBySourceAndReference(source, s.externalReference()).orElseThrow(), s);
        }
        return new WebhookResult(id.get(), false);
    }

    private static WebhookResult duplicateOrConflict(Settlement stored, IncomingSettlement incoming) {
        boolean same = stored.amountMinorUnits() == incoming.amountMinorUnits()
                && stored.currency().equals(incoming.currency())
                && stored.settlementDate().equals(incoming.settlementDate())
                && Objects.equals(stored.ledgerReference(), incoming.ledgerReference());
        if (!same) {
            throw new ConflictException("external reference " + incoming.externalReference()
                    + " was already received with different details");
        }
        return new WebhookResult(stored.id(), true);
    }

    private static void requireValidSource(String source) {
        if (source == null || !SOURCE.matcher(source).matches()) {
            throw new InvalidRequestException("source must match " + SOURCE.pattern());
        }
    }

    private static IncomingSettlement parseRow(CSVRecord r, boolean hasLedgerRef, Set<String> currencies) {
        if (!r.isConsistent()) {
            throw new RowException("wrong number of columns");
        }
        String externalRef = r.get("external_reference");
        if (externalRef.isEmpty() || externalRef.length() > 100) {
            throw new RowException("external_reference must be 1-100 characters");
        }
        String ledgerRef = hasLedgerRef ? r.get(OPTIONAL_LEDGER_REFERENCE) : "";
        if (ledgerRef.length() > 64) {
            throw new RowException("ledger_reference must be at most 64 characters");
        }
        String currency = r.get("currency");
        if (!currencies.contains(currency)) {
            throw new RowException("unsupported currency '" + currency + "'");
        }
        long amount;
        try {
            amount = Long.parseLong(r.get("amount_minor_units"));
        } catch (NumberFormatException e) {
            throw new RowException("amount_minor_units must be an integer number of minor units");
        }
        if (amount <= 0) {
            throw new RowException("amount_minor_units must be positive");
        }
        LocalDate date;
        try {
            date = LocalDate.parse(r.get("settlement_date"));
        } catch (DateTimeParseException e) {
            throw new RowException("settlement_date must be YYYY-MM-DD");
        }
        return new IncomingSettlement(externalRef, ledgerRef.isEmpty() ? null : ledgerRef, currency, amount, date);
    }

    private static final class RowException extends RuntimeException {
        RowException(String message) {
            super(message, null, false, false);
        }
    }
}
