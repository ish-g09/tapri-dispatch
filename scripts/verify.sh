#!/usr/bin/env bash
set -euo pipefail

BASE_URL="${1:-http://localhost:3000}"
MODE="${2:---fast}"

echo "==> Checking /health on $BASE_URL"
curl -sf "$BASE_URL/health" | grep -q '"ok":true' && echo "    /health OK"

echo "==> Checking /docs and /v3/api-docs"
curl -sfL -o /dev/null "$BASE_URL/docs" && echo "    /docs OK"
curl -sf -o /dev/null "$BASE_URL/v3/api-docs" && echo "    /v3/api-docs OK"

echo "==> Running simulator ($MODE)"
python3 "$(dirname "$0")/simulate.py" --url "$BASE_URL" $MODE
