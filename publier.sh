#!/usr/bin/env bash
# Publie le depot en public sur votre compte GitHub personnel et sur gitlab.com/r.nguemo.
# Usage : ./publier.sh                 compte GitHub = celui connecte dans gh
#         ./publier.sh <login-github>  si gh n'est pas installe (depot vide cree a la main)
# Prerequis : git, et soit gh/glab authentifies, soit les depots vides deja crees a la main.
set -euo pipefail
ORG="${1:-}"
if [ -z "$ORG" ]; then
  ORG="$(gh api user -q .login 2>/dev/null || true)"
  [ -n "$ORG" ] || { echo "Login GitHub introuvable : ./publier.sh <login-github> (ou gh auth login)"; exit 1; }
fi
GITLAB_NS="${GITLAB_NS:-r.nguemo}"
NAME="${NAME:-opennms-proxmox}"
cd "$(dirname "$0")"

# Auteur du commit = votre identite git (et non celle du generateur)
git config user.name >/dev/null || { echo "git config --global user.name/user.email d'abord"; exit 1; }
git commit --amend --reset-author --no-edit -q

if command -v gh >/dev/null && gh auth status >/dev/null 2>&1; then
  gh repo view "$ORG/$NAME" >/dev/null 2>&1 \
    || gh repo create "$NAME" --public --description "Import Proxmox VE (VM, LXC, hyperviseurs) dans OpenNMS"
fi
git remote get-url github >/dev/null 2>&1 || git remote add github "git@github.com:$ORG/$NAME.git"
git push -u github main

if command -v glab >/dev/null && glab auth status >/dev/null 2>&1; then
  glab repo view "$GITLAB_NS/$NAME" >/dev/null 2>&1 \
    || glab repo create "$NAME" --public --description "Import Proxmox VE (VM, LXC, hyperviseurs) dans OpenNMS"
fi
git remote get-url gitlab >/dev/null 2>&1 || git remote add gitlab "git@gitlab.com:$GITLAB_NS/$NAME.git"
git push -u gitlab main
echo "Publie : https://github.com/$ORG/$NAME  et  https://gitlab.com/$GITLAB_NS/$NAME"
