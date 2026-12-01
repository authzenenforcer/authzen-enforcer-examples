package io.github.authzenenforcer.examples.springbootwebflux;

import io.github.authzenenforcer.core.auth.DpopProofParameters;
import io.github.authzenenforcer.core.auth.DpopSigner;
import io.github.authzenenforcer.core.auth.SignerDpopProofProvider;
import io.github.authzenenforcer.micrometer.AuthZenClientMetrics;
import io.github.authzenenforcer.micrometer.EnforcerMetrics;
import io.github.authzenenforcer.micrometer.MicrometerPepListener;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/**
 * Calls the application's own endpoints as the users of the realm once it has started, prints the
 * status of every call, and exits: with status 1 if a status, a meter or a span differs from the
 * expected one, so that it doubles as a check in CI. Runs only with {@code --example.check=true}.
 *
 * <p>The users sign in with the password grant of the public client {@code documents-cli}, which
 * the realm has for this check only. A real client would use the authorization code flow.
 *
 * <p>With the profile {@code dpop}, it also shows that the PDP refuses the PEP's DPoP-bound token
 * without a proof of its key.
 */
@Component
@ConditionalOnProperty(name = "example.check", havingValue = "true")
class DecisionCheck implements ApplicationRunner {

    // Listeners get the events on a thread of their own, shortly after the calls
    private static final Duration EVENT_WAIT = Duration.ofSeconds(10);
    // A call to the PDP for each of the 13 enforcements with a subject, and 5 Access Evaluations requests
    private static final int PDP_CALLS = 18;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("authzen.outcome");
    private static final AttributeKey<Long> STATUS_CODE = AttributeKey.longKey("http.response.status_code");

    private final ConfigurableApplicationContext context;
    private final Environment environment;
    private final MeterRegistry registry;
    private final SdkTracerProvider tracerProvider;
    private final RecordedSpans spans;
    private final RestClient tokens;
    private final URI tokenUrl;
    private final String realmUrl;
    private final DpopSigner dpopSigner;
    private final String userClientId;
    private final String clientId;
    private final boolean newDocumentsDecided;
    private final Map<String, String> userTokens = new HashMap<>();

    DecisionCheck(ConfigurableApplicationContext context, Environment environment, MeterRegistry registry,
            SdkTracerProvider tracerProvider, RecordedSpans spans, ObjectProvider<DpopSigner> dpopSigners,
            @Value("${example.realm-url}") String realmUrl,
            @Value("${example.token-url}") String tokenUrl, @Value("${example.user-client-id}") String userClientId,
            @Value("${example.pep-client-id}") String clientId,
            @Value("${example.pdp-decides-new-documents}") boolean newDocumentsDecided) {
        this.context = context;
        this.environment = environment;
        this.registry = registry;
        this.tracerProvider = tracerProvider;
        this.spans = spans;
        this.tokens = RestClient.create(tokenUrl);
        this.tokenUrl = URI.create(tokenUrl);
        this.realmUrl = realmUrl;
        // Defined with the profile dpop only
        this.dpopSigner = dpopSigners.getIfAvailable();
        this.userClientId = userClientId;
        this.clientId = clientId;
        this.newDocumentsDecided = newDocumentsDecided;
    }

