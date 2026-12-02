package io.github.authzenenforcer.examples.springbootcerbos;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** The reports table, read and written with {@link JdbcClient}. */
@Repository
class ReportStore {

    private static final String COLUMNS = "SELECT id, title, classification, owner FROM reports";

    private final JdbcClient jdbc;

    ReportStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Report> find(String id) {
        return jdbc.sql(COLUMNS + " WHERE id = ?").param(id).query(Report.class).optional();
    }

    List<String> ids() {
        return jdbc.sql("SELECT id FROM reports ORDER BY id").query(String.class).list();
    }

    /**
     * The reports that a filter of a query plan lets through, in the order of their ids. A filter that
     * lets nothing through does not reach the database.
     */
    List<Report> matching(ReportFilter filter) {
        return switch (filter.kind()) {
            case ALL -> jdbc.sql(COLUMNS + " ORDER BY id").query(Report.class).list();
            case NONE -> List.of();
            // PlanConditions writes the condition from fixed column names, fixed operators and ?
            // placeholders only; the values of the plan are bound, never part of the SQL text
            // NOSONAR on the next line: java:S2077, safe for the reason above
            case WHERE -> jdbc.sql(COLUMNS + " WHERE " + filter.condition() + " ORDER BY id") // NOSONAR
                    .params(filter.values())
                    .query(Report.class)
                    .list();
        };
    }

    String create(String title, String classification, String owner) {
        Long number = jdbc.sql("SELECT NEXT VALUE FOR report_numbers").query(Long.class).single();
        String id = "report-" + number;
        jdbc.sql("INSERT INTO reports (id, title, classification, owner) VALUES (?, ?, ?, ?)")
                .params(id, title, classification, owner)
                .update();
        return id;
    }

    boolean retitle(String id, String title) {
        return jdbc.sql("UPDATE reports SET title = ? WHERE id = ?").params(title, id).update() == 1;
    }
}
