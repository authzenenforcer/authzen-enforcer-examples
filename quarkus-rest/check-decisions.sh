#!/bin/sh
# Calls the running application as the users of the realm, prints every status, and exits with 1 if a
# status, a list or a meter differs from the expected one. run.sh check starts a fresh application and
# sets the environment: the calls change documents, and the meters are counted from the start.
#
# The users sign in with the password grant of the public client documents-cli, which the realm has for
# such checks only. A real client would use the authorization code flow.
set -eu

: "${PDP:?}" "${REALM:?}" "${APP_URL:?}" "${MANAGEMENT_URL:?}"
: "${EXAMPLE_USER_PASSWORD:?}" "${DOCUMENT_PORTAL_CLIENT_SECRET:?}"

differ=0

# Secrets and tokens reach curl on its standard input, not on the command line that ps shows
# token_request <name of the secret parameter> <secret> <other parameters>
token_request() {
    printf '%s' "$2" | curl -fsS "$REALM/protocol/openid-connect/token" --data-urlencode "$1@-" -d "$3" \
        | jq -er .access_token
}

user_token() {
    token_request password "$EXAMPLE_USER_PASSWORD" "grant_type=password&client_id=documents-cli&username=$1"
}

alice=$(user_token alice)
bob=$(user_token bob)
carol=$(user_token carol)
dave=$(user_token dave)
erin=$(user_token erin)
pep=$(token_request client_secret "$DOCUMENT_PORTAL_CLIENT_SECRET" "grant_type=client_credentials&client_id=document-portal")

# request <token> <method> <path>: the body of the response and, on a last line, its status
request() {
    token=$1
    method=$2
    set -- -s -w '\n%{http_code}' -X "$method" "$APP_URL$3"
    if [ "$method" = POST ] || [ "$method" = PUT ]; then
        set -- "$@" -H 'Content-Type: text/plain' -d 'Written by the check'
    fi
    if [ -n "$token" ]; then
        printf 'header = "Authorization: Bearer %s"\n' "$token" | curl -K - "$@"
    else
        curl "$@"
    fi
}

report() {
    if [ "$2" = "$3" ]; then
        printf '  %s %s\n' "$2" "$1"
    else
        printf '  %s %s   <-- expected %s\n' "$2" "$1" "$3"
        differ=$((differ + 1))
    fi
}

# expect <status> <description> <token> <method> <path>
expect() {
    report "$2" "$(request "$3" "$4" "$5" | tail -n 1)" "$1"
}

# expect_list <ids> <description> <token>
expect_list() {
    answer=$(request "$3" GET /documents)
    report "$2" "$(echo "$answer" | tail -n 1) $(echo "$answer" | sed '$d')" "200 $1"
}

# meter <name> <label>: the sum of the samples that have the label
meter() {
    curl -fsS "$MANAGEMENT_URL/q/metrics" \
        | awk -v name="$1{" -v label="$2" 'index($0, name) == 1 && index($0, label) { sum += $NF } END { print sum + 0 }'
}

# expect_meter <value> <name> <label>; the events reach the meters shortly after the calls
expect_meter() {
    for _ in $(seq 1 20); do
        value=$(meter "$2" "$3")
        [ "$value" != "$1" ] || break
        sleep 0.5
    done
    report "$2 $3" "$value" "$1"
}

echo
echo "A document, with the policy authzen"
expect 200 "bob reads the handbook" "$bob" GET /documents/handbook
expect 403 "erin, who has no role, reads the handbook" "$erin" GET /documents/handbook
expect 401 "a caller without a token reads the handbook" "" GET /documents/handbook
expect 401 "the PEP's own token, not issued for this API, reads the handbook" "$pep" GET /documents/handbook
expect 204 "bob updates the handbook" "$bob" PUT /documents/handbook
expect 403 "bob deletes the handbook" "$bob" DELETE /documents/handbook
expect 403 "dave (hr) reads the salary report without a second factor" "$dave" GET /documents/salary-report
expect 403 "alice deletes a document that does not exist" "$alice" DELETE /documents/document-99

echo
echo "The release notes: the status from the library, and the policy authzen:publish"
expect 204 "bob updates the release notes, a draft" "$bob" PUT /documents/release-notes
expect 403 "carol publishes the release notes" "$carol" POST /documents/release-notes/publish
expect 204 "bob publishes the release notes" "$bob" POST /documents/release-notes/publish
expect 403 "bob updates the release notes, now published" "$bob" PUT /documents/release-notes

echo
echo "The document collection, filtered with permission checks"
expect_list '["handbook","release-notes"]' "carol lists the documents" "$carol"
expect 403 "erin lists the documents" "$erin" GET /documents
expect 403 "carol creates a document" "$carol" POST /documents
expect 201 "bob creates a document" "$bob" POST /documents
if [ "$PDP" = cerbos ]; then
    # Cerbos decides about bob's new document by its kind; the realm does not know it
    expect_list '["document-4","handbook","release-notes"]' "bob lists the documents" "$bob"
else
    expect_list '["handbook","release-notes"]' "bob lists the documents" "$bob"
fi

echo
echo "The handbook, with @PermissionsAllowed"
expect 200 "carol reads it" "$carol" GET /handbook
expect 403 "erin reads it" "$erin" GET /handbook
expect 401 "a caller without a token reads it" "" GET /handbook
report "bob adds a paragraph (read and update) and gets the whole text" \
    "$(request "$bob" POST /handbook/paragraphs | tr '\n' '|')" "Written by the check|Written by the check|200"
expect 403 "carol adds a paragraph (read, but not update)" "$carol" POST /handbook/paragraphs
expect 204 "alice deletes the handbook" "$alice" DELETE /documents/handbook

echo
echo "Metrics and health, on 127.0.0.1 only"
report "the readiness check authzen" \
    "$(curl -s "$MANAGEMENT_URL/q/health/ready" | jq -r '.checks[] | select(.name == "authzen") | .status')" UP
expect 404 "the metrics on the port of the API" "" GET /q/metrics
# The calls above and the permission checks of the two lists. Each asks the PDP once, except the
# caller without a token and the document that does not exist (refused)
if [ "$PDP" = cerbos ]; then
    permitted=15 denied=11
else
    permitted=14 denied=12
fi
expect_meter "$permitted" authzen_enforcements_seconds_count 'outcome="permitted"'
expect_meter "$denied" authzen_enforcements_seconds_count 'outcome="denied"'
expect_meter 1 authzen_enforcements_seconds_count 'outcome="refused"'
expect_meter 1 authzen_enforcements_seconds_count 'outcome="unauthenticated"'
# The permission with two actions is one Access Evaluations request, for bob and for carol
expect_meter 2 authzen_client_calls_seconds_count 'operation="evaluations"'

echo
if [ "$differ" -gt 0 ]; then
    echo "$differ result(s) differ from the expected ones."
    exit 1
fi
echo "All results are as expected."