    @Override
    public void run(ApplicationArguments arguments) {
        String password = System.getenv("EXAMPLE_USER_PASSWORD");
        if (password == null || password.isEmpty()) {
            System.err.println("Set EXAMPLE_USER_PASSWORD to the password of the realm's users");
            exit(2);
            return;
        }
        String secret = System.getenv("DOCUMENT_PORTAL_CLIENT_SECRET");
        if (secret == null || secret.isEmpty()) {
            System.err.println("Set DOCUMENT_PORTAL_CLIENT_SECRET to the secret of the client document-portal");
            exit(2);
            return;
        }
        // Known once the web server has started
        RestClient api = RestClient.create("http://127.0.0.1:" + environment.getProperty("local.server.port"));
        int unexpected = 0;
        System.out.println();
        System.out.println("A document");
        // The caller sends its own trace context, as a service that is traced itself would
        String traceId = HexFormat.of().formatHex(randomBytes(16));
        String traceparent = "00-" + traceId + "-" + HexFormat.of().formatHex(randomBytes(8)) + "-01";
        unexpected += expect(api.method(HttpMethod.GET).uri("/documents/handbook").header("traceparent", traceparent),
                "bob reads the handbook, in the trace of the caller", 200, "bob", password);
        unexpected += expect(api, "erin, who has no role, reads the handbook", 403, "erin", HttpMethod.GET,
                "/documents/handbook", password);
        unexpected += expect(api, "an anonymous caller reads the handbook", 401, null, HttpMethod.GET,
                "/documents/handbook", password);
        unexpected += expect(api, "bob downloads the handbook (explicit values)", 200, "bob", HttpMethod.GET,
                "/documents/handbook/download", password);
        unexpected += expect(api, "erin downloads the handbook (explicit values)", 403, "erin", HttpMethod.GET,
                "/documents/handbook/download", password);
        unexpected += expect(api, "bob updates the handbook", 200, "bob", HttpMethod.PUT, "/documents/handbook", password);
        unexpected += expect(api, "bob deletes the handbook", 403, "bob", HttpMethod.DELETE, "/documents/handbook",
                password);
        unexpected += expect(api, "dave (hr) reads the salary report without MFA", 403, "dave", HttpMethod.GET,
                "/documents/salary-report", password);
        // The realm issued this token to the PEP for the PDP, not for this API
        unexpected += expectStatus(api.get().uri("/documents/handbook").header("Authorization", "Bearer " + pepToken()),
                "the PEP's own token reads the handbook", 401);
        System.out.println();
        System.out.println("The document collection");
        // Nobody may read the salary report without MFA, so it is not listed
        unexpected += expectList(api, "carol lists the documents", "carol", List.of("handbook", "release-notes"),
                password);
        unexpected += expect(api, "erin, who has no role, lists the documents", 403, "erin", HttpMethod.GET,
                "/documents", password);
        unexpected += expect(api, "carol creates a document", 403, "carol", HttpMethod.POST, "/documents", password);
        unexpected += expect(api, "bob creates a document", 201, "bob", HttpMethod.POST, "/documents", password);
        // The realm does not know bob's document-4 and never permits reading it; Cerbos decides about it
        // by its kind, like about the others
        unexpected += expectList(api, "bob lists the documents", "bob", newDocumentsDecided
                ? List.of("document-4", "handbook", "release-notes")
                : List.of("handbook", "release-notes"), password);
        unexpected += expect(api, "alice deletes the handbook", 204, "alice", HttpMethod.DELETE, "/documents/handbook",
                password);
        System.out.println();
        System.out.println("Several documents at once");
        unexpected += expectBulkDelete(api, "bob deletes the release notes and the salary report", 403, "bob",
                List.of("release-notes", "salary-report"), password);
        // Nothing is deleted, and the release notes stay: the realm denies a document it does not know,
        // and Cerbos permits it, but it does not exist
        unexpected += expectBulkDelete(api, "alice deletes the release notes and a document that does not exist",
                newDocumentsDecided ? 404 : 403, "alice", List.of("release-notes", "document-99"), password);
        unexpected += expectBulkDelete(api, "alice deletes the release notes and the salary report", 204, "alice",
                List.of("release-notes", "salary-report"), password);
        if (dpopSigner != null) {
            System.out.println();
            System.out.println("DPoP");
            unexpected += expectDpop();
        }
        System.out.println();
        System.out.println("Actuator");
        // Known once the management server has started; a port of its own, on 127.0.0.1
        RestClient actuator = RestClient.create("http://127.0.0.1:" + environment.getProperty("local.management.port"));
        unexpected += expectStatus(actuator.get().uri("/actuator/health/authzen"), "the authzen health indicator", 200);
        unexpected += expectStatus(actuator.get().uri("/actuator/metrics/" + MicrometerPepListener.ENFORCEMENTS),
                "the meter " + MicrometerPepListener.ENFORCEMENTS, 200);
        unexpected += expectStatus(api.get().uri("/actuator/health"), "Actuator on the port of the API", 404);
        System.out.println();
        System.out.println("Metrics");
        unexpected += expectMeters();
        System.out.println();
        System.out.println("Tracing");
        unexpected += expectSpans(traceId);
        System.out.println();
        if (unexpected > 0) {
            System.out.printf("%d status(es), meter(s) or span(s) differ from the expected ones.%n", unexpected);
            exit(1);
            return;
        }
        System.out.println("All statuses, meters and spans are as expected.");
        exit(0);
    }

