#!/usr/bin/env bash
# Termux: pkg install git gh openjdk-17 openssl-tool && gh auth login && gh auth refresh -s workflow
set -euo pipefail
cd "$(dirname "$0")"
REPO=${1:-Docscan}
KEYDIR="$HOME/.docscan-key"
mkdir -p "$KEYDIR"
[ -s "$KEYDIR/password" ] || openssl rand -hex 16 > "$KEYDIR/password"
PASS=$(tr -d '\n' < "$KEYDIR/password")
[ -f "$KEYDIR/release.jks" ] || keytool -genkeypair -keystore "$KEYDIR/release.jks" -storetype PKCS12 \
  -alias docscan -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=DocScan" -storepass "$PASS"

gh repo view "$REPO" >/dev/null 2>&1 || gh repo create "$REPO" --private
URL=$(gh repo view "$REPO" --json url -q .url)

# Nạp secret TRƯỚC khi push để build đầu tiên ký được
base64 "$KEYDIR/release.jks" | tr -d '\n' | gh secret set KEYSTORE_B64 -R "$URL"
printf %s "$PASS" | gh secret set KEYSTORE_PASSWORD -R "$URL"

[ -d .git ] || git init
git config user.name >/dev/null || git config user.name "$(gh api user -q .login)"
git config user.email >/dev/null || git config user.email "$(gh api user -q .login)@users.noreply.github.com"
git remote get-url origin >/dev/null 2>&1 || git remote add origin "$URL.git"
gh auth setup-git
git fetch origin
# Nối tiếp lịch sử có sẵn trên repo, tránh bị từ chối push
if git rev-parse -q --verify origin/main >/dev/null; then git reset -q origin/main; fi
git add --ignore-removal .
git rm -q --ignore-unmatch app/src/main/java/com/hiep/docscan/Enhance.kt
git commit --allow-empty -m "Cập nhật DocScan"
git push origin HEAD:main
echo "Xem build: $URL/actions"
