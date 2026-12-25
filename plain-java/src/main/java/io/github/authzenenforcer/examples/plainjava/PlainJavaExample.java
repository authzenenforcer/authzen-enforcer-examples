package io.github.authzenenforcer.examples.plainjava;

import io.github.authzenenforcer.core.AuthZenException;
import io.github.authzenenforcer.core.PdpAuthenticationException;
import io.github.authzenenforcer.core.PdpCommunicationException;
import io.github.authzenenforcer.core.auth.CredentialProvider;
import io.github.authzenenforcer.core.client.AuthZenClient;
import io.github.authzenenforcer.core.enforce.ActionMapper;
import io.github.authzenenforcer.core.enforce.EnforcementResult;
import io.github.authzenenforcer.core.enforce.Enforcer;
import io.github.authzenenforcer.core.enforce.PermissionRequest;
import io.github.authzenenforcer.core.enforce.PermissionSpec;
import io.github.authzenenforcer.core.enforce.RequestInferrer;
import io.github.authzenenforcer.core.enforce.ResourceInferrer;
import io.github.authzenenforcer.core.enforce.RoutePreview;
import io.github.authzenenforcer.core.event.AttemptCompleted;
import io.github.authzenenforcer.core.model.Action;
import io.github.authzenenforcer.core.model.Context;
import io.github.authzenenforcer.core.model.EvaluationItem;
import io.github.authzenenforcer.core.model.EvaluationRequest;
import io.github.authzenenforcer.core.model.EvaluationResponse;
import io.github.authzenenforcer.core.model.EvaluationsRequest;
import io.github.authzenenforcer.core.model.EvaluationsResponse;
import io.github.authzenenforcer.core.model.EvaluationsSemantic;
import io.github.authzenenforcer.core.model.PdpMetadata;
import io.github.authzenenforcer.core.model.Resource;
import io.github.authzenenforcer.core.model.Subject;
import io.github.authzenenforcer.core.spi.PepListener;
import io.github.authzenenforcer.micrometer.AuthZenClientMetrics;
import io.github.authzenenforcer.micrometer.MicrometerPepListener;
import io.github.authzenenforcer.opentelemetry.OpenTelemetryTracing;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SdkTracerProviderBuilder;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Walks through the AuthZEN features that authzen-enforcer supports, against the Keycloak PDP of
 * this repository.
 *
 * <p>Every decision is compared with the one the realm should make, and the meters and spans the
 * calls recorded with those they should have recorded. The program exits with status 1 if any of
 * them differs, so that it doubles as a check in CI.
 */
public final class PlainJavaExample {

    private static final Logger LOG = System.getLogger(PlainJavaExample.class.getName());
    private static final String CLIENT_SECRET_VARIABLE = "DOCUMENT_PORTAL_CLIENT_SECRET";
    // The service of the spans in a tracing backend
    private static final String SERVICE_NAME = "plain-java";

    private static final Resource HANDBOOK = Resource.of("document", "handbook");
    private static final Resource SALARY_REPORT = Resource.of("document", "salary-report");
    private static final Resource DOCUMENTS = Resource.of("collection", "document");
    private static final Duration EVENT_WAIT = Duration.ofSeconds(10);

    // The calls of the portal client: 16 single decisions, 3 batches and the one under the
    // application's span in the tracing section
    private static final int PORTAL_CALLS = 22;
    private static final AttributeKey<String> REQUEST_ID = AttributeKey.stringKey("authzen.request_id");
    private static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("authzen.outcome");
    private static final AttributeKey<Long> STATUS_CODE = AttributeKey.longKey("http.response.status_code");

    private final AuthZenClient client;
    private final MeterRegistry registry;
    private final Tracer tracer;
    private final RecordedSpans spans;
    private final Map<String, String> traceparents;
    private int unexpected;

    private PlainJavaExample(AuthZenClient client, MeterRegistry registry, Tracer tracer, RecordedSpans spans,
                             Map<String, String> traceparents) {
        this.client = client;
        this.registry = registry;
        this.tracer = tracer;
        this.spans = spans;
        this.traceparents = traceparents;
    }

