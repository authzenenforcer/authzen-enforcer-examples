# spring-boot-mvc

authzen-enforcer in a Spring Boot 4 application with Spring MVC and Spring Security. The starter
`authzen-enforcer-spring-boot-starter` asks the PDP before every handler annotated with
`@CheckPermission` and answers with `401` or `403` when it may not run.

Spring Boot offers two web stacks: Spring MVC on servlets, used here, and the reactive Spring
WebFlux. The starter supports both; [spring-boot-webflux](../spring-boot-webflux) is the same
application on WebFlux.

> The starter is a preview, available since authzen-enforcer 0.2.0. This example uses 0.6.1.

## What it shows

- **Zero configuration for the PDP.** `authzen.pdp.url` is the only setting the starter needs; it
  finds the endpoints in the PDP's metadata.
- **Another PDP, the same code.** With the Spring profile `cerbos`, Cerbos decides instead of
  Keycloak; only the configuration differs. See [With Cerbos as the PDP](#with-cerbos-as-the-pdp).
- **Inference.** [`DocumentController`](src/main/java/io/github/authzenenforcer/examples/springbootmvc/DocumentController.java)
  names no action and no resource. `GET /documents/handbook` becomes `read` on
  `{"type": "document", "id": "handbook"}`, `GET /documents` becomes `list` on
  `{"type": "collection", "id": "document"}`, and the subject is the caller of the access token.
- **Explicit values win over inference.** `GET /documents/{id}/download` would be inferred as listing
  a nested collection; `@CheckPermission(action = "read", resourceType = "document", resourceId = "#id")`
  on that handler makes it a `read` of the document instead.
- **Context from claims.** Reading a document sends `context.mfa`, derived from the `acr` claim
  with an expression. Expressions can read path variables, a few values of the request and the
  caller's claims, never the caller's token.
- **A batch with `deny_on_first_deny`.**
  [`BulkDeleteController`](src/main/java/io/github/authzenenforcer/examples/springbootmvc/BulkDeleteController.java)
  deletes several documents at once, all or none. `@CheckPermission` asks about one resource, so
  the handler asks the PDP itself, with the starter's `AuthZenClient` and `CallerSubjects`: one
  Access Evaluations request with a `delete` for every document and
  `options.evaluations_semantic` set to `deny_on_first_deny`, so the PDP stops at the first
  document the caller may not delete. A decision it did not return counts as a deny.
- **Filtering a list.** The `list` decision on `GET /documents` is about the collection, not about
  the documents in it: it lets the handler run, and the handler decides what it returns. So
  `DocumentController` asks the PDP about every document in one Access Evaluations request, with
  the same `read`, subject and context as reading one, and returns only the permitted ones. A
  decision per document needs a PDP that can decide about each of them; this realm knows only the
  documents it was created with, so a document created later is never listed (Cerbos, whose rules
  cover every document, lists it). With pagination, filter before paging, or the pages come back
  short and the totals count documents the caller cannot see.
- **The PEP's own identity.** With Keycloak as the PDP, the application authenticates to it as the
  confidential client `document-portal`, with the client credentials grant.
  `authzen.pdp.client-registration-id` names the registration of Spring Security's OAuth 2.0 client
  that obtains, caches and renews the token, and `DocumentsApplication` adds timeouts to its token
  requests. The starter never forwards the caller's token.
- **DPoP-bound PEP tokens.** With the Spring profile `dpop`, the PEP's tokens are bound to a key
  (RFC 9449), so a stolen token alone cannot ask the PDP.
  [`DpopKeyConfiguration`](src/main/java/io/github/authzenenforcer/examples/springbootmvc/DpopKeyConfiguration.java)
  defines a `DpopSigner` bean, and the starter sends a proof of its key with every token request and
  every request to the PDP. See [With DPoP-bound tokens](#with-dpop-bound-tokens).
- **Tokens issued for this API only.** Spring Security accepts an access token of the realm only
  if its audience is `documents-api`, which the realm adds to the tokens of `documents-cli`. Any
  other token of the realm, such as the one the PEP obtains for the PDP, gets `401`.
- **Answers.** No token, or a token not issued for this API: `401` with Spring Security's
  challenge. A deny or a PDP failure: `403`.
- **Metrics and health.** With `authzen-enforcer-micrometer` and Spring Boot Actuator on the
  classpath, the starter records the meters of the PDP client and of the enforcer by itself; no
  code is needed. Actuator answers on a port of its own, `9081`, bound to `127.0.0.1`, so neither
  the metrics nor the health details are reachable through the API. The opt-in `authzen` health
  indicator shows the state of the client's circuit breakers and of the last metadata refresh,
  without calling the PDP. See [Metrics and health](#metrics-and-health).
- **Tracing.** With `authzen-enforcer-opentelemetry` and Spring Boot's OpenTelemetry starter, every
  call to the PDP is a span in the trace of its request, and the PDP gets that trace in the
  `traceparent` header. The spans go to the log here. See [Tracing](#tracing).

## Running it

From the repository root:

```bash
spring-boot-mvc/run.sh         # start Keycloak and the application, and show a few calls
spring-boot-mvc/run.sh stop    # stop both
```

[`run.sh`](run.sh) starts the Keycloak of this repository, builds the application, starts it in
the background on port `8081` and calls it as a few users:

```text
Calls to the application, http://127.0.0.1:8081:
  200 bob reads the handbook
  403 bob deletes the handbook (only admins may)
  401 a caller without a token reads the handbook
```

Both keep running until `run.sh stop`, so that you can make your own calls; the script prints how.
The log of the application is in `app.log`.

The secrets of the realm, the client secret of the PEP and the users' password, are in `.env` in
the repository root. The first run creates it with random values; Git ignores it, and Docker
Compose, the application and the script read it, so they always agree. For your own calls, load it
into your shell:

```bash
set -a; . ./.env; set +a
TOKEN=$(curl -s http://127.0.0.1:$KEYCLOAK_PORT/realms/authzen-examples/protocol/openid-connect/token \
  -d grant_type=password -d client_id=documents-cli -d username=carol \
  --data-urlencode "password=$EXAMPLE_USER_PASSWORD" | jq -r .access_token)
curl -i -H "Authorization: Bearer $TOKEN" http://127.0.0.1:8081/documents
```

Keycloak issues the tokens and, unless Cerbos is chosen, makes the decisions; the application
serves the documents API. The users are `alice` (admin), `bob` (editor), `carol` (viewer), `dave`
(hr) and `erin` (no role); see the [main README](../README.md#the-scenario).

| Setting | |
|---|---|
| `KEYCLOAK_PORT=8180 spring-boot-mvc/run.sh` | Keycloak on another port than `8080`, for example when it is taken; kept in `.env` |
| `DEBUG=1 spring-boot-mvc/run.sh` | the application with a debugger port on `127.0.0.1:5005`, for your IDE's remote debugging |
| `PDP=cerbos spring-boot-mvc/run.sh` | Cerbos as the PDP; see [With Cerbos as the PDP](#with-cerbos-as-the-pdp) |
| `CERBOS_PORT=3692 PDP=cerbos spring-boot-mvc/run.sh` | Cerbos on another port than `3592` |
| `JAEGER=1 spring-boot-mvc/run.sh` | the spans of the application and of Keycloak in Jaeger; see [Traces in Jaeger](#traces-in-jaeger) |
| `MANAGEMENT_SERVER_PORT=9181 spring-boot-mvc/run.sh` | Actuator on another port than `9081`, for example when it is taken |

`documents-cli` is a public client with the password grant, which the realm has for this example
only. A real client signs users in with the authorization code flow.

### The decision check

`spring-boot-mvc/run.sh check` runs the application with `--example.check=true`: it calls its own
endpoints as the users of the realm and prints every status. It then checks Actuator, prints the
meters these calls recorded and the spans of one request, and exits with status 1 if a status, a
meter or a span differs from the expected one; the trace id differs on every run. CI runs it.

```text
A document
  200 bob reads the handbook, in the trace of the caller
  403 erin, who has no role, reads the handbook
  401 an anonymous caller reads the handbook
  200 bob downloads the handbook (explicit values)
  403 erin downloads the handbook (explicit values)
  200 bob updates the handbook
  403 bob deletes the handbook
  403 dave (hr) reads the salary report without MFA
  401 the PEP's own token reads the handbook

The document collection
  200 carol lists the documents: [handbook, release-notes]
  403 erin, who has no role, lists the documents
  403 carol creates a document
  201 bob creates a document
  200 bob lists the documents: [handbook, release-notes]
  204 alice deletes the handbook

Several documents at once
  403 bob deletes the release notes and the salary report
  403 alice deletes the release notes and a document that does not exist
  204 alice deletes the release notes and the salary report

Actuator
  200 the authzen health indicator
  200 the meter authzen.enforcements
  404 Actuator on the port of the API

Metrics
  6   authzen.client.calls exception=none operation=evaluation outcome=deny
  7   authzen.client.calls exception=none operation=evaluation outcome=permit
  5   authzen.client.calls exception=none operation=evaluations outcome=completed
  6   authzen.enforcements outcome=denied
  7   authzen.enforcements outcome=permitted
  1   authzen.enforcements outcome=unauthenticated

Tracing
  http get /documents/{id}   SERVER    trace efb6a10503b48ee8163b5c1966b48df0
  └─ authzen evaluation      INTERNAL  authzen.outcome=permit
     └─ POST                 CLIENT    http.response.status_code=200
  18 of 18 calls to the PDP joined the trace of their request

All statuses, meters and spans are as expected.
```

### With Cerbos as the PDP

```bash
PDP=cerbos spring-boot-mvc/run.sh          # start Keycloak, Cerbos and the application
PDP=cerbos spring-boot-mvc/run.sh check    # the decision check, against Cerbos
```

The application is the same. The Spring profile `cerbos`
([`application-cerbos.yaml`](src/main/resources/application-cerbos.yaml)) takes the place of the
default profile `keycloak` ([`application-keycloak.yaml`](src/main/resources/application-keycloak.yaml)),
and only the configuration differs:

- `authzen.pdp.url` names Cerbos. The realm still issues the callers' tokens (`example.realm-url`).
- No `authzen.pdp.client-registration-id`: Cerbos does not authenticate PEPs in its default
  configuration, so the PEP sends no token.
- `authzen.enforcer.subject.properties` adds the realm roles of the token as `cerbos.roles` and
  its `acr` claim as `acr`. Cerbos does not look up the roles of a subject, and it passes none of
  the PEP's AuthZEN `context` entries to its policies: the `context.mfa` of reading a document is
  sent but not used, and the policy of the salary report reads `acr` instead.

The roles are in a claim of the token here, so a claim mapping sends them. An application that
holds the roles as Spring Security's granted authorities, for example from a `UserDetailsService`,
a login or a `JwtAuthenticationConverter` that merges or renames them, sends those instead:
`authzen.enforcer.subject.authorities.property: cerbos.roles` with `prefix: ROLE_`.

The decision check expects the same results, except for documents that the realm does not know:
the rules of Cerbos cover every document, so bob's new one is listed, and the bulk delete with a
document that does not exist gets `404` instead of `403`. Nothing is deleted in either case.

```text
  200 bob lists the documents: [document-4, handbook, release-notes]
  404 alice deletes the release notes and a document that does not exist
```

The meters and the spans are the same. The [main README](../README.md#cerbos-as-an-authzen-pdp)
describes how Cerbos behaves as an AuthZEN PDP.

### With DPoP-bound tokens

```bash
DPOP=1 spring-boot-mvc/run.sh          # start Keycloak and the application, with the profile dpop
DPOP=1 spring-boot-mvc/run.sh check    # the decision check, with a DPoP section
```

The Spring profile `dpop` adds one bean to the default profile `keycloak`: the `DpopSigner` of
[`DpopKeyConfiguration`](src/main/java/io/github/authzenenforcer/examples/springbootmvc/DpopKeyConfiguration.java).
The registration `pdp` stays, and the realm needs no setting: Keycloak binds the token to the key
when the token request carries a proof. With the bean, the starter

- sends a new proof with every token request, and `Authorization: DPoP` with a new proof with every
  request to the PDP, retries included;
- refuses a token of another type than `DPoP`, so the PEP never falls back to a bearer token;
- obtains the token with its own client, which adds the proofs and uses `authzen.pdp.connect-timeout`
  and `authzen.pdp.request-timeout`. The profile leaves out the `tokenResponseClient` bean of
  `DocumentsApplication`: the starter does not start next to a token client of the application
  while DPoP is on.

The key is an EC key on P-256 for ES256, created at every start, so the example needs no key file. In
production, load the key from a keystore, or keep it in an HSM or a key management service.

The decision check expects the same results and adds a section that asks the PDP directly, with a
token bound to the same key:

```text
DPoP
  DPoP the type of the PEP's token, requested with a proof
  200 the PDP answers the token with a proof of its key
  401 the PDP refuses the same proof again (a replay)
  401 the PDP refuses a proof of another key (a stolen token)
  401 the PDP refuses a proof for another endpoint
  401 the PDP refuses the token without a proof
  401 the PDP refuses the token as a bearer token
```

DPoP needs Keycloak as the PDP: the PEP sends Cerbos no token, so `run.sh` refuses `DPOP=1` with
`PDP=cerbos`.

## Metrics and health

The starter configures metrics when `authzen-enforcer-micrometer` is present and there is a
`MeterRegistry`, which `spring-boot-starter-actuator` provides. While the application runs:

```bash
curl -s http://127.0.0.1:9081/actuator/metrics | jq '.names[] | select(startswith("authzen"))'
curl -s 'http://127.0.0.1:9081/actuator/metrics/authzen.enforcements?tag=outcome:denied' | jq
curl -s http://127.0.0.1:9081/actuator/health/authzen | jq
```

Without a tag filter, `/actuator/metrics/<name>` adds up the values of every tag combination:
`authzen.enforcements` alone counts all requests, whatever their outcome. Filter with one or more
`tag=key:value` parameters, such as `?tag=operation:evaluation&tag=outcome:deny` on
`authzen.client.calls`; a tag value that no meter has answers `404`.

- `authzen.enforcements` counts the requests the starter handled, by outcome: `permitted`,
  `denied`, `unauthenticated` (no token, no call to the PDP) and others. `failed_open` would count
  requests let through without a decision, which deserves an alert; this example never fails open.
- `authzen.client.calls` counts the calls to the PDP by operation and outcome: one `evaluation` per
  enforcement with a caller, and the `evaluations` of the handlers that ask the PDP themselves.
- `authzen.client.attempts`, `authzen.client.breaker.*`, `authzen.client.metadata.refreshes` and
  the `listener.dropped` counters complete them.

No tag carries a subject, resource or request id, so the number of time series stays bounded.

`/actuator/metrics` shows the current values, for a look at a running application; it keeps no
history. The meters are kept in memory by Spring Boot's default registry. To collect them over time,
add the `micrometer-registry-*` module of your monitoring system: depending on the system, its
registry publishes an endpoint for the system to read or sends the meters itself. Nothing else
changes.

The `authzen` health indicator is opt-in (`management.health.authzen.enabled`). It reads the state
of the client without contacting the PDP, and it is `DOWN` while calls deny at once, for example
while a circuit breaker is open. It counts towards `/actuator/health`, but not towards the liveness
and readiness groups: an outage of the PDP would take every instance out of service at once, while
enforcement already denies on its own.

Actuator listens on `127.0.0.1:9081`, a port of its own, so that the metrics and the health details
stay off the API. Choose another port with `MANAGEMENT_SERVER_PORT` or
`--management.server.port`. On the port of the API, Spring Boot would serve Actuator on every
interface of the API and ignore `management.server.address`, so
[`DocumentsApplication`](src/main/java/io/github/authzenenforcer/examples/springbootmvc/DocumentsApplication.java)
refuses to start, with exit status 2, if the two ports are the same or the address is not a
loopback address. Actuator has no authentication here: every user of this machine can read it. On
a shared host, protect it, for example with a security filter chain of its own.

## Tracing

With `authzen-enforcer-opentelemetry` and Spring Boot's `spring-boot-starter-opentelemetry` on the
classpath, the starter records the spans of the PDP client by itself, in the trace of the request:
the span of the request, a span for each call to the PDP under it, and a span for each HTTP
exchange with the PDP under that. It sends the exchange's trace context to the PDP in the W3C
`traceparent` header, so a PDP that records traces, such as Keycloak with tracing enabled, adds
its own spans under the exchange. No code is needed.

By default, no tracing backend runs here.
[`DocumentsApplication`](src/main/java/io/github/authzenenforcer/examples/springbootmvc/DocumentsApplication.java)
defines a `LoggingSpanExporter` bean, so every span is written to `app.log` when it ends:

```text
... LoggingSpanExporter : 'POST' : efb6a10503b48ee8163b5c1966b48df0 9896d546e5185f75 CLIENT [tracer: io.github.authzenenforcer:] {authzen.request_id="9b9a967e-...", http.request.method="POST", http.response.status_code=200, ...}
... LoggingSpanExporter : 'authzen evaluation' : efb6a10503b48ee8163b5c1966b48df0 c2886a2382368c4b INTERNAL [tracer: io.github.authzenenforcer:] {authzen.action.name="read", authzen.operation="evaluation", authzen.outcome="permit", authzen.resource.type="document"}
... LoggingSpanExporter : 'http get /documents/{id}' : efb6a10503b48ee8163b5c1966b48df0 f41c014a826f910e SERVER [tracer: org.springframework.boot:4.1.2] {http.url="/documents/handbook", method="GET", status="200", uri="/documents/{id}", ...}
```

All three spans share the trace id. The `authzen evaluation` span names the operation, the action,
the type of the resource and the outcome; the spans of authzen-enforcer carry no subject id, no
resource id and no value of the properties or the context. Spring Boot's span of the request
carries its path, such as `/documents/handbook`, and so the id of the document. To send the spans to a tracing backend, set
`management.opentelemetry.tracing.export.otlp.endpoint` and remove the bean, or keep it next to
the OTLP export while you look at the traces.

`application.yaml` samples every request, so that each one shows up in the log; Spring Boot
samples 10% by default, and an application under load keeps a part only. It also turns off the
spans of Spring Security's filters, to keep the traces short, and the OTLP export of the metrics,
since no collector runs here.

The decision check sends one request with a `traceparent` of its own, as a caller that is already
part of a trace would, and prints that request's spans. It checks that the call to the PDP joined
the caller's trace, and that each of the 18 calls to the PDP the check causes, the handlers' own
included, has the span of its request as its parent instead of starting a trace of its own.

### Traces in Jaeger

`JAEGER=1` starts Jaeger next to Keycloak, with tracing on in Keycloak, and sends the application's
spans to Jaeger as well as to the log; see the [main README](../README.md#traces-in-jaeger):

```bash
JAEGER=1 spring-boot-mvc/run.sh          # then open http://127.0.0.1:16686 and choose the service spring-boot-mvc
JAEGER=1 spring-boot-mvc/run.sh check    # the decision check, and the traces in Jaeger
```

Every exchange with the PDP then has Keycloak's span under it, in the trace of the request. After
its own sections, the check runs [`jaeger/check-traces.sh`](../jaeger/check-traces.sh), which
exits with status 1 unless each of the 18 exchanges of the run has one; CI runs it:

```text
Traces in Jaeger (http://127.0.0.1:16686)
  trace b43d64a3c28b23fa3f9bf3aba6bae669
  spring-boot-mvc: http delete /documents/{id} (SERVER)
     └─ spring-boot-mvc: authzen evaluation (INTERNAL)
        └─ spring-boot-mvc: POST (CLIENT)
           └─ keycloak: POST /realms/{realm}/{extension}/access/v1/evaluation (SERVER)
  18 of 18 exchanges with the PDP have the span of Keycloak under them
```

`JAEGER=1` needs Keycloak as the PDP, whose spans it shows; it works with `DPOP=1` as well.

## Configuration

[`application.yaml`](src/main/resources/application.yaml) has defaults that fit the containers of
this repository; the settings of the PDP are in
[`application-keycloak.yaml`](src/main/resources/application-keycloak.yaml), the default profile,
and [`application-cerbos.yaml`](src/main/resources/application-cerbos.yaml). Override them on the
command line, such as `--example.realm-url=http://127.0.0.1:8180/realms/authzen-examples`, or with
environment variables, such as `EXAMPLE_REALM_URL`.

| Setting | Default | |
|---|---|---|
| `example.realm-url` | `http://127.0.0.1:8080/realms/authzen-examples` | The realm that issues the callers' tokens |
| `authzen.pdp.url` | the realm; `http://127.0.0.1:3592` with `cerbos` | The PDP |
| `authzen.enforcer.subject.id-claim` | `preferred_username` | The realm's policies name users by username |
| `authzen.enforcer.resource.singularize` | `true` | `/documents/{id}` becomes the type `document` |
| `server.port` | `8081` | Keycloak uses `8080` |
| `authzen.pdp.client-registration-id` | `pdp`; not set with `cerbos` | The registration that obtains the PEP's token |
| Profile `dpop` | off; on with `DPOP=1` in `run.sh` | DPoP-bound PEP tokens, with the key of a `DpopSigner` bean |
| `example.pep-client-id` | `document-portal` | The PEP's client in the realm; its secret comes from `DOCUMENT_PORTAL_CLIENT_SECRET` |
| `authzen.enforcer.subject.properties` | with `cerbos`: `cerbos.roles`, `acr` | Claims sent as subject properties |
| `management.server.port` | `9081` | Actuator, on `127.0.0.1` only |
| `management.health.authzen.enabled` | `true` | The `authzen` health indicator, off by default in the starter |
| `management.tracing.sampling.probability` | `1.0` | Every request is traced; Spring Boot's default is `0.1` |
| `spring.application.name` | `spring-boot-mvc` | The service of the spans in a tracing backend |
| `management.opentelemetry.tracing.export.otlp.endpoint` | not set; Jaeger's receiver with `JAEGER=1` | Sends the spans to a tracing backend as well |
| `example.user-client-id` | `documents-cli` | The client the decision check gets user tokens from; the password comes from `EXAMPLE_USER_PASSWORD` |
| `example.pdp-decides-new-documents` | `false`; `true` with `cerbos` | What the decision check expects of documents the realm does not know |

## Not shown

- `resource.properties` of a document, such as its `status`: this example sends none, so the rule
  for updating the release notes (`status` must be `draft`) always denies here, with either PDP.
  Since authzen-enforcer 0.6.0, an application defines them with
  `@CheckPermission(resourceProperties = "name=expression")` or loads them from its own store with a
  `ResourcePropertyLoader` bean; see
  [Properties the request does not hold](https://github.com/authzenenforcer/authzen-enforcer/blob/v0.6.0/docs/spring-boot.md#properties-the-request-does-not-hold).
  [spring-boot-cerbos](../spring-boot-cerbos), an example built for Cerbos, loads such attributes
  and has policies on them.
- The client subject (`{"type": "client", "id": "document-portal"}`): the subject is always the
  caller of the request.
