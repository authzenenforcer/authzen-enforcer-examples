package io.github.authzenenforcer.examples.springbootcerbos;

import io.github.authzenenforcer.core.model.Subject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Asks Cerbos which reports a subject may read, as a query plan: Cerbos's own API
 * ({@code POST /api/plan/resources}), not part of AuthZEN and not covered by authzen-enforcer. Cerbos
 * evaluates the policy as far as it can without a resource, so the plan is a filter for the table.
 *
 * <p>The principal is the subject that the starter sends to the AuthZEN API for the same caller, so
 * that the plan and the decisions about single reports agree: its id, its roles from the property
 * {@code cerbos.roles}, and its other properties as attributes.
 */
@Component
class CerbosQueryPlans {

    private static final Logger LOGGER = LoggerFactory.getLogger(CerbosQueryPlans.class);
    private static final String ROLES = "cerbos.roles";

    private final RestClient cerbos;

    CerbosQueryPlans(@Value("${example.cerbos-url}") String cerbosUrl) {
        SimpleClientHttpRequestFactory requests = new SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(Duration.ofSeconds(2));
        requests.setReadTimeout(Duration.ofSeconds(5));
        this.cerbos = RestClient.builder().baseUrl(cerbosUrl).requestFactory(requests).build();
    }

    /**
     * The filter of the reports on which the subject may perform the action. A failure to obtain the
     * plan throws; a plan that the table cannot answer lets nothing through.
     */
    ReportFilter filter(Subject subject, String action) {
        Map<String, Object> properties = subject.getProperties();
        if (!(properties.get(ROLES) instanceof List<?> roles) || roles.isEmpty()) {
            // Cerbos requires a role; the policy grants nothing without one
            return ReportFilter.none("no roles");
        }
        Map<String, Object> attributes = new LinkedHashMap<>(properties);
        attributes.keySet().removeIf(name -> name.startsWith("cerbos."));
        Map<String, Object> request = Map.of(
                "requestId", UUID.randomUUID().toString(),
                "action", action,
                "principal", Map.of("id", subject.getId(), "roles", roles, "attr", attributes),
                "resource", Map.of("kind", "report", "policyVersion", "default"));
        Map<?, ?> response = cerbos.post()
                .uri("/api/plan/resources")
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve()
                .body(Map.class);
        Object filter = response == null ? null : response.get("filter");
        Object kind = filter instanceof Map<?, ?> map ? map.get("kind") : null;
        if ("KIND_ALWAYS_ALLOWED".equals(kind)) {
            return ReportFilter.all("KIND_ALWAYS_ALLOWED");
        }
        if ("KIND_CONDITIONAL".equals(kind)) {
            try {
                return PlanConditions.toFilter("KIND_CONDITIONAL", ((Map<?, ?>) filter).get("condition"));
            } catch (PlanConditions.UnsupportedPlanException e) {
                LOGGER.warn("Listing no reports: {}", e.getMessage());
                return ReportFilter.none("KIND_CONDITIONAL");
            }
        }
        if (!"KIND_ALWAYS_DENIED".equals(kind)) {
            LOGGER.warn("Listing no reports: a query plan of the kind {}", kind);
        }
        return ReportFilter.none(String.valueOf(kind));
    }
}
