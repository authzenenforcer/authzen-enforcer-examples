#!/bin/sh
# Runs the quarkus-rest example with the Keycloak of this repository, which issues the callers' tokens
# and decides, or with Cerbos as the PDP.
#
#   quarkus-rest/run.sh          start Keycloak and the application, and show a few calls; both keep
#                                running
#   quarkus-rest/run.sh dev      start Keycloak and the application in Quarkus dev mode, with the Dev UI
#   quarkus-rest/run.sh check    start the application, run check-decisions.sh against it and stop it;
#                                exits with 1 if a decision or a meter differs from the expected one
#   quarkus-rest/run.sh stop     stop the application, Keycloak, Cerbos and Jaeger
#
# The secrets of the realm are kept in .env in the repository root, which Git ignores, as for the other
# examples: the first run creates it, from DOCUMENT_PORTAL_CLIENT_SECRET and EXAMPLE_USER_PASSWORD if
# they are set, otherwise with new random values.
#
# Settings, all optional:
#   KEYCLOAK_PORT  the port of Keycloak, default 8080; kept in .env once given
#   PDP=cerbos     Cerbos as the PDP instead of Keycloak, with the policies in cerbos/
#   CERBOS_PORT    the port of Cerbos, default 3592
#   JAEGER=1       send the spans of the application and of Keycloak to Jaeger, which starts with them;
#                  Keycloak as the PDP only. The check then also checks the traces in Jaeger
#   JAEGER_UI_PORT, JAEGER_OTLP_PORT
#                  the ports of Jaeger's UI, default 16686, and of its OTLP/HTTP receiver, default 4318
#
# Requires Docker with Docker Compose, Java 21 or later, Maven, curl and jq.
set -eu

cd "$(dirname "$0")/.."

MODULE=quarkus-rest
PID_FILE=$MODULE/target/app.pid
LOG_FILE=app-quarkus.log
APP_URL=http://127.0.0.1:8084
MANAGEMENT_URL=http://127.0.0.1:9084

fail() {
    echo "$1" >&2
    exit 2
}

require_port() {
    case "$2" in
        '' | *[!0-9]*) fail "$1 must be a port number" ;;
    esac
}

load_env() {
    requested_port=${KEYCLOAK_PORT:-}
    if [ ! -f .env ]; then
        (
            # Readable by its owner only
            umask 077
            cat > .env <<EOF
DOCUMENT_PORTAL_CLIENT_SECRET=${DOCUMENT_PORTAL_CLIENT_SECRET:-$(openssl rand -hex 24)}
EXAMPLE_USER_PASSWORD=${EXAMPLE_USER_PASSWORD:-$(openssl rand -hex 24)}
KEYCLOAK_PORT=${requested_port:-8080}
EOF
        )
        echo "Created .env with the secrets of the realm"
    fi
    # The file wins over the shell, so that Keycloak, the application and your calls agree
    set -a
    . ./.env
    set +a
    if [ -n "$requested_port" ] && [ "$requested_port" != "$KEYCLOAK_PORT" ]; then
        require_port KEYCLOAK_PORT "$requested_port"
        sed -i.bak "s/^KEYCLOAK_PORT=.*/KEYCLOAK_PORT=$requested_port/" .env && rm -f .env.bak
        KEYCLOAK_PORT=$requested_port
    fi
}

# Sets APP_ARGS, the system properties of the application, and PROFILES, those of Docker Compose
read_settings() {
    REALM=http://127.0.0.1:$KEYCLOAK_PORT/realms/authzen-examples
    APP_ARGS="-Dexample.realm-url=$REALM"
    PROFILES=""
    PDP=${PDP:-keycloak}
    # Set in either case, so that a value in the shell cannot point Keycloak at a missing Jaeger
    export KEYCLOAK_TRACING=false
    case "$PDP" in
        keycloak) ;;
        cerbos)
            require_port CERBOS_PORT "${CERBOS_PORT:-3592}"
            APP_ARGS="$APP_ARGS -Dquarkus.profile=cerbos"
            APP_ARGS="$APP_ARGS -Dquarkus.authzen-enforcer.pdp.url=http://127.0.0.1:${CERBOS_PORT:-3592}"
            PROFILES="--profile cerbos"
            ;;
        *) fail "PDP must be keycloak or cerbos" ;;
    esac
    case "${JAEGER:-0}" in
        0) ;;
        1)
            [ "$PDP" = keycloak ] || fail "JAEGER=1 needs Keycloak as the PDP, whose spans it shows"
            require_port JAEGER_UI_PORT "${JAEGER_UI_PORT:-16686}"
            require_port JAEGER_OTLP_PORT "${JAEGER_OTLP_PORT:-4318}"
            APP_ARGS="$APP_ARGS -Dquarkus.otel.sdk.disabled=false"
            APP_ARGS="$APP_ARGS -Dquarkus.otel.exporter.otlp.protocol=http/protobuf"
            APP_ARGS="$APP_ARGS -Dquarkus.otel.exporter.otlp.endpoint=http://127.0.0.1:${JAEGER_OTLP_PORT:-4318}"
            PROFILES="--profile jaeger"
            KEYCLOAK_TRACING=true
            ;;
        *) fail "JAEGER must be 1 or unset" ;;
    esac
}