    public static void main(String[] args) {
        // Set in pom.xml; override them on the command line, for example -Dpdp.url=...
        String pdpUrl = requiredProperty("pdp.url");
        String tokenUrl = requiredProperty("token.url");
        String clientId = requiredProperty("client.id");
        String unreachablePdpUrl = requiredProperty("unreachable.pdp.url");
        // The secret comes from the environment, never from the command line, where the shell
        // history and the process list would show it
        String clientSecret = System.getenv(CLIENT_SECRET_VARIABLE);
        if (clientSecret == null || clientSecret.isEmpty()) {
            System.err.println("Set " + CLIENT_SECRET_VARIABLE + " to the secret of the client " + clientId);
            System.exit(2);
        }

        ClientCredentialsTokens tokens = new ClientCredentialsTokens(URI.create(tokenUrl), clientId, clientSecret);

        // Micrometer keeps the meters in memory here; an application adds the registry of its
        // monitoring system instead
        MeterRegistry registry = new SimpleMeterRegistry();

        // The OpenTelemetry SDK keeps the spans in memory here, to show them; an application
        // exports them to its tracing backend instead. The service name tells them apart there
        RecordedSpans spans = new RecordedSpans();
        SdkTracerProviderBuilder tracing = SdkTracerProvider.builder()
                .setResource(io.opentelemetry.sdk.resources.Resource.getDefault().merge(
                        io.opentelemetry.sdk.resources.Resource.create(
                                Attributes.of(AttributeKey.stringKey("service.name"), SERVICE_NAME))))
                .addSpanProcessor(SimpleSpanProcessor.create(spans));
        // With -Dotlp.endpoint=..., such as the Jaeger of compose.yaml, the spans go there as well
        String otlpEndpoint = System.getProperty("otlp.endpoint", "");
        if (!otlpEndpoint.isBlank()) {
            tracing.addSpanProcessor(BatchSpanProcessor.builder(
                    OtlpHttpSpanExporter.builder().setEndpoint(otlpEndpoint).build()).build());
        }
        SdkTracerProvider tracerProvider = tracing.build();
        OpenTelemetrySdk openTelemetry = OpenTelemetrySdk.builder().setTracerProvider(tracerProvider).build();

        // The trace context the client sends to the PDP with each exchange, by request id
        Map<String, String> traceparents = new ConcurrentHashMap<>();
        PepListener traceparentRecorder = new PepListener() {
            @Override
            public void onAttemptCompleted(AttemptCompleted event) {
                event.getExchangeSpan().ifPresent(span ->
                        traceparents.put(event.getRequestId(), span.getTraceContext().getTraceparent()));
            }
        };

        // The PDP URL and the credentials are all the client needs. It finds the endpoints in the
        // metadata the PDP publishes. Create one client per PDP and share it: it is thread-safe.
        // The tracer records every call as a span and sends its trace context to the PDP.
        AuthZenClient client = measured(registry, "portal", AuthZenClient.builder()
                .pdpUrl(pdpUrl)
                .credentials(tokens)
                .tracer(OpenTelemetryTracing.builder(openTelemetry).build())
                .listener(traceparentRecorder));

        PlainJavaExample example = new PlainJavaExample(client, registry,
                openTelemetry.getTracer(PlainJavaExample.class.getName()), spans, traceparents);
        example.discovery();
        example.singleDecisions();
        example.resourceProperties();
        example.context();
        example.collection();
        example.batch();
        example.permissionCheck();
        example.routePreview();
        example.clientSubject(clientId);
        example.asynchronous();
        example.tracing();
        example.failClosed(pdpUrl, unreachablePdpUrl);
        example.metrics();
        openTelemetry.close();

        System.out.printf("%nThe provider requested %d token(s) for all of the calls above.%n",
                tokens.tokenRequests());
        if (example.unexpected > 0) {
            System.out.printf("%d decision(s), meter(s) or span(s) differ from the expected ones.%n",
                    example.unexpected);
            System.exit(1);
        }
        System.out.println("All decisions, meters and spans are as expected.");
    }

    private void discovery() {
        section("Metadata discovery");
        Optional<PdpMetadata> metadata = client.metadata();
        metadata.ifPresent(m -> {
            System.out.println("  PDP:                  " + m.getPolicyDecisionPoint());
            System.out.println("  evaluation endpoint:  " + m.getAccessEvaluationEndpoint());
            m.getAccessEvaluationsEndpoint().ifPresent(e -> System.out.println("  evaluations endpoint: " + e));
        });
        if (metadata.isEmpty()) {
            System.out.println("  The PDP publishes no metadata; the client uses the default paths.");
        }
    }

