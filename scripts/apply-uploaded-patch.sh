#!/usr/bin/env bash
set -Eeuo pipefail

ROOT="$(git rev-parse --show-toplevel)"
cd "$ROOT"

PATCH_FILE="${1:-}"
if [[ -z "$PATCH_FILE" ]]; then
  mapfile -t PATCHES < <(find "$ROOT" -maxdepth 2 -type f -name '*.patch' -not -path '*/.git/*' -print)
  if [[ "${#PATCHES[@]}" -ne 1 ]]; then
    echo "Bitte genau eine .patch-Datei im Repository-Ordner ablegen oder den Pfad angeben:"
    echo "  ./scripts/apply-uploaded-patch.sh ./dein.patch"
    printf 'Gefundene Patch-Dateien: %s\n' "${#PATCHES[@]}"
    exit 2
  fi
  PATCH_FILE="${PATCHES[0]}"
fi

if [[ ! -f "$PATCH_FILE" ]]; then
  echo "Patch-Datei nicht gefunden: $PATCH_FILE" >&2
  exit 2
fi
PATCH_FILE="$(realpath "$PATCH_FILE")"

if [[ -n "$(git status --porcelain)" ]]; then
  echo "Arbeitsverzeichnis ist nicht sauber. Bitte Änderungen zuerst sichern oder verwerfen." >&2
  git status --short
  exit 2
fi

if ! command -v gh >/dev/null 2>&1; then
  echo "GitHub CLI (gh) fehlt. Öffne den Codespace erneut mit der bereitgestellten Dev-Container-Konfiguration." >&2
  exit 2
fi
if ! gh auth status >/dev/null 2>&1; then
  echo "GitHub CLI ist nicht angemeldet. In Codespaces sollte gh automatisch authentifiziert sein." >&2
  exit 2
fi

STAMP="$(date -u +%Y%m%d-%H%M%S)"
BRANCH="patch/grimac-honeypot-${STAMP}"

git switch -c "$BRANCH"

echo "Prüfe und wende Patch an: $PATCH_FILE"
if ! git apply --3way --whitespace=fix "$PATCH_FILE"; then
  echo
  echo "Patch konnte nicht sauber angewendet werden. Es wurde kein Commit erstellt."
  echo "Prüfe Konflikte mit: git status"
  exit 1
fi

git diff --check
echo
echo "Änderungsübersicht:"
git diff --stat

git add -A
git commit -m "Add GrimAC honeypot replay integration"
git push --set-upstream origin "$BRANCH"

gh pr create \
  --base main \
  --head "$BRANCH" \
  --title "Add GrimAC honeypot replay integration" \
  --body "Applies the uploaded GrimAC honeypot patch on a dedicated branch. No changes are pushed directly to main. Please review the diff and CI results before merging."

echo
echo "Fertig: Patch wurde angewendet und als Pull Request eingereicht."
