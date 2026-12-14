# Keep the web player in the same dedicated pm2 instance as the music bot.
export PM2_HOME="$HOME/.pm2-musicbot"
export PM2_BIN="$(command -v pm2)"
