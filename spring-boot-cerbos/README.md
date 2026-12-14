# spring-boot-cerbos

A Spring Boot 4 application with Spring MVC and Spring Security that is built for
[Cerbos](https://www.cerbos.dev/) as the PDP. It serves reports, each with a classification and an
owner, and Cerbos decides on those attributes rather than on the id of a report.

[spring-boot-mvc](../spring-boot-mvc) runs against Cerbos with the same code as against Keycloak,
which is what AuthZEN promises. This example does what only an application built for Cerbos would:
it lists reports with a query plan of Cerbos, an API of Cerbos's own that AuthZEN does not have.
The decisions about single reports still go through AuthZEN, with the starter
`authzen-enforcer-spring-boot-starter`.

> The starter is a preview, available since authzen-enforcer 0.2.0. This example uses 0.6.2. It
> needs 0.6.1 or later to run without Spring Security's OAuth 2.0 client, which it leaves out because
> Cerbos does not authenticate the PEP.

## What it shows

- **Policies on attributes, not ids.** The rules of [`cerbos/report.yaml`](../cerbos/report.yaml)
  name no report. They decide on `classification` (`public`, `internal` or `confidential`) and
  `owner`, so they cover every report, also those created later.
- **Attributes from the application's store.**
  [`ReportAttributes`](src/main/java/io/github/authzenenforcer/examples/springbootcerbos/ReportAttributes.java)
  is a `ResourcePropertyLoader` bean. For every question about a report, the starter adds the
  report's `classification` and `owner` from the table to `resource.properties`. A report that does
  not exist gets `403` without asking Cerbos: the status of a denial, so the answer does not tell
  which reports exist.
- **Inference.** [`ReportController`](src/main/java/io/github/authzenenforcer/examples/springbootcerbos/ReportController.java)
  names no action and no resource. `GET /reports/q3-forecast` becomes `read` on
  `{"type": "report", "id": "q3-forecast"}`, `PUT` is `update`, and `GET` and `POST /reports` are
  `list` and `create` on `{"type": "collection", "id": "report"}`.
- **Lists from a query plan.** The `list` decision lets the caller list the collection; which
  reports the list holds, a query plan decides. The handler asks Cerbos for a plan of `read`
  ([`CerbosQueryPlans`](src/main/java/io/github/authzenenforcer/examples/springbootcerbos/CerbosQueryPlans.java)),
  and Cerbos evaluates the policy as far as it can without a report:
  - `KIND_ALWAYS_ALLOWED`: every report, for an admin.
  - `KIND_ALWAYS_DENIED`: none, for hr, who reads no report.
  - `KIND_CONDITIONAL`: the part of the policy that depends on the report, such as
    `classification in ["public", "internal"] or owner == "bob"`.
    [`PlanConditions`](src/main/java/io/github/authzenenforcer/examples/springbootcerbos/PlanConditions.java)
    turns it into an SQL condition.

  The database returns only the reports the caller may read, however many there are, so pages cut
  from them would not come back short. The application in spring-boot-mvc asks the PDP about every
  document of the list instead, in one Access Evaluations request.
- **One policy for both.** The plan and the decisions about single reports come from the same
  policy and the same subject: the handler builds the plan's principal from the subject the starter
  sends, with `CallerSubjects`. The check reads every report as every user to show that a list
  holds exactly the reports that user may read.
- **Fail-closed translation.** `PlanConditions` knows the operators `and`, `or`, `not`, `eq`, `ne`
  and `in`, and the variables of a fixed map of columns (`request.resource.id`, the attributes
  `classification` and `owner`). The values of a plan become bound parameters, never SQL text.
  Anything else, such as an attribute without a column or an operator of a policy written later,
  lists nothing and logs a warning. When Cerbos does not answer a plan, the list is denied with
  `403`.
- **No token for Cerbos.** Cerbos does not authenticate the PEP in this configuration, so the
  application has no OAuth 2.0 client and sends no token, neither to the AuthZEN API nor for the
  plans. Restrict who can reach Cerbos, for example with TLS and network policies.
- **Answers.** No token, or a token not issued for this API: `401` with Spring Security's
  challenge. A deny, a report that does not exist, or a PDP failure: `403`.

The query plan is not part of AuthZEN, and authzen-enforcer does not cover it. Another PDP would
need its own way to filter lists, or the Access Evaluations request of spring-boot-mvc.

## Running it

From the repository root:

```bash
spring-boot-cerbos/run.sh         # start Keycloak, Cerbos and the application, and show a few calls
spring-boot-cerbos/run.sh stop    # stop them
```

[`run.sh`](run.sh) starts the Keycloak and the Cerbos of this repository, builds the application,
starts it in the background on port `8083` and calls it as bob:

```text
Calls to the application, http://127.0.0.1:8083, with Cerbos as the PDP:
  200 bob reads the internal Q3 forecast
  403 bob reads carol's confidential notes
  401 a caller without a token reads the Q3 forecast
  bob lists the reports, filtered with a query plan of Cerbos: ["annual-summary","bob-draft","q3-forecast"]
```

They keep running until `run.sh stop`, so that you can make your own calls; the script prints how.
The log of the application is in `app-cerbos.log`. The reports are in an in-memory database, filled
from [`data.sql`](src/main/resources/data.sql) at every start.

The secrets of the realm are in `.env` in the repository root, as for the other Spring examples;
see [spring-boot-mvc](../spring-boot-mvc/README.md#running-it). Keycloak issues the callers'
tokens; Cerbos decides. The users are `alice` (admin), `bob` (editor), `carol` (viewer), `dave`
(hr) and `erin` (no role); see the [main README](../README.md#the-scenario).

| Report | Classification | Owner |
|---|---|---|
| `annual-summary` | public | alice |
| `board-minutes` | confidential | alice |
| `bob-draft` | confidential | bob |
| `carol-notes` | confidential | carol |
| `q3-forecast` | internal | bob |

The policy: viewers and editors read the reports that are not confidential, and their own; editors
update their own; admins read and update every report; hr may list the collection but reads no
report. Editors and admins create reports, which the caller then owns. `PUT /reports/{id}` changes
only the title, never what the policy decides on.

| Setting | |
|---|---|
| `KEYCLOAK_PORT=8180 spring-boot-cerbos/run.sh` | Keycloak on another port than `8080`, for example when it is taken; kept in `.env` |
| `CERBOS_PORT=3692 spring-boot-cerbos/run.sh` | Cerbos on another port than `3592` |
| `DEBUG=1 spring-boot-cerbos/run.sh` | the application with a debugger port on `127.0.0.1:5005`, for your IDE's remote debugging |

### The reports check

`spring-boot-cerbos/run.sh check` runs the application with `--example.check=true`: it calls its
own endpoints as the users of the realm, prints every status and the reports of every list, then
reads every report as every user, and exits with status 1 if anything differs from what is
expected. CI runs it.

```text
A report, decided by Cerbos on its classification and owner
  200 bob, an editor, reads the internal Q3 forecast
  200 bob reads his own confidential draft
  403 bob reads carol's confidential notes
  403 carol, a viewer, reads alice's confidential board minutes
  403 dave (hr) reads the public annual summary
  403 erin, who has no role, reads the public annual summary
  200 alice, an admin, reads carol's confidential notes
  403 alice reads a report that does not exist
  401 an anonymous caller reads the annual summary
  200 bob retitles his own Q3 forecast
  403 bob retitles alice's annual summary
  403 carol, a viewer, retitles her own notes
  200 alice retitles carol's notes

The report collection, filtered with query plans of Cerbos
  403 carol, a viewer, creates a report
  201 bob, an editor, creates a confidential report: report-1
  403 erin, who has no role, lists the reports
  401 an anonymous caller lists the reports
  200 alice, an admin (the plan lets every report through) lists [annual-summary, board-minutes, bob-draft, carol-notes, q3-forecast, report-1]
  200 bob, an editor (a condition: not confidential, or his own) lists [annual-summary, bob-draft, q3-forecast, report-1]
  200 carol, a viewer (a condition: not confidential, or her own) lists [annual-summary, carol-notes, q3-forecast]
  200 dave, hr (the plan lets no report through) lists []

Lists and single reads agree
  alice reads 6 report(s), 6 listed; 0 denied
  bob   reads 4 report(s), 4 listed; 2 denied
  carol reads 3 report(s), 3 listed; 3 denied
  dave  reads 0 report(s), 0 listed; 6 denied

All statuses and lists are as expected.
```

The kind of each plan is in the log at debug level:
`--logging.level.io.github.authzenenforcer.examples.springbootcerbos=DEBUG`.

## Configuration

[`application.yaml`](src/main/resources/application.yaml) has defaults that fit the containers of
this repository. Override them on the command line, such as
`--example.realm-url=http://127.0.0.1:8180/realms/authzen-examples`, or with environment variables,
such as `EXAMPLE_REALM_URL`.

| Setting | Default | |
|---|---|---|
| `example.realm-url` | `http://127.0.0.1:8080/realms/authzen-examples` | The realm that issues the callers' tokens |
| `example.cerbos-url` | `http://127.0.0.1:3592` | Cerbos, for the AuthZEN API (`authzen.pdp.url`) and the query plans |
| `authzen.enforcer.subject.id-claim` | `preferred_username` | The policy compares the owner, a username, with the principal's id |
| `authzen.enforcer.subject.properties` | `cerbos.roles: realm_access.roles` | Cerbos takes the principal's roles from this property |
| `authzen.enforcer.resource.singularize` | `true` | `/reports/{id}` becomes the type `report`, the kind of the policy |
| `server.port` | `8083` | Keycloak uses `8080`, the other Spring examples `8081` and `8082` |
| `example.user-client-id` | `documents-cli` | The client the check gets user tokens from; the password comes from `EXAMPLE_USER_PASSWORD` |

## Not shown

- Pagination: the list returns every report the plan lets through. The plan's condition is a
  `WHERE` clause, so `LIMIT` and `OFFSET`, or a cursor, would follow it.
- Cerbos's Java SDK and its gRPC API: the plans come from its HTTP API with Spring's `RestClient`,
  plain JSON.
- Metrics, health and tracing, which spring-boot-mvc shows.
