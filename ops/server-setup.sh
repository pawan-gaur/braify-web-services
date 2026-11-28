#!/usr/bin/env bash
# Braify EC2 host hardening — idempotent, safe to re-run.
#   sudo bash /opt/braify-web-services/ops/server-setup.sh          # apply
#   sudo bash /opt/braify-web-services/ops/server-setup.sh --check  # report only, change nothing
#
# What it does (each step skips itself when already done):
#   1. 1 GB swapfile (safety net against the kernel OOM killer)
#   2. mask fwupd (firmware updater; triggered OOM kills on the small box, useless on EC2)
#   3. report the backend JVM flags (does NOT change them)
#   4. nginx: rate-limit zones, scanner blocking, /api rate limits, catch-all redirect
#      of the bare IP / unknown hosts to https://braify.com
# nginx changes are backed up first, validated with `nginx -t`, and rolled back if the test fails.
set -uo pipefail

CHECK=0; [ "${1:-}" = "--check" ] && CHECK=1
HERE="$(cd "$(dirname "$0")" && pwd)"
SITE="${BRAIFY_NGINX_SITE:-/etc/nginx/sites-enabled/braify}"
UNIT=/etc/systemd/system/braify-web-services.service
STAMP=$(date +%Y%m%d%H%M%S)
BACKUP=/root/braify-nginx-backup-$STAMP

[ "$(id -u)" = 0 ] || { echo "Run with sudo."; exit 1; }
say()  { printf '\n== %s\n' "$1"; }
do_()  { if [ $CHECK = 1 ]; then echo "   would run: $*"; else eval "$@"; fi; }

# ── 1. swap ─────────────────────────────────────────────────────────────────
say "Swap"
if swapon --show | grep -q .; then swapon --show
else
  echo "   no swap — creating 1 GB /swapfile"
  do_ "fallocate -l 1G /swapfile && chmod 600 /swapfile && mkswap /swapfile >/dev/null && swapon /swapfile"
  grep -q '^/swapfile ' /etc/fstab || do_ "echo '/swapfile none swap sw 0 0' >> /etc/fstab"
fi

# ── 2. fwupd ────────────────────────────────────────────────────────────────
say "fwupd"
if systemctl list-unit-files fwupd.service >/dev/null 2>&1 && [ "$(systemctl is-enabled fwupd.service 2>/dev/null)" != masked ]; then
  do_ "systemctl mask --now fwupd.service fwupd-refresh.timer >/dev/null 2>&1"; echo "   masked"
else echo "   already masked / not installed"; fi

# ── 3. JVM flags (report only) ──────────────────────────────────────────────
say "Backend JVM flags"
systemctl show braify-web-services -p ExecStart --no-pager 2>/dev/null | grep -oE 'argv\[\]=[^;]*' || echo "   service not found"
TOTAL_MB=$(awk '/MemTotal/ {print int($2/1024)}' /proc/meminfo)
echo "   RAM: ${TOTAL_MB} MB  (recommended -Xmx: about half of RAM; t3.medium -> -Xmx2048m)"

# ── 4. nginx ────────────────────────────────────────────────────────────────
say "nginx"
command -v nginx >/dev/null || { echo "   nginx not installed — skipping"; exit 0; }
SITE_REAL=$(readlink -f "$SITE" 2>/dev/null || true)
[ -f "$SITE_REAL" ] || { echo "   site file $SITE not found (set BRAIFY_NGINX_SITE=...) — skipping nginx"; exit 0; }

grep -q 'X-Real-IP' "$SITE_REAL" && echo "   X-Real-IP header: forwarded" \
  || echo "   WARNING: no 'proxy_set_header X-Real-IP \$remote_addr;' in $SITE_REAL — add it to the /api proxy locations (see README)"

if [ $CHECK = 1 ]; then
  echo "   would install: conf.d/braify-limits.conf, snippets/braify-security.conf, snippets/braify-api-limits.conf"
  grep -q 'braify-security.conf'   "$SITE_REAL" && echo "   scanner block: already included"   || echo "   scanner block: would be included in the 443 server blocks"
  grep -q 'braify-api-limits.conf' "$SITE_REAL" && echo "   /api limits: already included"     || echo "   /api limits: would be included in location /api/ blocks"
  [ -f /etc/nginx/sites-enabled/00-catch-all ] && echo "   catch-all: present" || echo "   catch-all: would be created"
  exit 0
fi

mkdir -p "$BACKUP"
cp -a /etc/nginx/conf.d /etc/nginx/snippets "$BACKUP/" 2>/dev/null
cp -a "$SITE_REAL" "$BACKUP/site.conf"
[ -f /etc/nginx/sites-enabled/00-catch-all ] && cp -a /etc/nginx/sites-enabled/00-catch-all "$BACKUP/"
echo "   backup: $BACKUP"