    /**
     * Prints the meters of the requests above and compares them with those they should have
     * recorded. The numbers of enforcements and calls are exact: every run makes the same requests.
     * Attempts and dropped events only need to be there.
     */
    private int expectMeters() {
        await(() -> missingMeters().isEmpty());
        List<String> missing = missingMeters();
        Map<String, Long> lines = new TreeMap<>();
        for (Meter meter : registry.getMeters()) {
            String name = meter.getId().getName();
            if (name.equals(MicrometerPepListener.ENFORCEMENTS) || name.equals(MicrometerPepListener.CALLS)) {
                lines.merge(describe(meter), value(meter), Long::sum);
            }
        }
        lines.forEach((meter, value) -> System.out.printf("  %-3d %s%n", value, meter));
        for (String problem : missing) {
            System.out.println("  <-- expected " + problem);
        }
        return missing.size();
    }

    private List<String> missingMeters() {
        List<String> missing = new ArrayList<>();
        // One enforcement per request that reached a handler: the 200s, 201s and 204s are permitted, the
        // 403s of the PDP denied, the anonymous call unauthenticated. The PEP's own token is rejected
        // before, by Spring Security
        expectCount(missing, 7, MicrometerPepListener.ENFORCEMENTS, "outcome", "permitted");
        expectCount(missing, 6, MicrometerPepListener.ENFORCEMENTS, "outcome", "denied");
        expectCount(missing, 1, MicrometerPepListener.ENFORCEMENTS, "outcome", "unauthenticated");
        // A call to the PDP for every enforcement with a subject, and an Access Evaluations request for
        // each of the two lists and the three bulk deletes
        expectCount(missing, 7, MicrometerPepListener.CALLS, "operation", "evaluation", "outcome", "permit");
        expectCount(missing, 6, MicrometerPepListener.CALLS, "operation", "evaluation", "outcome", "deny");
        expectCount(missing, 5, MicrometerPepListener.CALLS, "operation", "evaluations", "outcome", "completed");
        expectSome(missing, MicrometerPepListener.ATTEMPTS);
        expectSome(missing, AuthZenClientMetrics.LISTENER_DROPPED);
        expectSome(missing, EnforcerMetrics.LISTENER_DROPPED);
        return missing;
    }

