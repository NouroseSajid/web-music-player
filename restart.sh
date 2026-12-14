#!/usr/bin/env bash
set -e
cd "$(dirname "$0")"
source ./pm2-env.sh
# Re-evaluate ecosystem.config.cjs so web.env is re-read, then reload music-web.
"$PM2_BIN" startOrReload ecosystem.config.cjs --update-env
