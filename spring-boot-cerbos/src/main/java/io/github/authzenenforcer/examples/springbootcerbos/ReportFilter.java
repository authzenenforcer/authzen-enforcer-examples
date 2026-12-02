package io.github.authzenenforcer.examples.springbootcerbos;

import java.util.List;
import java.util.Objects;

/**
 * Which reports a query plan lets through: all of them, none, or those that match a condition.
 *
 * @param kind      all, none or a condition
 * @param planKind  the kind of the plan that Cerbos answered, such as {@code KIND_CONDITIONAL}
 * @param condition an SQL condition of fixed column names and {@code ?} placeholders, or {@code null}
 * @param values    the values of the placeholders, in order
 */
record ReportFilter(Kind kind, String planKind, String condition, List<Object> values) {

    enum Kind { ALL, NONE, WHERE }

    ReportFilter {
        Objects.requireNonNull(kind, "kind must not be null");
        values = List.copyOf(values);
    }

    static ReportFilter all(String planKind) {
        return new ReportFilter(Kind.ALL, planKind, null, List.of());
    }

    static ReportFilter none(String planKind) {
        return new ReportFilter(Kind.NONE, planKind, null, List.of());
    }

    static ReportFilter where(String planKind, String condition, List<Object> values) {
        return new ReportFilter(Kind.WHERE, planKind, Objects.requireNonNull(condition), values);
    }
}
