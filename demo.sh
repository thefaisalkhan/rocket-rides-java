#!/usr/bin/env bash
# Walkthrough for the demo video. Needs the app running with DEBUG_ENDPOINTS=true.
# Usage: DEBUG_ENDPOINTS=true java -jar target/rocket-rides-0.1.0.jar   (then, in another terminal) ./demo.sh
set -u
BASE=${BASE:-http://localhost:8080}
BODY='{"origin":{"lat":19.0760,"lon":72.8777},"target":{"lat":18.5204,"lon":73.8567}}'
OTHER='{"origin":{"lat":19.0760,"lon":72.8777},"target":{"lat":12.9716,"lon":77.5946}}'
say()  { printf '\n\033[1;36m## %s\033[0m\n' "$*"; }
ride() { curl -s -i -X POST "$BASE/rides" -H 'Content-Type: application/json' -H "Idempotency-Key: $1" -d "$2" | grep -E '^HTTP|^Idempotent-Replayed|^\{' ; }
state() { curl -s "$BASE/debug/stripe"; echo; }
KEY=demo-$(date +%s)

say "1. First request: one ride, one charge"
ride "$KEY-a" "$BODY"; state

say "2. Client retries with the SAME key: stored answer replayed, no second charge"
ride "$KEY-a" "$BODY"; state

say "3. Same key, DIFFERENT body: rejected"
ride "$KEY-a" "$OTHER"

say "4. Eight identical requests at the same instant"
for i in 1 2 3 4 5 6 7 8; do ( curl -s -o /dev/null -w '%{http_code} ' -X POST "$BASE/rides" -H 'Content-Type: application/json' -H "Idempotency-Key: $KEY-race" -d "$BODY" ) & done; wait; echo
echo "(201 = the winner, or a replay of the winner's answer; 409 = told to retry. Still exactly one ride.) Retry once:"; ride "$KEY-race" "$BODY"; state

say "5. Server dies right AFTER Stripe took the money, BEFORE we saved it"
curl -s -X POST "$BASE/debug/crash?point=after_stripe_charge"; echo
ride "$KEY-crash" "$BODY"; state
echo "(500: the process 'died'. Money moved, our database does not know.)"
echo "Immediate retry while the dead request still holds its lock:"; ride "$KEY-crash" "$BODY"
echo "(409 until the lock times out. Simulating the timeout:)"
psql -h localhost -U rides rides -qc "UPDATE idempotency_keys SET locked_at = now() - interval '10 minutes' WHERE idempotency_key = '$KEY-crash'" 2>/dev/null
ride "$KEY-crash" "$BODY"; state
echo "(Stripe was called again, but returned the SAME charge: no double charge.)"

say "6. Card declined: final answer, replayed without calling Stripe again"
curl -s -X POST "$BASE/debug/stripe?mode=decline"; echo
ride "$KEY-decl" "$BODY"; ride "$KEY-decl" "$BODY"

say "7. Stripe outage: 503, retry with the same key succeeds"
curl -s -X POST "$BASE/debug/stripe?mode=down"; echo
ride "$KEY-down" "$BODY"; ride "$KEY-down" "$BODY"
echo; echo "Rides in the database:"; psql -h localhost -U rides rides -c "SELECT id, stripe_charge_id IS NOT NULL AS charged FROM rides ORDER BY id" 2>/dev/null
