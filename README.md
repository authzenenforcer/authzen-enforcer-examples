# authzen-enforcer-examples

Runnable examples for [authzen-enforcer](https://github.com/authzenenforcer/authzen-enforcer), a
Java SDK that acts as a **Policy Enforcement Point (PEP)** for the
[OpenID AuthZEN Authorization API](https://openid.net/wg/authzen/).

> **Status:** work in progress. The examples are being added; see the list below.
>
> This is an independent project. It is not affiliated with or endorsed by the OpenID Foundation.

## What is here

Every example is a standalone Maven project. You can copy a single directory and build it on its
own; it uses the latest release of authzen-enforcer, or of its Quarkus extension, from Maven Central. The `pom.xml` in the
repository root only builds all examples at once.

All examples talk to the same Policy Decision Point (PDP): a [Keycloak](https://www.keycloak.org/)
container with the experimental AuthZEN feature enabled and a realm prepared for these examples.
The Spring examples and the Quarkus example can ask [Cerbos](https://www.cerbos.dev/) instead, with
the same code and another profile, while Keycloak still issues the tokens; see
[Cerbos as an AuthZEN PDP](#cerbos-as-an-authzen-pdp). One example is built for Cerbos and uses
what only Cerbos offers.

| Example | Shows | Status |
|---|---|---|
| [`plain-java`](plain-java) | Metadata discovery, single and batch evaluations, a credential provider, fail-closed decisions, the circuit breaker, metrics with Micrometer, traces with OpenTelemetry | Available |
| [`spring-boot-mvc`](spring-boot-mvc) | `@CheckPermission` in Spring MVC with Spring Security: inferred actions and resources, explicit values, context from claims, a batch with `deny_on_first_deny`, DPoP-bound PEP tokens, metrics and health with Actuator, traces with OpenTelemetry | Available |
| [`spring-boot-webflux`](spring-boot-webflux) | The same application on Spring WebFlux: reactive enforcement, the reactive OAuth 2.0 client with DPoP-bound tokens, explicit values of a route in the configuration, batches with `ReactiveAuthZenClient`, traces in the request's trace | Available |
| [`spring-boot-cerbos`](spring-boot-cerbos) | An application built for Cerbos: policies on attributes of the resource, loaded from the application's table with a `ResourcePropertyLoader`, and lists filtered with Cerbos's query plans, which are not part of AuthZEN | Available |
| [`quarkus-rest`](quarkus-rest) | A Quarkus REST application with the extension `quarkus-authzen-enforcer`: `@AuthorizationPolicy` with inferred and explicit values, `@PermissionsAllowed` answered by the PDP, resource properties from the application's store, metrics, health, traces and the Dev UI | Available |

Every example except spring-boot-cerbos records its calls to the PDP as OpenTelemetry spans in the
trace of the application, and sends that trace to the PDP in the `traceparent` header; quarkus-rest
does so with `JAEGER=1` only. With
[Jaeger](#traces-in-jaeger), one trace shows a request, its calls to the PDP and what Keycloak did
for each of them.

## Requirements

- Java 17 or later; Java 21 or later for quarkus-rest
- Maven 3.9 or later
- Docker with Docker Compose
- `curl` and `jq` for the decision check script

## Starting the PDP

```bash
export DOCUMENT_PORTAL_CLIENT_SECRET=$(openssl rand -hex 24)
export EXAMPLE_USER_PASSWORD=$(openssl rand -hex 24)
docker compose up --wait
```

Keycloak listens on `http://127.0.0.1:8080`; `KEYCLOAK_ADDRESS` and `KEYCLOAK_PORT` change the
address and the port. The realm file
contains no secrets: Keycloak reads the client secret and the users' password from the environment
when it imports the realm, and the examples read them from the same variables. The realm is imported at the first start only;
`docker compose down` removes the container, and the next start imports the file again.

To look at the realm in the admin console, also set an administrator before the first start; it is
only created then, so a running Keycloak needs `docker compose down` first:

```bash
export KC_BOOTSTRAP_ADMIN_USERNAME=admin
export KC_BOOTSTRAP_ADMIN_PASSWORD=$(openssl rand -hex 12)
```

The console is at `http://127.0.0.1:8080/admin` (or the port in `KEYCLOAK_PORT`). The decisions
come from the authorization settings of the client `document-portal`: realm `authzen-examples` →
Clients → `document-portal` → Authorization.

To check that the PDP makes the decisions described below:

```bash
keycloak/check-decisions.sh
```

The script follows `KEYCLOAK_PORT`; for a PDP elsewhere, set `PDP_URL` (the realm URL), and
`TOKEN_URL` or `CLIENT_ID` if they differ from Keycloak's defaults.

`docker compose down` stops Keycloak.

## Running an example

With the PDP running and `DOCUMENT_PORTAL_CLIENT_SECRET` set in the same shell:

```bash
mvn -q -f plain-java compile exec:java
```

The Spring and Quarkus examples are applications that keep running; their scripts start the PDP as well and
keep the secrets in `.env`, see [spring-boot-mvc](spring-boot-mvc/README.md),
[spring-boot-webflux](spring-boot-webflux/README.md),
[spring-boot-cerbos](spring-boot-cerbos/README.md) and [quarkus-rest](quarkus-rest/README.md):

```bash
spring-boot-mvc/run.sh               # on port 8081
spring-boot-webflux/run.sh           # on port 8082
PDP=cerbos spring-boot-mvc/run.sh    # with Cerbos as the PDP
DPOP=1 spring-boot-mvc/run.sh        # with DPoP-bound tokens for the PEP
JAEGER=1 spring-boot-mvc/run.sh      # with the traces in Jaeger
spring-boot-cerbos/run.sh            # on port 8083, with Cerbos
quarkus-rest/run.sh                  # on port 8084
```

Each example compares the decisions it gets with the expected ones and exits with
status 1 if any differ. The PDP URL and the other settings have defaults that fit this Keycloak;
`-D` on the command line overrides them, as each example's README describes. `mvn verify` in the
repository root builds all examples, on Java 17 without quarkus-rest.

## The scenario

The examples play the backend of a company's document portal. The backend is the PEP: it asks the
PDP whether a user may perform an action on a document. The realm `authzen-examples`
([`keycloak/authzen-examples-realm.json`](keycloak/authzen-examples-realm.json)) contains:

**The PEP.** The confidential client `document-portal`. It obtains its access token with the client
credentials grant and calls the AuthZEN endpoints with it: in `plain-java` with a small token client
of its own, in the Spring Boot examples with Spring Security's OAuth 2.0 client, and in quarkus-rest
with the Quarkus OIDC client.

**The users' client.** The public client `documents-cli` signs the users in with the password grant,
for the decision checks of the Spring Boot and Quarkus examples only. Its access tokens carry the audience
`documents-api`, which the examples' APIs require. All users share the password in
`EXAMPLE_USER_PASSWORD`.

**Users.**

| User | Role |
|---|---|
| `alice` | `admin` |
| `bob` | `editor` |
| `carol` | `viewer` |
| `dave` | `hr` |
| `erin` | no role |

**Resources and permissions.** Documents have the type `document`; the collection of documents is
`{"type": "collection", "id": "document"}`. Actions follow the authzen-enforcer convention: `read`,
`list`, `create`, `update` and `delete`.

| Resource | Action | Allowed for |
|---|---|---|
| `document:handbook` | `read` | every role |
| | `update` | `editor`, `admin` |
| | `delete` | `admin` |
| `document:release-notes` | `read` | every role |
| | `update` | `editor`, `admin`, while `resource.properties.status` is `draft` |
| | `delete` | `admin` |
| `document:salary-report` | `read`, `update` | `hr`, when `context.mfa` is `true` |
| | `delete` | `admin` |
| `collection:document` | `list` | every role |
| | `create` | `editor`, `admin` |

The service account of `document-portal` has the `viewer` role, so the portal itself, as the subject
`{"type": "client", "id": "document-portal"}`, can read the handbook and the release notes. This
stands for work that the portal does on its own behalf, such as building a search index.

Anything not listed is denied. That includes unknown users, resources and actions: Keycloak answers
them with `"decision": false`, not with an error.

## Keycloak as an AuthZEN PDP

AuthZEN support in Keycloak is experimental (`--features=authzen`, since 26.7). Dependabot proposes
new Keycloak versions for `compose.yaml`, and CI runs the decision check and the examples against
them. The behaviour below was checked with Keycloak 26.8.3 and affects how the examples are written:

- **The endpoints are below `/realms/{realm}/authzen`.** Use metadata discovery, which finds them;
  the default paths of the specification do not apply.
- **Only the Access Evaluation and Access Evaluations APIs** are available. There are no Search
  APIs, so the examples do not use them.
- **`resource.type` must equal the type of the Keycloak resource**, and `resource.id` is the
  resource's name. `action.name` is a scope name.
- **A client subject can only be the calling client.** A request with `subject.type` `client` is
  evaluated only when `subject.id` is the client ID of the PEP that sends it; any other client is
  denied.
- **`resource.properties` and `context` share one set of attributes.** Policies cannot tell which
  of the two a value came from, and the context wins when both use the same name
  ([keycloak/keycloak#54848](https://github.com/keycloak/keycloak/issues/54848)). The realm
  therefore uses different names (`status` for the resource, `mfa` for the context).
- **`action.properties` and unknown fields are rejected** with `400`
  ([keycloak/keycloak#54542](https://github.com/keycloak/keycloak/issues/54542)), so the examples do
  not send them.
- **`subject.properties` override the user's attributes** in Keycloak
  ([keycloak/keycloak#53328](https://github.com/keycloak/keycloak/issues/53328)). The realm does not
  base any decision on subject attributes.
- **DPoP-bound tokens need no client setting.** When the token request of the PEP carries a DPoP
  proof, Keycloak binds the token to its key. The AuthZEN endpoints then refuse the token without a
  proof, as a bearer token, with a proof of another key and with a proof for another endpoint.
  Keycloak does not ask for a DPoP nonce there. The Spring examples show it with `DPOP=1`.
- **Keycloak itself refuses a replayed proof.** It remembers the `jti` of every proof, with its
  `htu`, for the proof's lifetime plus the allowed clock skew, by default 10 and 15 seconds, and
  refuses a proof it has seen. This covers the AuthZEN endpoints because they run in Keycloak. A
  PDP outside Keycloak that accepts DPoP proofs has to remember their `jti` values itself;
  Keycloak's check covers only the requests that Keycloak receives.

## Cerbos as an AuthZEN PDP

[Cerbos](https://www.cerbos.dev/) decides with policies that grant actions on a kind of resource to
roles. The Spring examples use it with the Spring profile `cerbos`
([`application-cerbos.yaml`](spring-boot-mvc/src/main/resources/application-cerbos.yaml)),
quarkus-rest with the Quarkus profile `cerbos`
([`application-cerbos.properties`](quarkus-rest/src/main/resources/application-cerbos.properties)), and
the policies in [`cerbos/`](cerbos). `PDP=cerbos` makes their `run.sh` start it next to Keycloak,
which still issues the callers' tokens; on its own:

```bash
docker compose --profile cerbos up --wait
```

Its HTTP API listens on `http://127.0.0.1:3592`; `CERBOS_ADDRESS` and `CERBOS_PORT` change the
address and the port. The behaviour below was checked with Cerbos 0.58.0 in its default
configuration and affects how the profile is written:

- **The endpoints are at the default paths**, and Cerbos publishes metadata. Only the Access
  Evaluation and Access Evaluations APIs are available.
- **The PEP is not authenticated.** Cerbos answers without credentials and ignores an
  `Authorization` header, so the profile sends no token, and `compose.yaml` publishes Cerbos on
  this machine only. Anyone who can reach the API can ask it about any subject; restrict who can,
  for example with TLS and network policies.
- **The roles come with the request.** Cerbos does not look up a subject: it takes the roles from
  the subject property `cerbos.roles`, one property with a dot in its name, and the other subject
  properties as attributes of the principal. The profile sends the realm roles of the token
  (`realm_access.roles`); a user without a role sends none and is denied. Roles that an application
  holds as Spring Security authorities instead, for example from a `UserDetailsService` or a
  login, would be sent with `authzen.enforcer.subject.authorities.property`.
- **Only Cerbos's own `context` entries reach the policies** (`cerbos.requestId`, `cerbos.auxData`,
  `cerbos.includeMeta`); others, such as `mfa`, are accepted and not used. The rule of the salary
  report therefore reads how the user signed in from the subject: the profile sends the `acr`
  claim as a subject property. Cerbos could read the claims from the user's token in
  `cerbos.auxData`, but the PEP does not forward the user's token to the PDP.
- **A rule covers every resource of its kind,** also those created later. The policies name only
  the documents that the scenario treats differently, the salary report and the release notes. So
  unlike the realm, Cerbos lets bob list the document he creates, and lets alice delete a document
  that does not exist, which the application then answers with `404`. Policies on attributes of
  the documents, such as a classification, would need the PEP to send them;
  [spring-boot-cerbos](spring-boot-cerbos) has such policies, for reports.
- **Query plans are Cerbos's own API** (`/api/plan/resources`), not part of AuthZEN: Cerbos turns a
  policy into a condition that filters a data store, so that an application loads only what the
  caller may see. spring-boot-cerbos lists its reports with them.
- **A request without roles, an unknown kind or an action that no rule allows is a deny**
  (`"decision": false`), not an error.

## Traces in Jaeger

The examples write their spans to the log, keep them in memory or, in quarkus-rest, record none by
default, so no tracing backend is needed.
To look at whole traces, start [Jaeger](https://www.jaegertracing.io/) with the profile `jaeger`
and let Keycloak send its own spans to it:

```bash
KEYCLOAK_TRACING=true docker compose --profile jaeger up --wait
```

`JAEGER=1` in the `run.sh` of spring-boot-mvc, spring-boot-webflux and quarkus-rest does this, and
points the application at Jaeger, with `management.opentelemetry.tracing.export.otlp.endpoint` in Spring
Boot and `quarkus.otel.exporter.otlp.endpoint` in Quarkus; plain-java takes `-Dotlp.endpoint`:

```bash
JAEGER=1 spring-boot-mvc/run.sh
mvn -q -f plain-java compile exec:java -Dotlp.endpoint=http://127.0.0.1:4318/v1/traces
```

Without them, Keycloak runs without tracing, the Spring examples and plain-java keep their log or
in-memory export, and quarkus-rest records no spans. Jaeger publishes its UI on `http://127.0.0.1:16686` and its OTLP/HTTP receiver on
`http://127.0.0.1:4318`; `JAEGER_ADDRESS`, `JAEGER_UI_PORT` and `JAEGER_OTLP_PORT` change them.
Keycloak sends its spans to Jaeger inside the Compose network. Jaeger keeps the traces in memory
until the container stops, and neither the UI nor the receiver authenticates, so both are
published on this machine only.

In the UI, choose the service of an example, such as `spring-boot-mvc`, and **Find Traces**. Each
request is a trace; the PEP's exchange with the PDP has Keycloak's span under it, because Keycloak
continues the trace context that the PEP sends in `traceparent`:

```text
spring-boot-mvc   http get /documents/{id}                                SERVER
└─ spring-boot-mvc   authzen evaluation                                   INTERNAL
   └─ spring-boot-mvc   POST                                              CLIENT
      └─ keycloak   POST /realms/{realm}/{extension}/access/v1/evaluation SERVER
         ├─ keycloak   RealmsResource.resolveRealmExtension
         └─ keycloak   AuthZenResource.evaluate
            └─ keycloak   SELECT ... (one span for each database query)
```

Keycloak's spans show how long it took to decide and which queries it ran for a decision. They
carry the client id of the PEP, Keycloak's session ids and the address of the caller; the
queries are recorded with placeholders, without their values. Keycloak 26.8.3 also traces its
transaction commits.

The decision checks look at the traces too: with `JAEGER=1`, `run.sh check` and the CI run
[`jaeger/check-traces.sh`](jaeger/check-traces.sh), which fails unless every exchange of the
example that got an answer has Keycloak's span under it in the same trace:

```text
Traces in Jaeger (http://127.0.0.1:16686)
  trace 01024680d1aad2a9f7da2cd595d1eee4
  spring-boot-mvc: http post /documents/bulk-delete (SERVER)
     └─ spring-boot-mvc: authzen evaluations (INTERNAL)
        └─ spring-boot-mvc: POST (CLIENT)
           └─ keycloak: POST /realms/{realm}/{extension}/access/v1/evaluations (SERVER)
  18 of 18 exchanges with the PDP have the span of Keycloak under them
```

`compose.yaml` gives Keycloak the endpoint as the Quarkus property
`quarkus.otel.exporter.otlp.traces.endpoint`, which Keycloak's option `tracing-endpoint` maps to:
Keycloak warns about a `tracing-endpoint` given while tracing is off, so the option would add a
warning to every start without Jaeger. With tracing on, Keycloak suggests the option instead.
Cerbos is not part of this profile, and `run.sh` refuses `PDP=cerbos JAEGER=1`.

## License

[Apache License 2.0](LICENSE)