    private void singleDecisions() {
        section("Single decisions");
        // A deny is a regular answer, not an error
        expect("bob reads the handbook", true, user("bob"), "read", HANDBOOK);
        expect("erin, who has no role, reads the handbook", false, user("erin"), "read", HANDBOOK);
        expect("bob updates the handbook", true, user("bob"), "update", HANDBOOK);
        expect("bob deletes the handbook", false, user("bob"), "delete", HANDBOOK);
        expect("alice deletes the handbook", true, user("alice"), "delete", HANDBOOK);
    }

    private void resourceProperties() {
        section("Attributes of the resource: resource.properties");
        expect("bob updates the release notes while they are a draft", true,
                user("bob"), "update", releaseNotes("draft"));
        expect("bob updates the release notes after they are published", false,
                user("bob"), "update", releaseNotes("published"));
    }

    private void context() {
        section("Attributes of the environment: context");
        Context withMfa = Context.builder().put("mfa", true).build();
        expect("dave (hr) reads the salary report after MFA", true,
                EvaluationRequest.builder().subject(user("dave")).action(Action.of("read"))
                        .resource(SALARY_REPORT).context(withMfa).build());
        expect("dave (hr) reads the salary report without MFA", false,
                user("dave"), "read", SALARY_REPORT);
        expect("alice (admin) reads the salary report after MFA", false,
                EvaluationRequest.builder().subject(user("alice")).action(Action.of("read"))
                        .resource(SALARY_REPORT).context(withMfa).build());
    }

    private void collection() {
        section("The document collection");
        expect("carol lists the documents", true, user("carol"), "list", DOCUMENTS);
        expect("carol creates a document", false, user("carol"), "create", DOCUMENTS);
        expect("bob creates a document", true, user("bob"), "create", DOCUMENTS);
    }

    private void batch() {
        section("Several decisions in one call: Access Evaluations");

        // execute_all (the default): one answer per item, for example to decide which buttons
        // the UI shows. The top-level subject and resource are defaults for every item.
        EvaluationsResponse buttons = evaluations(client, EvaluationsRequest.builder()
                .subject(user("bob"))
                .resource(HANDBOOK)
                .evaluation(EvaluationItem.builder().action(Action.of("read")).build())
                .evaluation(EvaluationItem.builder().action(Action.of("update")).build())
                .evaluation(EvaluationItem.builder().action(Action.of("delete")).build())
                .build());
        System.out.println("  execute_all: which actions does bob see on the handbook?");
        report("bob reads", true, buttons.isPermitted(0));
        report("bob updates", true, buttons.isPermitted(1));
        report("bob deletes", false, buttons.isPermitted(2));

        // deny_on_first_deny: all or nothing, for example a bulk export. The PDP stops at the
        // first deny; the items after it count as denies.
        EvaluationsResponse export = evaluations(client, EvaluationsRequest.builder()
                .subject(user("carol"))
                .action(Action.of("read"))
                .evaluation(EvaluationItem.builder().resource(HANDBOOK).build())
                .evaluation(EvaluationItem.builder().resource(SALARY_REPORT).build())
                .evaluation(EvaluationItem.builder().resource(releaseNotes("published")).build())
                .semantic(EvaluationsSemantic.DENY_ON_FIRST_DENY)
                .build());
        System.out.printf("  deny_on_first_deny: carol exports three documents (%d of %d answered)%n",
                export.getEvaluations().size(), export.getRequested());
        report("carol exports all three", false, export.allPermitted());
        export.get(1).flatMap(EvaluationResponse::getContext)
                .ifPresent(c -> System.out.println("         the PDP's context for the deny: " + c.asMap()));

        // permit_on_first_permit: is at least one of them allowed? The PDP stops at the first
        // permit.
        EvaluationsResponse any = evaluations(client, EvaluationsRequest.builder()
                .subject(user("dave"))
                .action(Action.of("read"))
                .evaluation(EvaluationItem.builder().resource(SALARY_REPORT).build())
                .evaluation(EvaluationItem.builder().resource(HANDBOOK).build())
                .evaluation(EvaluationItem.builder().resource(releaseNotes("published")).build())
                .semantic(EvaluationsSemantic.PERMIT_ON_FIRST_PERMIT)
                .build());
        System.out.printf("  permit_on_first_permit: may dave read any of three documents? (%d of %d answered)%n",
                any.getEvaluations().size(), any.getRequested());
        report("dave reads at least one", true, any.anyPermitted());
    }

