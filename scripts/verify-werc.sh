#!/usr/bin/env bash
# Read-only WeRC connectivity check. Uses WERC_BASE_URL / WERC_ACCOUNT_ID /
# WERC_TOKEN from the environment; never prints the token.
set -euo pipefail
BASE="${WERC_BASE_URL:-http://127.0.0.1:5031}"
: "${WERC_ACCOUNT_ID:?set WERC_ACCOUNT_ID}"
: "${WERC_TOKEN:?set WERC_TOKEN}"
echo "== health =="
curl -fsS "$BASE/health"; echo
echo "== connections =="
curl -fsS -H "Authorization: Bearer $WERC_TOKEN" "$BASE/api/v1/connections?account_id=$WERC_ACCOUNT_ID"; echo
echo "== latest native messages (limit 1, after=-1 = latest page) =="
curl -fsS -H "Authorization: Bearer $WERC_TOKEN" \
  "$BASE/api/v1/messages/native?account_id=$WERC_ACCOUNT_ID&after=-1&limit=1" | head -c 2000; echo
echo "OK: if you saw JSON above, the token and account_id work."
echo "Note: next_cursor in the last response is the current tail position;"
echo "set WERC_INITIAL_POSITION to it if you only want new messages."
