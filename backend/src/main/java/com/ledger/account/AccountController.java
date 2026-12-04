package com.ledger.account;

import com.ledger.common.Cursor;
import com.ledger.common.Page;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/accounts")
public class AccountController {

    private final AccountService service;
    private final AccountQueries queries;

    public AccountController(AccountService service, AccountQueries queries) {
        this.service = service;
        this.queries = queries;
    }

    /** All accounts, newest first. Pass the returned {@code nextCursor} to fetch the next page. */
    @GetMapping
    public Page<AccountQueries.AccountSummary> list(@RequestParam(required = false) Integer limit,
                                                    @RequestParam(required = false) String cursor) {
        return queries.list(Cursor.decode(cursor), Page.clampLimit(limit));
    }

    /** The account's ledger entries (its audit trail), newest first. */
    @GetMapping("/{id}/entries")
    public Page<AccountQueries.StatementLine> entries(@PathVariable UUID id,
                                                      @RequestParam(required = false) Integer limit,
                                                      @RequestParam(required = false) String cursor) {
        return queries.entries(id, Cursor.decode(cursor), Page.clampLimit(limit));
    }

    public record CreateAccountRequest(
            @NotBlank @Size(max = 200) String ownerName,
            @NotNull AccountType accountType,
            @NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
            Boolean allowNegative) {  // optional; defaults to false

        boolean allowNegativeOrDefault() {
            return Boolean.TRUE.equals(allowNegative);
        }
    }

    public record AccountResponse(
            UUID id,
            String ownerName,
            AccountType accountType,
            String currency,
            long balanceMinorUnits,
            boolean allowNegative,
            OffsetDateTime createdAt) {

        static AccountResponse from(Account a) {
            return new AccountResponse(a.getId(), a.getOwnerName(), a.getAccountType(), a.getCurrency(),
                    a.getBalanceMinorUnits(), a.isAllowNegative(), a.getCreatedAt());
        }
    }

    @PostMapping
    public ResponseEntity<AccountResponse> create(@Valid @RequestBody CreateAccountRequest req) {
        Account a = service.create(req.ownerName(), req.accountType(), req.currency(), req.allowNegativeOrDefault());
        return ResponseEntity.created(URI.create("/api/v1/accounts/" + a.getId())).body(AccountResponse.from(a));
    }

    @GetMapping("/{id}")
    public AccountResponse get(@PathVariable UUID id) {
        return AccountResponse.from(service.get(id));
    }
}
