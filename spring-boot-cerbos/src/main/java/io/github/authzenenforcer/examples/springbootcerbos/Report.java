package io.github.authzenenforcer.examples.springbootcerbos;

/**
 * A report of the table. {@code classification} and {@code owner} are what the Cerbos policy decides
 * on, sent to it as AuthZEN resource properties.
 *
 * @param id             the id, the AuthZEN resource id
 * @param title          the title
 * @param classification {@code public}, {@code internal} or {@code confidential}
 * @param owner          the username of the owner
 */
public record Report(String id, String title, String classification, String owner) {
}