start_containers() {
    # A Keycloak started with other secrets imported the realm with them: start a fresh one
    running=$(docker compose exec -T keycloak printenv DOCUMENT_PORTAL_CLIENT_SECRET 2>/dev/null || true)
    if [ -n "$running" ] && [ "$running" != "$DOCUMENT_PORTAL_CLIENT_SECRET" ]; then
        echo "Keycloak runs with other secrets than .env; starting a fresh one"
        stop_containers
    fi
    # shellcheck disable=SC2086
    docker compose $PROFILES up --wait
}

stop_containers() {
    docker compose --profile cerbos --profile jaeger down
}

start_app() {
    stop_app
    mvn -q -f $MODULE package
    # shellcheck disable=SC2086
    java $APP_ARGS -jar $MODULE/target/quarkus-app/quarkus-run.jar > "$LOG_FILE" 2>&1 &
    echo $! > "$PID_FILE"
    for _ in $(seq 1 60); do
        if curl -fs -o /dev/null "$MANAGEMENT_URL/q/health/live"; then
            return 0
        fi
        kill -0 "$(cat "$PID_FILE")" 2>/dev/null || break
        sleep 1
    done
    echo "The application did not start; the end of $LOG_FILE:" >&2
    tail -20 "$LOG_FILE" >&2
    stop_app
    exit 1
}

stop_app() {
    [ -f "$PID_FILE" ] || return 0
    pid=$(cat "$PID_FILE")
    if kill "$pid" 2>/dev/null; then
        while kill -0 "$pid" 2>/dev/null; do sleep 1; done
    fi
    rm -f "$PID_FILE"
}

token_command() {
    echo "  set -a; . ./.env; set +a"
    echo "  TOKEN=\$(curl -s $REALM/protocol/openid-connect/token -d grant_type=password \\"
    echo "    -d client_id=documents-cli -d username=alice --data-urlencode \"password=\$EXAMPLE_USER_PASSWORD\" \\"
    echo "    | jq -r .access_token)"
    echo "  curl -i -H \"Authorization: Bearer \$TOKEN\" $APP_URL/documents"
}

show_calls() {
    # The password reaches curl on its standard input, not on the command line that ps shows
    token=$(printf '%s' "$EXAMPLE_USER_PASSWORD" | curl -fsS "$REALM/protocol/openid-connect/token" \
        -d grant_type=password -d client_id=documents-cli -d username=bob --data-urlencode password@- \
        | jq -r .access_token)
    status() {
        curl -s -o /dev/null -w '%{http_code}' "$@"
    }
    echo
    echo "Calls to the application, $APP_URL, with $PDP as the PDP:"
    echo "  $(status -H "Authorization: Bearer $token" "$APP_URL/documents/handbook") bob reads the handbook"
    echo "  $(status -X DELETE -H "Authorization: Bearer $token" "$APP_URL/documents/handbook") bob deletes the handbook (only admins may)"
    echo "  $(status "$APP_URL/documents/handbook") a caller without a token reads the handbook"
    echo
    echo "The application and the containers keep running; the log of the application is in $LOG_FILE."
    echo "For your own calls, load the secrets and get a token, for example for alice:"
    echo
    token_command
    echo
    echo "Metrics and health answer on 127.0.0.1 only, on a port of their own:"
    echo
    echo "  curl -s $MANAGEMENT_URL/q/metrics | grep authzen_enforcements"
    echo "  curl -s $MANAGEMENT_URL/q/health/ready | jq"
    echo
    if [ "${JAEGER:-0}" = 1 ]; then
        echo "The traces are in Jaeger: open http://127.0.0.1:${JAEGER_UI_PORT:-16686} and choose the service $MODULE."
        echo
    fi
    echo "Stop them with: $MODULE/run.sh stop"
}

command=${1:-start}
case "$command" in
    start | dev | check | stop) ;;
    *) fail "Usage: $0 [start|dev|check|stop]" ;;
esac
load_env
case "$command" in
    start)
        read_settings
        start_containers
        start_app
        show_calls
        ;;
    dev)
        read_settings
        start_containers
        stop_app
        echo "The Dev UI will be at $APP_URL/q/dev-ui. For your own calls, in another shell:"
        echo
        token_command
        echo
        # shellcheck disable=SC2086
        exec mvn -f $MODULE quarkus:dev $APP_ARGS
        ;;
    check)
        read_settings
        start_containers
        since=$(date -u +%Y-%m-%dT%H:%M:%SZ)
        start_app
        trap stop_app EXIT
        PDP=$PDP REALM=$REALM APP_URL=$APP_URL MANAGEMENT_URL=$MANAGEMENT_URL $MODULE/check-decisions.sh
        if [ "${JAEGER:-0}" = 1 ]; then
            echo
            jaeger/check-traces.sh $MODULE "$since"
        fi
        ;;
    stop)
        stop_app
        stop_containers
        ;;
esac