    private void permissionCheck() {
        section("A permission check: the Enforcer");
        // Frameworks that check named permissions rather than routes name the resource and the
        // actions. The subject comes from the claims of the caller's verified token: the default
        // resolver takes "sub" as the id of a user. Every action must be permitted, and several
        // actions are one Access Evaluations request with deny_on_first_deny.
        Enforcer enforcer = Enforcer.builder(client).build();

        EnforcementResult edit = enforcer.enforce(PermissionRequest.builder()
                .claims(Map.of("sub", "bob"))
                .resource(HANDBOOK)
                .actions(List.of("read", "update"))
                .build());
        report("bob may read and update the handbook", true, edit.isAllowed());

        EnforcementResult manage = enforcer.enforce(PermissionRequest.builder()
                .claims(Map.of("sub", "bob"))
                .resource(HANDBOOK)
                .actions(List.of("read", "delete", "update"))
                .build());
        report("bob may read, delete and update the handbook", false, manage.isAllowed());
        // The result reports the evaluation that decided: the first deny
        String deciding = manage.getRequest().map(r -> r.getAction().getName()).orElse("none");
        System.out.printf("         decided by: %s, %s%n", deciding, manage.getOutcome());
        if (!"delete".equals(deciding)) {
            System.out.println("  <-- expected the deny of delete to decide");
            unexpected++;
        }
    }

    private void routePreview() {
        section("What a route is inferred to: the preview");
        // A framework integration enforces routes: it infers the action from the HTTP method and
        // the resource from the route pattern. The preview tells, before any request arrives and
        // without asking the PDP, what each route is inferred to, with path variables as
        // placeholders. The type of the resource is named "document", as in the policies.
        RequestInferrer inferrer = RequestInferrer.builder()
                .resourceInferrer(ResourceInferrer.builder().typeName("documents", "document").build())
                // An application that exempts HEAD; the preview shows what that does
                .actionMapper(ActionMapper.builder().notEnforced("HEAD").build())
                .build();
        Enforcer enforcer = Enforcer.builder(client).inferrer(inferrer).build();

        expectPreview(enforcer, "GET", "/documents/{id}", PermissionSpec.none(),
                "EVALUATE read on document {id}");
        expectPreview(enforcer, "GET", "/documents", PermissionSpec.none(),
                "EVALUATE list on collection document");
        // A static segment after the id may name an action, so a write to it is refused
        // until the action is explicit
        expectPreview(enforcer, "POST", "/documents/{id}/archive", PermissionSpec.none(), "REFUSED");
        expectPreview(enforcer, "POST", "/documents/{id}/archive", PermissionSpec.builder().action("archive").build(),
                "EVALUATE archive on document {id}");
        // An exempt method applies to every route: HEAD requests reach the read handlers of
        // frameworks that serve HEAD with GET, without asking the PDP
        expectPreview(enforcer, "HEAD", "/documents/{id}", PermissionSpec.none(), "NOT_ENFORCED");
    }

    private void expectPreview(Enforcer enforcer, String method, String route, PermissionSpec spec,
            String expected) {
        RoutePreview preview = enforcer.preview(method, route, spec);
        String shown = preview.getKind() + preview.getAction().map(action -> " " + action).orElse("")
                + preview.getResourceType().map(type -> " on " + type + " " + preview.getResourceId().orElse(""))
                        .orElse("");
        String explicit = spec.getAction().map(action -> " (action " + action + ")").orElse("");
        System.out.printf("  %-6s %-26s %s%s%n", method, route, shown, explicit);
        preview.getReason().ifPresent(reason -> System.out.println("         " + reason));
        if (!shown.equals(expected)) {
            System.out.println("  <-- expected " + expected);
            unexpected++;
        }
    }

