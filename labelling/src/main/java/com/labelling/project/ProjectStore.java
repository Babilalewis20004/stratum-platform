package com.labelling.project;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class ProjectStore {

    public record NewProject(String name, Project.Kind kind, List<String> labels, Integer overlap, String instructions) {}

    /** Per-line problems in an import; nothing is imported when there are any. */
    public static class InvalidImportException extends RuntimeException {
        private final List<String> errors;

        InvalidImportException(List<String> errors) {
            super(errors.size() + " invalid line" + (errors.size() == 1 ? "" : "s") + "; nothing was imported.");
            this.errors = errors;
        }

        public List<String> errors() {
            return errors;
        }
    }

    public static class NameTakenException extends RuntimeException {
        NameTakenException(String name) {
            super("A project named '" + name + "' already exists.");
        }
    }

    public record ImportResult(int imported, int alreadyPresent) {}

    public record Stats(long items, long open, long complete, long annotations, long activeLeases, long labellers) {}

    private static final Pattern LABEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9 _-]{0,49}");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9 ._-]{0,99}");
    private static final String COLUMNS = "id, name, kind, labels::text as labels, overlap, instructions, created_at";

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Clock clock;

    public ProjectStore(JdbcClient jdbc, JsonMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    public Project create(NewProject p) {
        List<String> problems = new ArrayList<>();
        if (p.name() == null || !NAME.matcher(p.name()).matches()) {
            problems.add("name: 1 to 100 letters, digits, spaces, '.', '_' or '-', starting with a letter or digit");
        }
        if (p.kind() == null) {
            problems.add("kind: CLASSIFICATION or SPANS");
        }
        List<String> labels = p.labels() == null ? List.of() : p.labels();
        if (labels.size() < 2 || labels.size() > 50) {
            problems.add("labels: between 2 and 50");
        }
        Set<String> seen = new HashSet<>();
        for (String l : labels) {
            if (l == null || !LABEL.matcher(l).matches()) {
                problems.add("labels: '" + l + "' must be 1 to 50 letters, digits, spaces, '_' or '-'");
            } else if (!seen.add(l)) {
                problems.add("labels: '" + l + "' appears twice");
            }
        }
        int overlap = p.overlap() == null ? 1 : p.overlap();
        if (overlap < 1 || overlap > 10) {
            problems.add("overlap: between 1 and 10");
        }
        if (p.instructions() != null && p.instructions().length() > 10000) {
            problems.add("instructions: at most 10000 characters");
        }
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", problems));
        }
        UUID id = UUID.randomUUID();
        try {
            jdbc.sql("insert into projects (id, name, kind, labels, overlap, instructions, created_at) values (?, ?, ?, cast(? as jsonb), ?, ?, ?)")
                    .params(id, p.name(), p.kind().name(), json.writeValueAsString(labels), overlap, p.instructions(),
                            Timestamp.from(clock.instant()))
                    .update();
        } catch (DuplicateKeyException e) {
            throw new NameTakenException(p.name());
        }
        return get(id);
    }

    public Project get(UUID id) {
        return jdbc.sql("select " + COLUMNS + " from projects where id = ?").param(id).query(this::map).optional()
                .orElseThrow(() -> new NoSuchElementException("No project " + id + "."));
    }

    public List<Project> list() {
        return jdbc.sql("select " + COLUMNS + " from projects order by created_at desc").query(this::map).list();
    }

    /**
     * Imports JSON Lines, one item per line: {@code {"externalId": "...", "text": "..."}}. All or
     * nothing: if any line is invalid, nothing is imported and every problem is reported. An item
     * whose externalId is already in the project with the same text is skipped, so a file can be
     * imported again safely; the same externalId with a different text is an error.
     */
    @Transactional
    public ImportResult importItems(UUID projectId, String body, int max) {
        get(projectId);
        record Line(int number, String externalId, String text) {}
        List<Line> lines = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        Set<String> idsInFile = new HashSet<>();
        String[] raw = body == null ? new String[0] : body.split("\r?\n");
        for (int n = 0; n < raw.length; n++) {
            String line = raw[n].strip();
            if (line.isEmpty()) {
                continue;
            }
            int number = n + 1;
            JsonNode node;
            try {
                node = json.readTree(line);
            } catch (RuntimeException e) {
                errors.add("line " + number + ": not valid JSON");
                continue;
            }
            JsonNode id = node.get("externalId");
            JsonNode text = node.get("text");
            if (id == null || !id.isString() || id.asString().isBlank() || id.asString().length() > 200) {
                errors.add("line " + number + ": externalId must be a string of 1 to 200 characters");
                continue;
            }
            if (text == null || !text.isString() || text.asString().isBlank() || text.asString().length() > 20000) {
                errors.add("line " + number + ": text must be a non-blank string of at most 20000 characters");
                continue;
            }
            if (!idsInFile.add(id.asString())) {
                errors.add("line " + number + ": externalId '" + id.asString() + "' appears earlier in the file");
                continue;
            }
            lines.add(new Line(number, id.asString(), text.asString()));
        }
        if (lines.size() + errors.size() > max) {
            throw new IllegalArgumentException("At most " + max + " items per import.");
        }
        if (lines.isEmpty() && errors.isEmpty()) {
            throw new IllegalArgumentException("Nothing to import: send JSON Lines, one {\"externalId\", \"text\"} per line.");
        }
        int imported = 0;
        int present = 0;
        Timestamp now = Timestamp.from(clock.instant());
        for (Line l : lines) {
            int inserted = jdbc.sql("""
                            insert into items (id, project_id, external_id, text, created_at) values (?, ?, ?, ?, ?)
                            on conflict (project_id, external_id) do nothing""")
                    .params(UUID.randomUUID(), projectId, l.externalId(), l.text(), now).update();
            if (inserted == 1) {
                imported++;
                continue;
            }
            String existing = jdbc.sql("select text from items where project_id = ? and external_id = ?")
                    .params(projectId, l.externalId()).query(String.class).single();
            if (existing.equals(l.text())) {
                present++;
            } else {
                errors.add("line " + l.number() + ": externalId '" + l.externalId() + "' is already in the project with a different text");
            }
        }
        if (!errors.isEmpty()) {
            throw new InvalidImportException(errors); // rolls back what this request inserted
        }
        return new ImportResult(imported, present);
    }

    public Stats stats(UUID projectId) {
        get(projectId);
        return jdbc.sql("""
                        select (select count(*) from items where project_id = :p) as items,
                               (select count(*) from items where project_id = :p and status = 'OPEN') as open,
                               (select count(*) from items where project_id = :p and status = 'COMPLETE') as complete,
                               (select count(*) from annotations a join items i on i.id = a.item_id where i.project_id = :p) as annotations,
                               (select count(*) from assignments where project_id = :p and status = 'LEASED' and leased_until > :now) as active_leases,
                               (select count(distinct a.labeller_id) from annotations a join items i on i.id = a.item_id where i.project_id = :p) as labellers""")
                .param("p", projectId).param("now", Timestamp.from(clock.instant()))
                .query(Stats.class).single();
    }

    private Project map(ResultSet rs, int n) throws SQLException {
        return new Project(rs.getObject("id", UUID.class), rs.getString("name"),
                Project.Kind.valueOf(rs.getString("kind")),
                json.readValue(rs.getString("labels"), new TypeReference<List<String>>() {}),
                rs.getInt("overlap"), rs.getString("instructions"), rs.getObject("created_at", OffsetDateTime.class));
    }
}
