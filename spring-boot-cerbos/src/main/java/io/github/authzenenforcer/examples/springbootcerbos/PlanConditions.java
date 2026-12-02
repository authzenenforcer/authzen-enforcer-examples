package io.github.authzenenforcer.examples.springbootcerbos;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/**
 * Turns the condition of a Cerbos query plan into an SQL condition on the reports table. Cerbos
 * answers a conditional plan with an expression tree, the part of the policy that depends on the
 * resource, such as
 * {@code or(in(request.resource.attr.classification, ["public", "internal"]), eq(request.resource.attr.owner, "bob"))}.
 *
 * <p>Only what this table can answer is translated: the operators {@code and}, {@code or},
 * {@code not}, {@code eq}, {@code ne} and {@code in}, and the variables of a fixed map of columns.
 * Values become placeholders, never SQL text. Anything else, such as an attribute without a column or
 * an operator of a policy written later, throws {@link UnsupportedPlanException}, and the caller then
 * lists nothing rather than guess.
 */
final class PlanConditions {

    // The only variables that become columns; a column name never comes from the plan
    private static final Map<String, String> COLUMNS = Map.of(
            "request.resource.id", "id",
            "request.resource.attr.classification", "classification",
            "request.resource.attr.owner", "owner");

    private PlanConditions() {
    }

    /** Translates the {@code condition} of a plan's {@code filter}. */
    static ReportFilter toFilter(String planKind, Object condition) {
        List<Object> values = new ArrayList<>();
        String sql = translate(condition, values);
        return ReportFilter.where(planKind, sql, values);
    }

    private static String translate(Object node, List<Object> values) {
        Map<?, ?> expression = asMap(asMap(node).get("expression"));
        Object operator = expression.get("operator");
        List<?> operands = asList(expression.get("operands"));
        if (!(operator instanceof String name)) {
            throw new UnsupportedPlanException("an expression without an operator");
        }
        switch (name) {
            case "and", "or" -> {
                if (operands.isEmpty()) {
                    throw new UnsupportedPlanException(name + " without operands");
                }
                StringJoiner joined = new StringJoiner(" " + name.toUpperCase() + " ", "(", ")");
                for (Object operand : operands) {
                    joined.add(translate(operand, values));
                }
                return joined.toString();
            }
            case "not" -> {
                if (operands.size() != 1) {
                    throw new UnsupportedPlanException("not with " + operands.size() + " operands");
                }
                return "(NOT " + translate(operands.get(0), values) + ")";
            }
            case "eq", "ne" -> {
                Comparison comparison = comparison(operands);
                values.add(text(comparison.value()));
                return "(" + comparison.column() + ("eq".equals(name) ? " = ?)" : " <> ?)");
            }
            case "in" -> {
                Comparison comparison = comparison(operands);
                List<?> candidates = asList(comparison.value());
                if (candidates.isEmpty()) {
                    // Nothing is in an empty list
                    return "(1 = 0)";
                }
                StringJoiner placeholders = new StringJoiner(", ", "(" + comparison.column() + " IN (", "))");
                for (Object candidate : candidates) {
                    values.add(text(candidate));
                    placeholders.add("?");
                }
                return placeholders.toString();
            }
            default -> throw new UnsupportedPlanException("the operator " + name);
        }
    }

    /** A variable that has a column and a value, in either order. */
    private static Comparison comparison(List<?> operands) {
        if (operands.size() != 2) {
            throw new UnsupportedPlanException("a comparison with " + operands.size() + " operands");
        }
        Map<?, ?> first = asMap(operands.get(0));
        Map<?, ?> second = asMap(operands.get(1));
        if (first.containsKey("variable") && second.containsKey("value")) {
            return new Comparison(column(first.get("variable")), second.get("value"));
        }
        if (first.containsKey("value") && second.containsKey("variable")) {
            return new Comparison(column(second.get("variable")), first.get("value"));
        }
        throw new UnsupportedPlanException("a comparison that is not of a variable and a value");
    }

    private record Comparison(String column, Object value) {
    }

    private static String column(Object variable) {
        String column = COLUMNS.get(variable);
        if (column == null) {
            throw new UnsupportedPlanException("the variable " + variable);
        }
        return column;
    }

    // The columns hold text, so only text compares
    private static String text(Object value) {
        if (!(value instanceof String text)) {
            throw new UnsupportedPlanException("a value that is not a string");
        }
        return text;
    }

    private static Map<?, ?> asMap(Object node) {
        if (!(node instanceof Map<?, ?> map)) {
            throw new UnsupportedPlanException("a node that is not an object");
        }
        return map;
    }

    private static List<?> asList(Object node) {
        if (!(node instanceof List<?> list)) {
            throw new UnsupportedPlanException("operands that are not a list");
        }
        return list;
    }

    /** A plan that this table cannot answer. */
    static final class UnsupportedPlanException extends RuntimeException {

        UnsupportedPlanException(String what) {
            super("Cannot translate " + what + " of the query plan");
        }
    }
}