    private void clientSubject(String clientId) {
        section("A client as the subject");
        // Keycloak evaluates a client subject only if it is the calling PEP itself
        Subject portal = Subject.of("client", clientId);
        expect("the portal reads the handbook for its search index", true, portal, "read", HANDBOOK);
        expect("the portal updates the handbook", false, portal, "update", HANDBOOK);
    }

    private void asynchronous() {
        section("Asynchronous calls");
        // Fail-closed in a pipeline: a failure becomes a deny instead of a made-up permit
        boolean permitted = client.evaluateAsync(EvaluationRequest.of(user("carol"), Action.of("read"), HANDBOOK))
                .thenApply(EvaluationResponse::getDecision)
                .exceptionally(failure -> false)
                .toCompletableFuture()
                .join();
        report("carol reads the handbook (evaluateAsync)", true, permitted);
    }

    private void tracing() {
        section("Tracing");
        // A span of the application, such as the one of an incoming request. The call starts on
        // the thread where it is current, so the call's span becomes its child.
        Span request = tracer.spanBuilder("handle request").startSpan();
        boolean permitted;
        try (Scope ignored = request.makeCurrent()) {
            permitted = isPermitted(client, EvaluationRequest.of(user("carol"), Action.of("read"), HANDBOOK));
        } finally {
            request.end();
        }
        report("carol reads the handbook, inside a span of the application", true, permitted);

        // The tracer ends the spans from the client's events, shortly after the calls: wait for
        // all of them
        SpanContext parent = request.getSpanContext();
        await(() -> callSpans().size() >= PORTAL_CALLS && childOf(parent, "authzen evaluation")
                .flatMap(call -> childOf(call.getSpanContext(), "POST"))
                .map(exchange -> traceparents.containsKey(exchange.getAttributes().get(REQUEST_ID)))
                .orElse(false));

        Optional<SpanData> call = childOf(parent, "authzen evaluation");
        Optional<SpanData> exchange = call.flatMap(c -> childOf(c.getSpanContext(), "POST"));
        System.out.printf("  %-26s trace %s%n", "handle request", parent.getTraceId());
        call.ifPresent(c -> System.out.printf("  └─ %-23s %-9s authzen.outcome=%s%n",
                c.getName(), c.getKind(), c.getAttributes().get(OUTCOME)));
        exchange.ifPresent(e -> System.out.printf("     └─ %-20s %-9s http.response.status_code=%s%n",
                e.getName(), e.getKind(), e.getAttributes().get(STATUS_CODE)));
        String traceparent = exchange.map(e -> traceparents.get(e.getAttributes().get(REQUEST_ID))).orElse(null);
        System.out.println("  traceparent sent to the PDP: " + traceparent);

        // The PDP gets the trace of the application, with the exchange's span as its parent
        boolean joined = exchange.isPresent() && traceparent != null
                && traceparent.startsWith("00-" + parent.getTraceId() + "-" + exchange.get().getSpanId() + "-");
        report("the call to the PDP joined the trace of the application", true, joined);

        List<SpanData> calls = callSpans();
        long exchanges = spans.all().stream().filter(span -> span.getName().equals("POST")).count();
        System.out.printf("  %d call spans and %d exchange spans recorded for the portal client%n",
                calls.size(), exchanges);
        if (calls.size() != PORTAL_CALLS || exchanges < PORTAL_CALLS) {
            System.out.printf("  <-- expected %d call spans, each with at least one exchange span%n", PORTAL_CALLS);
            unexpected++;
        }
    }

    private List<SpanData> callSpans() {
        return spans.all().stream().filter(span -> span.getName().startsWith("authzen ")).toList();
    }

    private Optional<SpanData> childOf(SpanContext parent, String name) {
        return spans.all().stream()
                .filter(span -> span.getName().equals(name))
                .filter(span -> span.getParentSpanId().equals(parent.getSpanId())
                        && span.getTraceId().equals(parent.getTraceId()))
                .findFirst();
    }

