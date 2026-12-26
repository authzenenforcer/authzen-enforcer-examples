# quarkus-rest

The document portal of the other examples as a Quarkus 4 application with Quarkus REST. The extension
[`quarkus-authzen-enforcer`](https://github.com/quarkiverse/quarkus-authzen-enforcer) asks the PDP
before a resource method runs, through the annotations of Quarkus Security.

> The extension is experimental. This example uses 0.1.0, which brings authzen-enforcer 0.8.0. It
> needs Java 21, so the root `pom.xml` builds this example on Java 21 and later only.

## What it shows

- **Inference.** [`DocumentResource`](src/main/java/io/github/authzenenforcer/examples/quarkusrest/DocumentResource.java)
  is bound to the policy `authzen` with `@AuthorizationPolicy` and names no action and no resource.
  `GET /documents/handbook` becomes `read` on `{"type": "document", "id": "handbook"}`, and
  `GET /documents` becomes `list` on `{"type": "collection", "id": "document"}`.
- **Explicit values.** The route of `POST /documents/{id}/publish` does not tell the action, so its
  requests would be denied. The method is bound to `authzen:publish`, whose values are in
  [`application.properties`](src/main/resources/application.properties): `update` on the document.
- **Resource properties from the application's store.** The realm lets editors update the release notes
  only while `resource.properties.status` is `draft`.
  [`DocumentStatus`](src/main/java/io/github/authzenenforcer/examples/quarkusrest/DocumentStatus.java),
  a `ResourcePropertyLoader` bean, sends the status that the application knows. Once bob has
  published the release notes, he can no longer update them. A document that does not exist gets
  `403` without asking the PDP, so the answer does not tell which documents exist.
- **`@PermissionsAllowed`.** [`HandbookResource`](src/main/java/io/github/authzenenforcer/examples/quarkusrest/HandbookResource.java)
  names permissions such as `handbook:read` and nothing of AuthZEN. With
  `quarkus.authzen-enforcer.permissions.enabled`, the PDP answers them. Two actions on the same name,
  `{"handbook:read", "handbook:update"}`, are one Access Evaluations request, and both must be permitted.
- **Permission checks in code.** `GET /documents` lists only what the caller may read: for each
  document it calls `SecurityIdentity.checkPermissionBlocking`, which the PDP answers as well. That is
  one request per document; for long lists, inject the extension's `AuthZenClient` and ask about all of
  them in one Access Evaluations request, as [spring-boot-mvc](../spring-boot-mvc) does.
- **The PEP's own token.** The Quarkus OIDC client obtains it with the client credentials grant. The
  caller's token is never sent to the PDP.
- **Denied unless annotated.** `quarkus.security.jaxrs.deny-unannotated-endpoints` denies an endpoint
  that somebody adds without a security annotation.
- **Answers.** No token, or a token not issued for this API: `401`. A deny, a document that does not
  exist, or a PDP that gives no decision: `403`.

## Running it

From the repository root:

```bash
quarkus-rest/run.sh         # start Keycloak and the application, and show a few calls
quarkus-rest/run.sh dev     # the same in Quarkus dev mode, with the Dev UI
quarkus-rest/run.sh stop    # stop the application and the containers
```

[`run.sh`](run.sh) builds the application, starts it in the background on port `8084` and calls it:

```text
Calls to the application, http://127.0.0.1:8084, with keycloak as the PDP:
  200 bob reads the handbook
  403 bob deletes the handbook (only admins may)
  401 a caller without a token reads the handbook
```

It keeps running until `run.sh stop`, so that you can make your own calls; the script prints how. The
log is in `app-quarkus.log`. The secrets of the realm are in `.env` in the repository root, as for the
other examples; see [spring-boot-mvc](../spring-boot-mvc/README.md#running-it). Quarkus also reads that
file by itself when it is started in the repository root. The users are `alice` (admin), `bob`
(editor), `carol` (viewer), `dave` (hr) and `erin` (no role); see the
[main README](../README.md#the-scenario).

| Setting | |
|---|---|
| `KEYCLOAK_PORT=8180 quarkus-rest/run.sh` | Keycloak on another port than `8080`, for example when it is taken; kept in `.env` |
| `PDP=cerbos quarkus-rest/run.sh` | Cerbos as the PDP; see [With Cerbos as the PDP](#with-cerbos-as-the-pdp) |
| `CERBOS_PORT=3692 PDP=cerbos quarkus-rest/run.sh` | Cerbos on another port than `3592` |
| `JAEGER=1 quarkus-rest/run.sh` | the spans of the application and of Keycloak in Jaeger; see [Metrics, health and traces](#metrics-health-and-traces) |

The settings work with `dev` and `check` too.

### Dev mode

`run.sh dev` runs `quarkus:dev` with the secrets and the address of the realm. The Dev UI is at
<http://127.0.0.1:8084/q/dev-ui>. The card of the extension has a page with every route and the
request that it is inferred to, one with the state of the PDP client, and one with the recent decisions.

### The decision check

`quarkus-rest/run.sh check` starts the application, runs
[`check-decisions.sh`](check-decisions.sh) against it and stops it. The script calls the endpoints as
the users of the realm and exits with status 1 if a status, a list or a meter differs from the
expected one. CI runs it.

```text
A document, with the policy authzen
  200 bob reads the handbook
  403 erin, who has no role, reads the handbook
  401 a caller without a token reads the handbook
  401 the PEP's own token, not issued for this API, reads the handbook
  204 bob updates the handbook
  403 bob deletes the handbook
  403 dave (hr) reads the salary report without a second factor
  403 alice deletes a document that does not exist

The release notes: the status from the library, and the policy authzen:publish
  204 bob updates the release notes, a draft
  403 carol publishes the release notes
  204 bob publishes the release notes
  403 bob updates the release notes, now published

The document collection, filtered with permission checks
  200 ["handbook","release-notes"] carol lists the documents
  403 erin lists the documents
  403 carol creates a document
  201 bob creates a document
  200 ["handbook","release-notes"] bob lists the documents

The handbook, with @PermissionsAllowed
  200 carol reads it
  403 erin reads it
  401 a caller without a token reads it
  Written by the check|Written by the check|200 bob adds a paragraph (read and update) and gets the whole text
  403 carol adds a paragraph (read, but not update)
  204 alice deletes the handbook

Metrics and health, on 127.0.0.1 only
  UP the readiness check authzen
  404 the metrics on the port of the API
  14 authzen_enforcements_seconds_count outcome="permitted"
  12 authzen_enforcements_seconds_count outcome="denied"
  1 authzen_enforcements_seconds_count outcome="refused"
  1 authzen_enforcements_seconds_count outcome="unauthenticated"
  2 authzen_client_calls_seconds_count operation="evaluations"

All results are as expected.
```

The realm decides only about the documents it knows, so bob's new one is not listed. Nobody can read
the salary report here: the realm wants `context.mfa`, which this application does not send, since the
explicit context of a policy holds fixed values and path parameters, not claims.

### With Cerbos as the PDP

```bash
PDP=cerbos quarkus-rest/run.sh          # start Keycloak, Cerbos and the application
PDP=cerbos quarkus-rest/run.sh check    # the decision check, against Cerbos
```

The code and the build are the same. The Quarkus profile `cerbos`
([`application-cerbos.properties`](src/main/resources/application-cerbos.properties)) is chosen when the
application starts, and only the configuration differs:

- `quarkus.authzen-enforcer.pdp.url` names Cerbos. The realm still issues the callers' tokens.
- `quarkus.authzen-enforcer.oidc-client.enabled=false`: Cerbos does not authenticate PEPs in its default
  configuration, so the PEP sends no token.
- `quarkus.authzen-enforcer.subject.roles.property=cerbos.roles`: Cerbos does not look up the roles of a
  subject, so the PEP sends those of the `SecurityIdentity`.
- `quarkus.authzen-enforcer.subject.properties.acr=acr`: how the caller signed in, for the policy of the
  salary report.

The results differ in one place. The rules of Cerbos cover every document, so bob's new one is listed,
and one more enforcement is permitted:

```text
  200 ["document-4","handbook","release-notes"] bob lists the documents
```

### Metrics, health and traces

Metrics and health need only the Quarkus extensions in the `pom.xml` and
`quarkus.authzen-enforcer.metrics.enabled` and `health.enabled`. They answer on the management port
`9084`, on `127.0.0.1` only, because neither authenticates:

```bash
curl -s http://127.0.0.1:9084/q/metrics | grep authzen_enforcements
curl -s http://127.0.0.1:9084/q/health/ready | jq
```

The readiness check `authzen` reads the state of the PDP client and never calls the PDP. While it is
down, a load balancer would send no requests to the application, so enable it only if that is what an
unavailable PDP should do.

Tracing is off by default because no tracing backend runs. With `JAEGER=1`, `run.sh` starts
[Jaeger](../README.md#traces-in-jaeger) and turns on the OpenTelemetry of Quarkus, and `run.sh check`
also checks that every exchange with the PDP has Keycloak's span under it:

```text
Traces in Jaeger (http://127.0.0.1:16686)
  trace 4059cc50aac4352ddd056d6b75b11724
  quarkus-rest: POST /handbook/paragraphs (SERVER)
     └─ quarkus-rest: authzen evaluations (INTERNAL)
        └─ quarkus-rest: POST (CLIENT)
           └─ keycloak: POST /realms/{realm}/{extension}/access/v1/evaluations (SERVER)
  26 of 26 exchanges with the PDP have the span of Keycloak under them
```

Quarkus samples 10% of the requests by default; this example records all of them with
`quarkus.otel.traces.sampler.arg=1.0`.

## Not shown

- DPoP-bound tokens for the PEP. The OIDC client supplies bearer tokens; for DPoP, the extension takes
  a `CredentialProvider` bean.
- A native build.

The [documentation of the extension](https://docs.quarkiverse.io/quarkus-authzen-enforcer/dev/)
describes every setting, and
[migrating from quarkus-keycloak-authorization](https://docs.quarkiverse.io/quarkus-authzen-enforcer/dev/migration-from-keycloak-authorization.html).
