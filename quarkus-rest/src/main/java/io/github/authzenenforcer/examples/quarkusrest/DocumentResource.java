package io.github.authzenenforcer.examples.quarkusrest;

import java.util.List;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.MediaType;

import org.jboss.resteasy.reactive.ResponseStatus;

import io.quarkus.security.StringPermission;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.vertx.http.security.AuthorizationPolicy;

/**
 * The documents API. The policy {@code authzen} asks the PDP before each method runs, and no method
 * names what is asked: {@code GET /documents/handbook} becomes {@code read} on
 * {@code {"type": "document", "id": "handbook"}}, and {@code GET /documents} becomes {@code list} on
 * {@code {"type": "collection", "id": "document"}}. The subject is the caller of the access token.
 */
@Path("/documents")
@AuthorizationPolicy(name = "authzen")
public class DocumentResource {

    private final Library library;
    private final SecurityIdentity caller;

    DocumentResource(Library library, SecurityIdentity caller) {
        this.library = library;
        this.caller = caller;
    }

    /**
     * Lists the documents that the caller may read. The policy decides whether the caller may list the
     * collection at all, not which documents it holds. For these, the method asks for the permission
     * {@code read} on each of them; the PDP answers, as it does for {@code @PermissionsAllowed}. A
     * check that gets no decision counts as a denial, so the document is left out.
     *
     * <p>That is one request to the PDP per document, fine for a few. For more, inject the
     * {@code AuthZenClient} of the extension and ask about all of them in one Access Evaluations request.
     */
    @GET
    public List<String> list() {
        return library.ids().stream()
                .filter(id -> caller.checkPermissionBlocking(new StringPermission(id, "read")))
                .toList();
    }

    @POST
    @Consumes(MediaType.TEXT_PLAIN)
    @ResponseStatus(201)
    public String create(String content) {
        return library.add(content);
    }

    @GET
    @Path("/{id}")
    public String read(@PathParam("id") String id) {
        return library.find(id).map(Library.Document::content).orElseThrow(NotFoundException::new);
    }

    @PUT
    @Path("/{id}")
    @Consumes(MediaType.TEXT_PLAIN)
    public void update(@PathParam("id") String id, String content) {
        library.rewrite(id, content);
    }

    @DELETE
    @Path("/{id}")
    public void delete(@PathParam("id") String id) {
        library.remove(id);
    }

    /**
     * Publishes a draft. A {@code POST} after the id does not tell the action, so requests to this route
     * would be denied. The policy {@code authzen:publish} names it in {@code application.properties}:
     * {@code update} on the document. It replaces the policy of the class for this method.
     */
    @POST
    @Path("/{id}/publish")
    @AuthorizationPolicy(name = "authzen:publish")
    public void publish(@PathParam("id") String id) {
        library.publish(id);
    }
}
