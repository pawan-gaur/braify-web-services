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

## One-time AWS setting: require IMDSv2
This protects the EC2 instance credentials even if a server-side request forgery ever gets through. The old metadata API (IMDSv1) answers plain GET requests, so an attacker who tricks the server into fetching a URL could read credentials from it. IMDSv2 requires a token obtained by a PUT request first.

In the console, go to **EC2 → Instances → (instance) → Actions → Instance settings → Modify instance metadata options**. Set **IMDSv2 = Required**, set the hop limit to **1**, and save. The app does not use the metadata service, so this changes nothing for Braify.

## nginx must forward the client IP
The backend reads the visitor's IP from `X-Real-IP`, or else from the last `X-Forwarded-For` hop. It uses that IP for audit logs, signing evidence and per-IP sign-in code limits. Check that every `location` that proxies to `:8080` has:
```nginx
proxy_set_header X-Real-IP       $remote_addr;
proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
```
Run `server-setup.sh --check` to report whether they're present.

## GeoIP database (traffic & locations report)
The backend looks up visitor locations in a local DB-IP Lite database. It downloads it itself (outbound HTTPS to `download.db-ip.com`) on first start and every month, into `geoip/dbip-city-lite.mmdb` under its working directory (~130 MB). To keep it elsewhere set `GEOIP_DB_PATH`; to manage the file yourself set `GEOIP_AUTO_DOWNLOAD=false` and place the unzipped `.mmdb` there. Without the file, events are still recorded, only without a location.
