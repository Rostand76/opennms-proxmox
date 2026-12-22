#!/usr/bin/env bash
# Publishes the repository (public) on your personal GitHub account and on gitlab.com/r.nguemo.
# Usage: ./publish.sh                 GitHub account = the one logged in with gh
#        ./publish.sh <github-login>  when gh is not installed (empty repository created by hand)
# Requires git, and either gh/glab logged in, or the empty repositories already created by hand.
set -euo pipefail
ORG="${1:-}"
if [ -z "$ORG" ]; then
  ORG="$(gh api user -q .login 2>/dev/null || true)"
  [ -n "$ORG" ] || { echo "GitHub login not found: ./publish.sh <github-login> (or gh auth login)"; exit 1; }
fi
GITLAB_NS="${GITLAB_NS:-r.nguemo}"
NAME="${NAME:-opennms-proxmox}"
cd "$(dirname "$0")"

# Commit author = your git identity (not the generator's)
git config user.name >/dev/null || { echo "git config --global user.name/user.email first"; exit 1; }
git commit --amend --reset-author --no-edit -q

if command -v gh >/dev/null && gh auth status >/dev/null 2>&1; then
  gh repo view "$ORG/$NAME" >/dev/null 2>&1 \
    || gh repo create "$NAME" --public --description "Import Proxmox VE VMs, LXC containers and nodes into OpenNMS"
fi
git remote get-url github >/dev/null 2>&1 || git remote add github "git@github.com:$ORG/$NAME.git"
git push -u github main

if command -v glab >/dev/null && glab auth status >/dev/null 2>&1; then
  glab repo view "$GITLAB_NS/$NAME" >/dev/null 2>&1 \
    || glab repo create "$NAME" --public --description "Import Proxmox VE VMs, LXC containers and nodes into OpenNMS"
fi
git remote get-url gitlab >/dev/null 2>&1 || git remote add gitlab "git@gitlab.com:$GITLAB_NS/$NAME.git"
git push -u gitlab main
echo "Published: https://github.com/$ORG/$NAME  and  https://gitlab.com/$GITLAB_NS/$NAME"
