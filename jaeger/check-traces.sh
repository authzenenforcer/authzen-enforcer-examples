#!/bin/sh
# Checks in Jaeger that the calls an example made to Keycloak as the PDP joined the traces of the
# example: every exchange with the PDP that got an answer must have Keycloak's span for that
# request under it, in the same trace. Keycloak joins a trace through the traceparent header the
# PEP sends with each exchange.
#
#   jaeger/check-traces.sh <service> <since>
#
# <service> is the service name the example reports, such as spring-boot-mvc; <since> is the time
# the example started, in UTC as 2026-12-03T12:00:00Z, so that the traces of earlier runs do not
# count. Prints one of the traces, and exits with 1 if an exchange has no span of Keycloak under it.
#
# Settings, all optional:
#   JAEGER_UI_PORT  the port of Jaeger's UI and query API on 127.0.0.1, default 16686
#
# Requires curl and jq; Jaeger and Keycloak run with: KEYCLOAK_TRACING=true docker compose --profile jaeger up --wait
set -eu

if [ $# -ne 2 ]; then
    echo "Usage: $0 <service> <since>" >&2
    exit 2
fi
service=$1
since=$2
case "${JAEGER_UI_PORT:-16686}" in
    '' | *[!0-9]*)
        echo "JAEGER_UI_PORT must be a port number" >&2
        exit 2
        ;;
esac
jaeger=http://127.0.0.1:${JAEGER_UI_PORT:-16686}
traces=$(mktemp)
trap 'rm -f "$traces"' EXIT

# The spans of all traces that the example has a span in. The API answers with one JSON object per
# chunk, which -s collects; without a matching trace it answers with an error object
read_traces() {
    curl -fsS --connect-timeout 5 --max-time 10 -G "$jaeger/api/v3/traces" \
        --data-urlencode "query.service_name=$service" \
        --data-urlencode "query.start_time_min=$since" \
        --data-urlencode "query.start_time_max=$(date -u -d '+1 minute' +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || date -u -v+1M +%Y-%m-%dT%H:%M:%SZ)" \
        --data-urlencode "query.search_depth=1000" 2>/dev/null \
        | jq -s '[.[] | .result.resourceSpans[]? | (.resource.attributes[] | select(.key == "service.name") | .value.stringValue) as $service
                 | .scopeSpans[] | .scope.name as $scope | .spans[]
                 | {service: $service, scope: $scope, name, kind, traceId, spanId, parentSpanId: (.parentSpanId // ""),
                    status: ([.attributes[]? | select(.key == "http.response.status_code") | .value.intValue][0])}]' \
        > "$traces" || echo '[]' > "$traces"
}

# The exchanges of the PEP with the PDP that got an answer, and how many of them have a span of
# Keycloak under them
count() {
    jq -r --arg service "$service" '
        . as $all
        | [.[] | select(.service == $service and .scope == "io.github.authzenenforcer" and .kind == 3 and .status != null)] as $exchanges
        | [$exchanges[] | . as $e | select(any($all[]; .service == "keycloak" and .traceId == $e.traceId and .parentSpanId == $e.spanId))] as $joined
        | "\($exchanges | length) \($joined | length)"' "$traces"
}

# Keycloak and the example export their spans in batches: wait for them, at most 15 attempts 2 seconds
# apart; each read of Jaeger is limited to 10 seconds, so that a Jaeger that does not answer ends it too
exchanges=0
joined=0
for _ in $(seq 1 15); do
    read_traces
    set -- $(count)
    exchanges=$1
    joined=$2
    if [ "$exchanges" -gt 0 ] && [ "$joined" -eq "$exchanges" ]; then
        break
    fi
    sleep 2
done

echo "Traces in Jaeger ($jaeger)"
# One trace from the first span of the example down to Keycloak's span, the spans of Keycloak
# below that one left out
jq -r --arg service "$service" '
    . as $all
    | [.[] | select(.service == $service and .scope == "io.github.authzenenforcer" and .kind == 3 and .status != null)
           | . as $e | select(any($all[]; .service == "keycloak" and .traceId == $e.traceId and .parentSpanId == $e.spanId))][0] as $exchange
    | if $exchange == null then empty else
        def kind: {"1": "INTERNAL", "2": "SERVER", "3": "CLIENT"}[tostring] // tostring;
        def span($id): first($all[] | select(.traceId == $exchange.traceId and .spanId == $id));
        def ancestors($s): if $s.parentSpanId == "" or (span($s.parentSpanId) == null) then [$s] else ancestors(span($s.parentSpanId)) + [$s] end;
        (ancestors($exchange) + [first($all[] | select(.service == "keycloak" and .traceId == $exchange.traceId and .parentSpanId == $exchange.spanId))]) as $chain
        | "  trace \($exchange.traceId)",
          ($chain | to_entries[] | "  \("   " * .key)\(if .key > 0 then "└─ " else "" end)\(.value.service): \(.value.name) (\(.value.kind | kind))")
      end' "$traces"
printf '  %d of %d exchanges with the PDP have the span of Keycloak under them\n' "$joined" "$exchanges"
if [ "$exchanges" -eq 0 ] || [ "$joined" -ne "$exchanges" ]; then
    echo "  <-- expected every exchange of $service with an answer to have it"
    exit 1
fi
