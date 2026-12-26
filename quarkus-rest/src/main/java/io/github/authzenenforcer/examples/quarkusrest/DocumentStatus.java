package io.github.authzenenforcer.examples.quarkusrest;

import java.util.Locale;
import java.util.Map;

import jakarta.inject.Singleton;

import io.github.authzenenforcer.core.enforce.LoadedProperties;
import io.github.authzenenforcer.core.enforce.RequestDescription;
import io.github.authzenenforcer.core.enforce.ResourcePropertyLoader;
import io.github.authzenenforcer.core.model.EvaluationRequest;

/**
 * Tells the PDP whether a document is a draft: the policies let editors update the release notes only
 * while {@code resource.properties.status} is {@code draft}. The extension finds this bean by its type
 * and asks it before a route policy asks the PDP; a permission check does not use it.
 *
 * <p>A document that does not exist is denied without asking the PDP, with the {@code 403} of any other
 * denial, so the answer does not tell which documents exist. The library is in memory; a loader that waits
 * for a database implements {@code loadAsync} instead, since it runs on an event loop thread.
 */
@Singleton
public class DocumentStatus implements ResourcePropertyLoader {

    private final Library library;

    DocumentStatus(Library library) {
        this.library = library;
    }

    @Override
    public LoadedProperties load(EvaluationRequest evaluation, RequestDescription request) {
        if (!"document".equals(evaluation.getResource().getType())) {
            // The collection has no status
            return LoadedProperties.none();
        }
        return library.find(evaluation.getResource().getId())
                .map(document -> LoadedProperties.of(Map.of("status", document.status().name().toLowerCase(Locale.ROOT))))
                .orElseGet(LoadedProperties::notFound);
    }
}
