// pm2 config for the standalone web music player.
// Secrets are read from web.env at start time, never from this file.

const fs = require('fs');
const path = require('path');

const dir = __dirname;
const java = '/usr/lib/jvm/java-21-openjdk/bin/java';
const env = { PATH: process.env.PATH || '/usr/bin:/bin' };

try {
  for (const line of fs.readFileSync(path.join(dir, 'web.env'), 'utf8').split(/\r?\n/)) {
    const match = line.match(/^\s*([A-Za-z_][A-Za-z_0-9]*)\s*=\s*(.*)$/);
    if (!match) continue;
    env[match[1]] = match[2].trim().replace(/^['"]|['"]$/g, '');
  }
} catch (error) {
  console.error('Could not read web.env - the web player may not work.');
}

module.exports = {
  apps: [
    {
      name: 'music-web',
      cwd: dir,
      script: java,
      args: '-Xmx512m -jar target/music-web.jar',
      interpreter: 'none',
      env,
      out_file: path.join(dir, 'pm2-out.log'),
      error_file: path.join(dir, 'pm2-error.log'),
      merge_logs: true,
      time: true,
      autorestart: true,
      restart_delay: 5000,
      kill_timeout: 10000
    }
  ]
};