rollback() {
  echo "   nginx -t FAILED — restoring the backup"
  cp -a "$BACKUP/site.conf" "$SITE_REAL"
  rm -f /etc/nginx/conf.d/braify-limits.conf /etc/nginx/snippets/braify-security.conf /etc/nginx/snippets/braify-api-limits.conf
  [ -f "$BACKUP/conf.d/braify-limits.conf" ]      && cp -a "$BACKUP/conf.d/braify-limits.conf" /etc/nginx/conf.d/
  [ -f "$BACKUP/snippets/braify-security.conf" ]  && cp -a "$BACKUP/snippets/braify-security.conf" /etc/nginx/snippets/
  [ -f "$BACKUP/snippets/braify-api-limits.conf" ] && cp -a "$BACKUP/snippets/braify-api-limits.conf" /etc/nginx/snippets/
  if [ -f "$BACKUP/00-catch-all" ]; then cp -a "$BACKUP/00-catch-all" /etc/nginx/sites-enabled/; else rm -f /etc/nginx/sites-enabled/00-catch-all; fi
  nginx -t && echo "   restored; nothing changed" ; exit 1
}

mkdir -p /etc/nginx/snippets
install -m 644 "$HERE/nginx/braify-limits.conf"     /etc/nginx/conf.d/braify-limits.conf
install -m 644 "$HERE/nginx/braify-security.conf"   /etc/nginx/snippets/braify-security.conf
install -m 644 "$HERE/nginx/braify-api-limits.conf" /etc/nginx/snippets/braify-api-limits.conf
grep -qE 'include\s+/etc/nginx/conf\.d/\*\.conf' /etc/nginx/nginx.conf || echo "   WARNING: nginx.conf doesn't include conf.d/*.conf — rate-limit zones won't load"

# Add the include lines to the site file (only where missing).
python3 - "$SITE_REAL" <<'PY'
import re, sys
path = sys.argv[1]
lines = open(path).read().split('\n')
out, block, added_sec, added_api = [], [], 0, 0
in_server, depth, server_is_443 = False, 0, False
for i, line in enumerate(lines):
    s = line.strip()
    if re.match(r'^server\s*\{', s) and depth == 0:
        in_server, server_is_443 = True, False
        # look ahead to the closing brace of this server block for "listen 443"
        d = 0
        for l2 in lines[i:]:
            d += l2.count('{') - l2.count('}')
            if re.search(r'^\s*listen\s+(\[::\]:)?443', l2): server_is_443 = True
            if d == 0: break
    out.append(line)
    if in_server and server_is_443 and re.match(r'^server_name\s', s):
        # skip if this block already includes it
        if not any('braify-security.conf' in l for l in lines[i:i+15]):
            indent = re.match(r'^(\s*)', line).group(1)
            out.append(f'{indent}include snippets/braify-security.conf;')
            added_sec += 1
    if re.match(r'^location\s+(\^~\s+)?/api/?\s*\{', s):
        if not any('braify-api-limits.conf' in l for l in lines[i+1:i+4]):
            indent = re.match(r'^(\s*)', line).group(1)
            out.append(f'{indent}    include snippets/braify-api-limits.conf;')
            added_api += 1
    depth += line.count('{') - line.count('}')
    if depth == 0: in_server = False
open(path, 'w').write('\n'.join(out))
print(f"   site file: +{added_sec} scanner include(s), +{added_api} /api limit include(s)")
if added_api == 0 and not any('braify-api-limits.conf' in l for l in lines):
    print("   NOTE: no 'location /api/' block found — /api rate limits not applied")
PY

# Catch-all default server (bare IP / unknown Host -> https://braify.com).
OTHER_DEFAULT=$(grep -rlE 'default_server' /etc/nginx/sites-enabled/ /etc/nginx/conf.d/ 2>/dev/null | grep -v '00-catch-all' || true)
if [ -n "$OTHER_DEFAULT" ]; then
  echo "   catch-all: skipped — another default_server exists in: $OTHER_DEFAULT"
else
  CERT=$(grep -m1 -oP 'ssl_certificate\s+\K[^;]+' "$SITE_REAL")
  KEY=$(grep -m1 -oP 'ssl_certificate_key\s+\K[^;]+' "$SITE_REAL")
  if [ -n "$CERT" ] && [ -n "$KEY" ]; then
    sed -e "s#__CERT__#$CERT#" -e "s#__KEY__#$KEY#" "$HERE/nginx/00-catch-all" > /etc/nginx/sites-enabled/00-catch-all
    echo "   catch-all: installed (cert $CERT)"
  else
    echo "   catch-all: skipped — no ssl_certificate found in $SITE_REAL"
  fi
fi

nginx -t 2>&1 | sed 's/^/   /'
nginx -t >/dev/null 2>&1 || rollback
systemctl reload nginx && echo "   nginx reloaded"

say "Done"
echo "Verify from your machine:"
echo "  curl -sk -o /dev/null -w '%{http_code} %{redirect_url}\\n' https://<server-ip>/     # 301 https://braify.com/"
echo "  curl -s -o /dev/null -w '%{http_code}\\n' https://braify.com/wp-login.php          # 000 (dropped)"
echo "Undo nginx: copy files back from $BACKUP and run: sudo nginx -t && sudo systemctl reload nginx"
