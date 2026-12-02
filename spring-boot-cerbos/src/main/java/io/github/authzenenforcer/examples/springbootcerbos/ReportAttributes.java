package io.github.authzenenforcer.examples.springbootcerbos;

import io.github.authzenenforcer.core.enforce.LoadedProperties;
import io.github.authzenenforcer.core.enforce.RequestDescription;
import io.github.authzenenforcer.core.enforce.ResourcePropertyLoader;
import io.github.authzenenforcer.core.model.EvaluationRequest;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Adds what the request does not hold to every question about a report: its classification and its
 * owner, from the table. The starter uses this bean for every request it asks the PDP about. A report
 * that does not exist is denied with {@code 403} without asking the PDP: the status of a denial, so
 * that the answer does not tell which reports exist, though it comes sooner than the PDP's.
 */
@Component
class ReportAttributes implements ResourcePropertyLoader {

    private final ReportStore reports;

    ReportAttributes(ReportStore reports) {
        this.reports = reports;
    }

    @Override
    public LoadedProperties load(EvaluationRequest evaluation, RequestDescription request) {
        // The collection of GET and POST /reports has no attributes of its own
        if (!"report".equals(evaluation.getResource().getType())) {
            return LoadedProperties.none();
        }
        return reports.find(evaluation.getResource().getId())
                .map(report -> LoadedProperties.of(Map.of(
                        "classification", report.classification(),
                        "owner", report.owner())))
                .orElse(LoadedProperties.notFound());
    }
}