    /** Waits until the condition holds, at most {@link #EVENT_WAIT}. */
    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + EVENT_WAIT.toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void failClosed(String pdpUrl, String unreachablePdpUrl) {
        section("Fail-closed: no decision means deny");

        // The PDP rejects the PEP's own credential with 401. That is not a decision about alice.
        AuthZenClient wrongToken = measured(registry, "wrong-token", AuthZenClient.builder()
                .pdpUrl(pdpUrl)
                .credentials(CredentialProvider.staticBearer("not-a-valid-token")));
        expectNoDecision("alice reads the handbook, but the PDP rejects the PEP's token",
                wrongToken, PdpAuthenticationException.class);

        // An address where no PDP answers; retries are off so that this is quick
        AuthZenClient unreachable = measured(registry, "unreachable", AuthZenClient.builder()
                .pdpUrl(unreachablePdpUrl)
                .connectTimeout(Duration.ofSeconds(1))
                .maxRetries(0));
        expectNoDecision("alice reads the handbook, but the PDP is unreachable",
                unreachable, PdpCommunicationException.class);
        expectNoDecision("alice reads the handbook, but the PDP is still unreachable",
                unreachable, PdpCommunicationException.class);
        expectNoDecision("alice reads the handbook; the third failure in a row opens the circuit breaker",
                unreachable, PdpCommunicationException.class);
        // An open breaker fails calls at once, without contacting the PDP, until a probe after
        // about five seconds succeeds
        expectNoDecision("alice reads the handbook while the breaker is open",
                unreachable, PdpCommunicationException.class);
    }

    private void metrics() {
        section("Metrics");
        // Listeners get the events on a thread of their own, shortly after the calls: wait for them
        await(() -> missingMeters().isEmpty());
        List<String> missing = missingMeters();

        Map<String, Long> lines = new TreeMap<>();
        for (Meter meter : registry.getMeters()) {
            if (meter.getId().getName().startsWith("authzen.")) {
                lines.merge(describe(meter), value(meter), Long::sum);
            }
        }
        lines.forEach((meter, value) -> System.out.printf("  %-4d %s%n", value, meter));
        for (String problem : missing) {
            System.out.println("  <-- expected " + problem);
            unexpected++;
        }
    }

    /**
     * The meters that the calls above should have recorded. The numbers of calls and metadata
     * refreshes are exact: every run makes the same calls. Attempts, breaker transitions and dropped
     * events only need to be there.
     */
    private List<String> missingMeters() {
        List<String> missing = new ArrayList<>();
        expectCount(missing, 10, MicrometerPepListener.CALLS,
                "client", "portal", "operation", "evaluation", "outcome", "permit");
        expectCount(missing, 7, MicrometerPepListener.CALLS,
                "client", "portal", "operation", "evaluation", "outcome", "deny");
        expectCount(missing, 5, MicrometerPepListener.CALLS,
                "client", "portal", "operation", "evaluations", "outcome", "completed");
        expectCount(missing, 1, MicrometerPepListener.CALLS,
                "client", "wrong-token", "operation", "evaluation", "outcome", "failed");
        expectCount(missing, 4, MicrometerPepListener.CALLS,
                "client", "unreachable", "operation", "evaluation", "outcome", "failed");
        // Discovery: once for each client that reaches the PDP, and for the unreachable one until
        // its breaker opened
        expectCount(missing, 1, MicrometerPepListener.METADATA_REFRESHES, "client", "portal", "result", "fresh");
        expectCount(missing, 1, MicrometerPepListener.METADATA_REFRESHES, "client", "wrong-token", "result", "fresh");
        expectCount(missing, 3, MicrometerPepListener.METADATA_REFRESHES, "client", "unreachable", "result", "failed");
        for (String name : List.of("portal", "wrong-token", "unreachable")) {
            expectSome(missing, MicrometerPepListener.ATTEMPTS, "client", name);
            expectSome(missing, AuthZenClientMetrics.LISTENER_DROPPED, "client", name);
        }
        expectSome(missing, MicrometerPepListener.BREAKER_TRANSITIONS,
                "client", "unreachable", "breaker", "metadata_discovery", "to", "open");
        return missing;
    }

    private void expectCount(List<String> missing, long expected, String name, String... tags) {
        long actual = registry.find(name).tags(tags).meters().stream().mapToLong(PlainJavaExample::value).sum();
        if (actual != expected) {
            missing.add(expected + " " + name + tagText(tags) + ", got " + actual);
        }
    }

    private void expectSome(List<String> missing, String name, String... tags) {
        if (registry.find(name).tags(tags).meters().isEmpty()) {
            missing.add(name + tagText(tags));
        }
    }

