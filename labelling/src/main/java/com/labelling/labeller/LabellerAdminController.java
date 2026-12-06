package com.labelling.labeller;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Operators register labellers; each gets an API key, shown once. */
@RestController
@RequestMapping("/admin/labellers")
public class LabellerAdminController {

    public record CreateLabeller(@NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9 ._-]{0,99}") String name) {}

    public record CreatedLabeller(UUID id, String name, OffsetDateTime createdAt, String apiKey) {}

    private final LabellerStore labellers;

    public LabellerAdminController(LabellerStore labellers) {
        this.labellers = labellers;
    }

    @PostMapping
    public ResponseEntity<CreatedLabeller> create(@Valid @RequestBody CreateLabeller body) {
        LabellerStore.Created c = labellers.create(body.name().strip());
        Labeller l = c.labeller();
        return ResponseEntity.created(URI.create("/admin/labellers/" + l.id()))
                .body(new CreatedLabeller(l.id(), l.name(), l.createdAt(), c.apiKey()));
    }

    @GetMapping
    public List<Labeller> list() {
        return labellers.list();
    }

    public record LedgerAccount(@jakarta.validation.constraints.NotNull UUID accountId) {}

    /** The ledger account a labeller is paid into. */
    @org.springframework.web.bind.annotation.PutMapping("/{id}/ledger-account")
    public Labeller ledgerAccount(@org.springframework.web.bind.annotation.PathVariable UUID id, @Valid @RequestBody LedgerAccount body) {
        return labellers.setLedgerAccount(id, body.accountId());
    }
}
