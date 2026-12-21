#!/usr/bin/env bash
# Termux: pkg install git gh openjdk-17 && gh auth login
set -euo pipefail
cd "$(dirname "$0")"
REPO=${1:-DocScan}
KEYDIR="$HOME/.docscan-key"
mkdir -p "$KEYDIR"
if [ ! -f "$KEYDIR/release.jks" ]; then
  openssl rand -hex 16 > "$KEYDIR/password"
  keytool -genkeypair -keystore "$KEYDIR/release.jks" -storetype PKCS12 -alias docscan \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=DocScan" \
    -storepass "$(cat "$KEYDIR/password")"
fi
[ -d .git ] || git init -b main
git config user.name >/dev/null || git config user.name "$(gh api user -q .login)"
git config user.email >/dev/null || git config user.email "$(gh api user -q .login)@users.noreply.github.com"
git add .
git commit -m "DocScan" || true
gh repo view "$REPO" >/dev/null 2>&1 || gh repo create "$REPO" --private
URL=$(gh repo view "$REPO" --json url -q .url)
git remote get-url origin >/dev/null 2>&1 || git remote add origin "$URL.git"
base64 "$KEYDIR/release.jks" | tr -d '\n' | gh secret set KEYSTORE_B64 -R "$URL"
gh secret set KEYSTORE_PASSWORD -R "$URL" < <(tr -d '\n' < "$KEYDIR/password")
gh auth setup-git
git push -u origin main
echo "Xem build: $URL/actions"