    private static String tagText(String... tags) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < tags.length; i += 2) {
            text.append(' ').append(tags[i]).append('=').append(tags[i + 1]);
        }
        return text.toString();
    }

    // The dropped events of a client in one line instead of one per listener and event type
    private static String describe(Meter meter) {
        Meter.Id id = meter.getId();
        StringBuilder text = new StringBuilder(id.getName());
        id.getTags().stream()
                .filter(tag -> !id.getName().equals(AuthZenClientMetrics.LISTENER_DROPPED) || tag.getKey().equals("client"))
                .forEach(tag -> text.append(' ').append(tag.getKey()).append('=').append(tag.getValue()));
        return text.toString();
    }

    // The count of a timer or counter, the value of a gauge
    private static long value(Meter meter) {
        return (long) meter.measure().iterator().next().getValue();
    }

    /**
     * Builds a client whose events become meters. Every client gets its own listener and tags, so
     * that the meters of one do not mix with those of another.
     */
    private static AuthZenClient measured(MeterRegistry registry, String name, AuthZenClient.Builder builder) {
        Tags tags = Tags.of("client", name);
        AuthZenClient client = builder.listener(MicrometerPepListener.builder(registry).tags(tags).build()).build();
        // Exposes the events the client had to drop because a listener was too slow
        AuthZenClientMetrics.bind(client, registry, tags);
        return client;
    }

    /**
     * Asks the PDP and treats every failure as a deny. This is the pattern to use in application
     * code: the client throws an {@link AuthZenException} when it gets no decision.
     */
    private static boolean isPermitted(AuthZenClient client, EvaluationRequest request) {
        try {
            return client.evaluate(request).getDecision();
        } catch (AuthZenException e) {
            LOG.log(Level.WARNING, "No decision from the PDP, denying: {0}", e.toString());
            return false;
        }
    }

    /**
     * The same for a batch: without an answer, every item counts as a deny. A response without
     * decisions does exactly that, since its helpers never treat a missing decision as a permit.
     */
    private static EvaluationsResponse evaluations(AuthZenClient client, EvaluationsRequest request) {
        try {
            return client.evaluations(request);
        } catch (AuthZenException e) {
            LOG.log(Level.WARNING, "No decisions from the PDP, denying all: {0}", e.toString());
            return EvaluationsResponse.of(List.of(), request.getEvaluations().size());
        }
    }

    private void expectNoDecision(String description, AuthZenClient failing,
                                  Class<? extends AuthZenException> expectedFailure) {
        EvaluationRequest request = EvaluationRequest.of(user("alice"), Action.of("read"), HANDBOOK);
        try {
            report(description, false, failing.evaluate(request).getDecision());
            System.out.println("         expected " + expectedFailure.getSimpleName() + ", got a decision");
            unexpected++;
        } catch (AuthZenException e) {
            report(description, false, false);
            System.out.println("         " + e.getClass().getSimpleName() + ": " + e.getMessage());
            if (!expectedFailure.isInstance(e)) {
                System.out.println("         expected " + expectedFailure.getSimpleName());
                unexpected++;
            }
        }
    }

    private void expect(String description, boolean expected, Subject subject, String action, Resource resource) {
        expect(description, expected, EvaluationRequest.of(subject, Action.of(action), resource));
    }

    private void expect(String description, boolean expected, EvaluationRequest request) {
        report(description, expected, isPermitted(client, request));
    }

    private void report(String description, boolean expected, boolean actual) {
        String mark = expected == actual ? "" : "   <-- expected " + verdict(expected);
        if (expected != actual) {
            unexpected++;
        }
        System.out.printf("  %-6s %s%s%n", verdict(actual), description, mark);
    }

    private static String verdict(boolean permitted) {
        return permitted ? "permit" : "deny";
    }

    private static Subject user(String username) {
        return Subject.of("user", username);
    }

    private static Resource releaseNotes(String status) {
        return Resource.builder().type("document").id("release-notes").property("status", status).build();
    }

    private static void section(String title) {
        System.out.printf("%n%s%n", title);
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            System.err.println("Set the system property " + name + ", for example with -D" + name + "=...");
            System.exit(2);
        }
        return value;
    }
}
