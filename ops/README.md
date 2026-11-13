# Server scripts (EC2 host)

The backend deploy workflow copies this folder to `/opt/braify-web-services/ops/`. Nothing in it is applied automatically.

## Host hardening
Preview the changes first:
```bash
sudo bash /opt/braify-web-services/ops/server-setup.sh --check
```
Then apply them:
```bash
sudo bash /opt/braify-web-services/ops/server-setup.sh
```

The script is idempotent:
- It adds a 1 GB swapfile if there's no swap.
- It masks fwupd.
- It reports the JVM flags.
- It installs these nginx files:
  - `nginx/braify-limits.conf` goes to `conf.d/`. It defines the rate-limit zones: 10 requests/min per IP on the sign-in, sign-up, code, password and onboarding endpoints, and 20 requests/s per IP on the rest of the API.
  - `nginx/braify-security.conf` goes to `snippets/` and is included in every `listen 443` server block. It drops scanner paths with 444.
  - `nginx/braify-api-limits.conf` goes to `snippets/` and is included in `location /api/`.
  - `nginx/00-catch-all` goes to `sites-enabled/`. It redirects the bare IP and unknown hosts to https://braify.com. It's skipped if another `default_server` already exists.

nginx files are backed up to `/root/braify-nginx-backup-<timestamp>/`. If `nginx -t` fails, the script restores them.

If braify.com is ever proxied through Cloudflare, copy `nginx/cloudflare-realip.conf` to `/etc/nginx/conf.d/` so the rate limits see real visitor IPs.

## Frontend releases
The frontend deploy uploads each build to `/var/www/braify-web-app-releases/<git-sha>/`. It then atomically switches the symlink `/var/www/braify-web-app` to the new build and keeps the 5 newest releases. On the first deploy, the old plain directory is moved to `pre-symlink-<timestamp>`.

To roll back:
```bash
ls -1t /var/www/braify-web-app-releases/
sudo ln -sfn /var/www/braify-web-app-releases/<older-sha> /var/www/braify-web-app.next && sudo mv -Tf /var/www/braify-web-app.next /var/www/braify-web-app
```
