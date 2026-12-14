#!/usr/bin/env bash
set -e
cd "$(dirname "$0")"
source ./pm2-env.sh
"$PM2_BIN" start ecosystem.config.cjs
"$PM2_BIN" save
