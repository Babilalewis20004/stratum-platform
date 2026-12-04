package com.ledger.reconciliation;

import com.ledger.common.Cursor;
import com.ledger.common.LedgerExceptions.InvalidRequestException;
import com.ledger.common.Page;
import com.ledger.reconciliation.ReconciliationTypes.ImportResult;
import com.ledger.reconciliation.ReconciliationTypes.ReconciliationEvent;
import com.ledger.reconciliation.ReconciliationTypes.RunSummary;
import com.ledger.reconciliation.ReconciliationTypes.Settlement;
import com.ledger.reconciliation.ReconciliationTypes.SettlementStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.security.Principal;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1")
public class SettlementController {

    private final SettlementImportService imports;
    private final SettlementStore store;
    private final MatchingEngine engine;
    private final ResolutionService resolutions;

    public SettlementController(SettlementImportService imports, SettlementStore store, MatchingEngine engine,
                                ResolutionService resolutions) {
        this.imports = imports;
        this.store = store;
        this.engine = engine;
        this.resolutions = resolutions;
    }

    public record ImportResponse(ImportResult importResult, RunSummary matching) {
    }

    public record ManualMatchRequest(@NotNull UUID transactionId, @NotNull Long expectedVersion,
                                     @Size(max = 500) String note) {
    }

    public record WriteOffRequest(@NotNull Long expectedVersion, @NotNull @Size(min = 1, max = 500) String note) {
    }

    /**
     * Uploads a bank settlement CSV with header
     * {@code external_reference,ledger_reference,currency,amount_minor_units,settlement_date}
     * ({@code ledger_reference} optional), then runs matching.
     */
    @PostMapping(path = "/settlements/imports", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ImportResponse> importCsv(@RequestParam String source, @RequestPart MultipartFile file,
                                                    Principal principal) throws IOException {
        if (file.isEmpty()) {
            throw new InvalidRequestException("file is empty");
        }
        ImportResult result;
        try (InputStream in = file.getInputStream()) {
            result = imports.importCsv(source, file.getOriginalFilename(), in, principal.getName());
        }
        // Separate transaction: the import is committed even if matching later fails.
        RunSummary matching = engine.run();
        return ResponseEntity.created(URI.create("/api/v1/settlements/imports/" + result.importId()))
                .body(new ImportResponse(result, matching));
    }

    @GetMapping("/settlements/imports/{id}")
    public ImportResult getImport(@PathVariable UUID id) {
        return store.getImport(id);
    }

    /** Settlements oldest-first; filter with e.g. {@code ?status=UNMATCHED&status=DISCREPANCY} for the work queue. */
    @GetMapping("/settlements")
    public Page<Settlement> list(@RequestParam(required = false) List<SettlementStatus> status,
                                 @RequestParam(required = false) Integer limit,
                                 @RequestParam(required = false) String cursor) {
        Set<SettlementStatus> statuses = status == null || status.isEmpty()
                ? EnumSet.noneOf(SettlementStatus.class) : EnumSet.copyOf(status);
        return store.page(statuses, Cursor.decode(cursor), Page.clampLimit(limit));
    }

    @GetMapping("/settlements/{id}")
    public Settlement get(@PathVariable UUID id) {
        return store.get(id);
    }

    @GetMapping("/settlements/{id}/events")
    public List<ReconciliationEvent> events(@PathVariable UUID id) {
        return store.events(id);
    }

    @PostMapping("/settlements/{id}/match")
    public Settlement match(@PathVariable UUID id, @Valid @RequestBody ManualMatchRequest req, Principal principal) {
        return resolutions.manualMatch(id, req.transactionId(), req.expectedVersion(), req.note(), principal.getName());
    }

    @PostMapping("/settlements/{id}/write-off")
    public Settlement writeOff(@PathVariable UUID id, @Valid @RequestBody WriteOffRequest req, Principal principal) {
        return resolutions.writeOff(id, req.expectedVersion(), req.note(), principal.getName());
    }

    /** Re-runs matching, e.g. after ledger postings that arrived later than their settlements. */
    @PostMapping("/reconciliation/runs")
    public RunSummary run() {
        return engine.run();
    }
}
