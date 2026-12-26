package io.github.authzenenforcer.examples.quarkusrest;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.NotFoundException;

/** The documents of the portal, kept in memory. */
@ApplicationScoped
public class Library {

    /** A document and whether it is still a draft or published, which the policies decide with. */
    public record Document(String content, Status status) {
    }

    public enum Status {
        DRAFT, PUBLISHED
    }

    private final Map<String, Document> shelf = new ConcurrentHashMap<>(Map.of(
            "handbook", new Document("How we work", Status.PUBLISHED),
            "release-notes", new Document("What changed", Status.DRAFT),
            "salary-report", new Document("Who earns what", Status.PUBLISHED)));

    private final AtomicInteger lastNumber = new AtomicInteger(shelf.size());

    List<String> ids() {
        return shelf.keySet().stream().sorted().toList();
    }

    Optional<Document> find(String id) {
        return Optional.ofNullable(shelf.get(id));
    }

    String add(String content) {
        String id = "document-" + lastNumber.incrementAndGet();
        shelf.put(id, new Document(content, Status.DRAFT));
        return id;
    }

    void rewrite(String id, String content) {
        change(id, document -> new Document(content, document.status()));
    }

    String append(String id, String paragraph) {
        return change(id, document -> new Document(document.content() + "\n" + paragraph, document.status())).content();
    }

    void publish(String id) {
        change(id, document -> new Document(document.content(), Status.PUBLISHED));
    }

    void remove(String id) {
        if (shelf.remove(id) == null) {
            throw new NotFoundException();
        }
    }

    // In one step, so that a change cannot bring back a document that was deleted meanwhile
    private Document change(String id, UnaryOperator<Document> change) {
        Document changed = shelf.computeIfPresent(id, (key, document) -> change.apply(document));
        if (changed == null) {
            throw new NotFoundException();
        }
        return changed;
    }
}