    /**
     * Prints the spans of the request that came with the caller's trace context, and checks that the
     * call to the PDP joined it, as every other call joined the trace of its own request.
     */
    private int expectSpans(String traceId) {
        // The tracer ends the spans from the client's events, and Spring Boot exports them in batches
        await(() -> {
            tracerProvider.forceFlush().join(1, TimeUnit.SECONDS);
            return callSpans().size() >= PDP_CALLS && exchangeOfRequest(traceId).isPresent();
        });
        Optional<SpanData> request = requestSpan(traceId);
        Optional<SpanData> call = request.flatMap(r -> child(r, "authzen evaluation"));
        Optional<SpanData> exchange = call.flatMap(c -> child(c, "POST"));
        request.ifPresent(r -> System.out.printf("  %-26s %-9s trace %s%n", r.getName(), r.getKind(), r.getTraceId()));
        call.ifPresent(c -> System.out.printf("  └─ %-23s %-9s authzen.outcome=%s%n", c.getName(), c.getKind(),
                c.getAttributes().get(OUTCOME)));
        exchange.ifPresent(e -> System.out.printf("     └─ %-20s %-9s http.response.status_code=%s%n", e.getName(),
                e.getKind(), e.getAttributes().get(STATUS_CODE)));
        int problems = 0;
        if (exchange.isEmpty()) {
            System.out.println("  <-- expected the request's span in the trace " + traceId
                    + ", with the call to the PDP and its exchange under it");
            problems++;
        }

        // Every call to the PDP belongs to the trace of a request, none starts a trace of its own
        Set<String> requestTraces = spans.all().stream()
                .filter(span -> span.getKind() == SpanKind.SERVER)
                .map(SpanData::getTraceId)
                .collect(Collectors.toSet());
        List<SpanData> calls = callSpans();
        long joined = calls.stream()
                .filter(span -> span.getParentSpanContext().isValid() && requestTraces.contains(span.getTraceId()))
                .count();
        System.out.printf("  %d of %d calls to the PDP joined the trace of their request%n", joined, calls.size());
        if (calls.size() != PDP_CALLS || joined != calls.size()) {
            System.out.printf("  <-- expected all %d to join it%n", PDP_CALLS);
            problems++;
        }
        return problems;
    }

    private Optional<SpanData> exchangeOfRequest(String traceId) {
        return requestSpan(traceId).flatMap(r -> child(r, "authzen evaluation")).flatMap(c -> child(c, "POST"));
    }

    private Optional<SpanData> requestSpan(String traceId) {
        return spans.all().stream()
                .filter(span -> span.getTraceId().equals(traceId) && span.getKind() == SpanKind.SERVER)
                .findFirst();
    }

    private Optional<SpanData> child(SpanData parent, String name) {
        return spans.all().stream()
                .filter(span -> span.getName().equals(name) && span.getTraceId().equals(parent.getTraceId())
                        && span.getParentSpanId().equals(parent.getSpanId()))
                .findFirst();
    }

