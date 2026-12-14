#!/usr/bin/env bash
cd "$(dirname "$0")"
source ./pm2-env.sh
"$PM2_BIN" status | grep -E 'music-web|name|─|┌|├|└' || true
echo ""
echo "=== Recent web log ==="
tail -8 pm2-error.log 2>/dev/null || echo "No log yet."
