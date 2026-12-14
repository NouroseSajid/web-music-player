#!/usr/bin/env bash
# Creates an isolated Cloudflare Tunnel for music-web so repo.nourose.com/ws
# keeps using port 8080. Safe to re-run.
set -euo pipefail

cd "$(dirname "$0")"

TUNNEL_NAME="music-web"
HOSTNAME="music.nourose.com"

if ! cloudflared tunnel list | awk '{print $2}' | grep -qx "$TUNNEL_NAME"; then
  cloudflared tunnel create "$TUNNEL_NAME"
fi

ID="$(cloudflared tunnel list | awk -v n="$TUNNEL_NAME" '$2 == n {print $1; exit}')"
if [ -z "$ID" ]; then
  echo "Could not find tunnel $TUNNEL_NAME" >&2
  exit 1
fi

if ! cloudflared tunnel route dns --overwrite-dns "$ID" "$HOSTNAME"; then
  echo "DNS route was not created." >&2
fi

cat > cloudflared.yml <<EOF
tunnel: $ID
credentials-file: /home/nourose/.cloudflared/$ID.json
ingress:
  - hostname: $HOSTNAME
    service: http://127.0.0.1:8081
  - service: http_status:404
EOF
chmod 600 cloudflared.yml

echo "TUNNEL_READY $HOSTNAME"
