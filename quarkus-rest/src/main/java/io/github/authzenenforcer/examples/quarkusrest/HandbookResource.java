package io.github.authzenenforcer.examples.quarkusrest;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.MediaType;

import io.quarkus.security.PermissionsAllowed;

/**
 * The handbook at an address of its own, for code that names a permission rather than a route. The
 * annotations are those of Quarkus Security, and nothing here depends on AuthZEN: with
 * {@code quarkus.authzen-enforcer.permissions.enabled}, the PDP answers them. The name of a permission is
 * the id of the resource, and its actions are the actions.
 */
@Path("/handbook")
public class HandbookResource {

    private static final String ID = "handbook";

    private final Library library;

    HandbookResource(Library library) {
        this.library = library;
    }

    @GET
    @PermissionsAllowed("handbook:read")
    public String read() {
        return library.find(ID).map(Library.Document::content).orElseThrow(NotFoundException::new);
    }

    /**
     * Adds a paragraph and returns the whole text, so the caller needs both permissions. Quarkus merges
     * the actions of the same name into one permission, and the extension asks the PDP about both in one
     * Access Evaluations request: every action must be permitted.
     */
    @POST
    @Path("/paragraphs")
    @Consumes(MediaType.TEXT_PLAIN)
    @PermissionsAllowed({ "handbook:read", "handbook:update" })
    public String append(String paragraph) {
        return library.append(ID, paragraph);
    }
}
