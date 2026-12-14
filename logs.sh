#!/usr/bin/env bash
cd "$(dirname "$0")"
echo "=== Web app stdout ==="
tail -40 pm2-out.log 2>/dev/null || echo "No stdout log yet."
echo ""
echo "=== Web app errors ==="
tail -40 pm2-error.log 2>/dev/null || echo "No error log yet."
