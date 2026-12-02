package io.github.authzenenforcer.examples.springbootcerbos;

import io.github.authzenenforcer.core.model.Subject;
import io.github.authzenenforcer.spring.CallerSubjects;
import io.github.authzenenforcer.spring.CheckPermission;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Set;

/**
 * The reports. {@code @CheckPermission} names nothing: {@code GET /reports/{id}} is {@code read} on
 * {@code {"type": "report", "id": ...}}, {@code GET /reports} is {@code list} on the collection
 * {@code report}. {@link ReportAttributes} adds each report's classification and owner, so that Cerbos
 * decides on them.
 */
@RestController
@RequestMapping("/reports")
@CheckPermission
public class ReportController {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReportController.class);
    private static final Set<String> CLASSIFICATIONS = Set.of("public", "internal", "confidential");

    private final ReportStore reports;
    private final CerbosQueryPlans plans;
    private final CallerSubjects subjects;

    ReportController(ReportStore reports, CerbosQueryPlans plans, CallerSubjects subjects) {
        this.reports = reports;
        this.plans = plans;
        this.subjects = subjects;
    }

    /**
     * Lists the reports the caller may read. The {@code list} decision only lets the caller list the
     * collection; which reports it holds, Cerbos's query plan for {@code read} decides, as a filter for
     * the table. So the database returns only those reports, however many there are, and pages could
     * be cut from them without coming back short. The plan comes from the same policy as the decisions
     * about single reports, so every listed report can also be read.
     */
    @GetMapping
    public List<Report> list(Authentication caller) {
        Subject subject = caller(caller);
        try {
            ReportFilter filter = plans.filter(subject, "read");
            LOGGER.debug("Query plan {} for {}", filter.planKind(), subject.getId());
            return reports.matching(filter);
        } catch (RuntimeException e) {
            // No plan, no list: fail closed
            LOGGER.warn("No query plan of Cerbos, listing nothing: {}", e.toString());
            throw new AccessDeniedException("Denied");
        }
    }

    /** Creates a report, owned by the caller. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public String create(@RequestBody NewReport report, Authentication caller) {
        if (report.title() == null || report.title().isBlank() || report.title().length() > 200
                || !CLASSIFICATIONS.contains(report.classification())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A title and a classification are required");
        }
        return reports.create(report.title(), report.classification(), caller(caller).getId());
    }

    /** The body of a new report. */
    public record NewReport(String title, String classification) {
    }

    @GetMapping("/{id}")
    public Report read(@PathVariable String id) {
        // ReportAttributes has already denied a report that does not exist
        return reports.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    /** Changes the title; what the policy decides on, the classification and the owner, stays. */
    @PutMapping("/{id}")
    public void retitle(@PathVariable String id, @RequestBody String title) {
        if (title.isBlank() || title.length() > 200) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A title is required");
        }
        if (!reports.retitle(id, title)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    /** The subject of the caller, as the starter sends it to Cerbos. */
    private Subject caller(Authentication caller) {
        if (caller == null) {
            // Reached only if the starter let anonymous callers through
            throw new AuthenticationCredentialsNotFoundException("No access token");
        }
        return subjects.of(caller).orElseThrow(() -> new AccessDeniedException("No subject"));
    }
}