    private List<SpanData> callSpans() {
        return spans.all().stream().filter(span -> span.getName().startsWith("authzen ")).toList();
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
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

    private void expectCount(List<String> missing, long expected, String name, String... tags) {
        long actual = registry.find(name).tags(tags).meters().stream().mapToLong(DecisionCheck::value).sum();
        if (actual != expected) {
            missing.add(expected + " " + name + tagText(tags) + ", got " + actual);
        }
    }

    private void expectSome(List<String> missing, String name) {
        if (registry.find(name).meters().isEmpty()) {
            missing.add(name);
        }
    }

    private static String tagText(String... tags) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < tags.length; i += 2) {
            text.append(' ').append(tags[i]).append('=').append(tags[i + 1]);
        }
        return text.toString();
    }

    private static String describe(Meter meter) {
        StringBuilder text = new StringBuilder(meter.getId().getName());
        meter.getId().getTags().forEach(tag -> text.append(' ').append(tag.getKey()).append('=').append(tag.getValue()));
        return text.toString();
    }

    // The count of a timer or counter
    private static long value(Meter meter) {
        return (long) meter.measure().iterator().next().getValue();
    }

    private int expect(RestClient api, String description, int expected, String user, HttpMethod method, String path,
            String password) {
        RestClient.RequestBodySpec request = api.method(method).uri(path);
        if (method == HttpMethod.POST || method == HttpMethod.PUT) {
            request.contentType(MediaType.TEXT_PLAIN).body("Written by " + user);
        }
        return expect(request, description, expected, user, password);
    }

    /** Lists the documents as the user and compares the listed ids, in order, with the expected ones. */
    private int expectList(RestClient api, String description, String user, List<String> expected, String password) {
        Listed listed = api.get().uri("/documents")
                .header("Authorization", "Bearer " + token(user, password))
                .exchange((sent, response) -> {
                    int status = response.getStatusCode().value();
                    return new Listed(status, status == 200 ? response.bodyTo(List.class) : null);
                });
        boolean asExpected = listed.status() == 200 && expected.equals(listed.ids());
        String mark = asExpected ? "" : "   <-- expected 200 " + expected;
        System.out.printf("  %d %s: %s%s%n", listed.status(), description, listed.ids(), mark);
        return asExpected ? 0 : 1;
    }

    private record Listed(int status, List<?> ids) {
    }

    private int expectBulkDelete(RestClient api, String description, int expected, String user, List<String> ids,
            String password) {
        RestClient.RequestBodySpec request = api.post().uri("/documents/bulk-delete")
                .contentType(MediaType.APPLICATION_JSON)
                .body(ids);
        return expect(request, description, expected, user, password);
    }

    private int expect(RestClient.RequestBodySpec request, String description, int expected, String user,
            String password) {
        if (user != null) {
            request.header("Authorization", "Bearer " + token(user, password));
        }
        return expectStatus(request, description, expected);
    }

    private int expectStatus(RestClient.RequestHeadersSpec<?> request, String description, int expected) {
        int status = request.exchange((sent, response) -> response.getStatusCode().value());
        String mark = status == expected ? "" : "   <-- expected " + expected;
        System.out.printf("  %d %s%s%n", status, description, mark);
        return status == expected ? 0 : 1;
    }

    private String token(String user, String password) {
        return userTokens.computeIfAbsent(user, name -> {
            MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
            form.add("grant_type", "password");
            form.add("client_id", userClientId);
            form.add("username", name);
            form.add("password", password);
            return accessToken(form, name);
        });
    }

    /**
     * The PEP's own token, from the client credentials grant, as the PEP obtains it when Keycloak is the
     * PDP. A token of the realm, but not one for this API.
     */
    private String pepToken() {
        return accessToken(clientCredentials(), clientId);
    }

    private MultiValueMap<String, String> clientCredentials() {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "client_credentials");
        form.add("client_id", clientId);
        form.add("client_secret", System.getenv("DOCUMENT_PORTAL_CLIENT_SECRET"));
        return form;
    }

    /**
     * Shows what the binding protects against. The requests above already reached the PDP with
     * proofs: once a {@code DpopSigner} bean is defined, the starter refuses a token that is not
     * DPoP-bound. Here the check obtains a token bound to the same key, as the starter does, and asks
     * the PDP with it directly: with a proof, with the same proof again, as a replay of a recorded
     * request would, with a proof of another key, as an attacker who stole the token could make, with
     * a proof for another endpoint, without a proof, and as a bearer token.
     */
    private int expectDpop() {
        SignerDpopProofProvider proofs = SignerDpopProofProvider.of(dpopSigner);
        // The proof of the token request has no ath: there is no token yet
        String tokenRequestProof = proofs.proof(DpopProofParameters.builder().htm("POST").htu(tokenUrl).build());
        Map<?, ?> response = tokens.post()
                .header("DPoP", tokenRequestProof)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(clientCredentials())
                .retrieve()
                .body(Map.class);
        if (response == null || !(response.get("access_token") instanceof String token)) {
            throw new IllegalStateException("The token endpoint answered without a token for " + clientId);
        }
        Object type = response.get("token_type");
        String typeMark = "DPoP".equals(type) ? "" : "   <-- expected DPoP";
        System.out.printf("  %s the type of the PEP's token, requested with a proof%s%n", type, typeMark);
        int unexpected = typeMark.isEmpty() ? 0 : 1;
        // The realm's own AuthZEN endpoint; the profile dpop goes with Keycloak as the PDP
        URI evaluation = URI.create(realmUrl + "/authzen/access/v1/evaluation");
        String question = "{\"subject\": {\"type\": \"user\", \"id\": \"bob\"},"
                + " \"resource\": {\"type\": \"document\", \"id\": \"handbook\"}, \"action\": {\"name\": \"read\"}}";
        RestClient pdp = RestClient.create();
        String proof = proofs.proof(DpopProofParameters.builder().htm("POST").htu(evaluation).ath(hash(token)).build());
        unexpected += expectStatus(pdp.post().uri(evaluation).header("Authorization", "DPoP " + token)
                .header("DPoP", proof).contentType(MediaType.APPLICATION_JSON).body(question),
                "the PDP answers the token with a proof of its key", 200);
        // A proof is good for one request: Keycloak remembers its jti and htu for as long as it is valid
        unexpected += expectStatus(pdp.post().uri(evaluation).header("Authorization", "DPoP " + token)
                .header("DPoP", proof).contentType(MediaType.APPLICATION_JSON).body(question),
                "the PDP refuses the same proof again (a replay)", 401);
        String foreignProof = SignerDpopProofProvider.of(anotherKey())
                .proof(DpopProofParameters.builder().htm("POST").htu(evaluation).ath(hash(token)).build());
        unexpected += expectStatus(pdp.post().uri(evaluation).header("Authorization", "DPoP " + token)
                .header("DPoP", foreignProof).contentType(MediaType.APPLICATION_JSON).body(question),
                "the PDP refuses a proof of another key (a stolen token)", 401);
        // The proof names the method and the URI of its request; this one is for Access Evaluations
        URI evaluations = URI.create(realmUrl + "/authzen/access/v1/evaluations");
        String otherEndpointProof = proofs.proof(
                DpopProofParameters.builder().htm("POST").htu(evaluations).ath(hash(token)).build());
        unexpected += expectStatus(pdp.post().uri(evaluation).header("Authorization", "DPoP " + token)
                .header("DPoP", otherEndpointProof).contentType(MediaType.APPLICATION_JSON).body(question),
                "the PDP refuses a proof for another endpoint", 401);
        unexpected += expectStatus(pdp.post().uri(evaluation).header("Authorization", "DPoP " + token)
                .contentType(MediaType.APPLICATION_JSON).body(question),
                "the PDP refuses the token without a proof", 401);
        unexpected += expectStatus(pdp.post().uri(evaluation).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).body(question),
                "the PDP refuses the token as a bearer token", 401);
        return unexpected;
    }

    /** A key of the same kind as the PEP's, but not bound to its token. */
    private static DpopSigner anotherKey() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return DpopSigner.of(generator.generateKeyPair());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Every Java runtime creates EC keys on P-256", e);
        }
    }

    /** The ath of a proof: the base64url-encoded SHA-256 hash of the token (RFC 9449 section 4.2). */
    private static String hash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java runtime has SHA-256", e);
        }
    }

    private String accessToken(MultiValueMap<String, String> form, String name) {
        Map<?, ?> response = tokens.post()
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve()
                .body(Map.class);
        if (response == null || !(response.get("access_token") instanceof String token)) {
            throw new IllegalStateException("The token endpoint answered without a token for " + name);
        }
        return token;
    }

    private void exit(int status) {
        System.exit(SpringApplication.exit(context, () -> status));
    }

    /**
     * Keeps the spans that ended in memory for the check, besides the log. Spring Boot sends the spans
     * to every exporter bean.
     */
    @Component
    @ConditionalOnProperty(name = "example.check", havingValue = "true")
    static final class RecordedSpans implements SpanExporter {

        private final List<SpanData> ended = new CopyOnWriteArrayList<>();

        @Override
        public CompletableResultCode export(Collection<SpanData> batch) {
            ended.addAll(batch);
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }

        List<SpanData> all() {
            return List.copyOf(ended);
        }
    }
}
