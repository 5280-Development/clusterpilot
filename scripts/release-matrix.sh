#!/usr/bin/env bash
# REQ-403.3 (ConOps §3.3, §4, §6) — platform release matrix.
#
# Enumerates the full release matrix, runs scripts/release-build.sh once per
# target reachable on this host, smoke-checks each produced artifact with
# scripts/smoke-check.sh, and prints a per-target status table.
#
# jpackage only emits its own platform's installer types — there is no
# cross-compilation — so every off-OS (or off-arch) target reports `skipped`,
# never `failed`. The AppImage cell is best-effort (ConOps §4): on Linux it
# builds `--type app-image` and runs `appimagetool` when present; when the
# tool is absent it emits a tar.gz of the app image plus a launcher script
# and reports `degraded` — still a success.
#
# Usage:
#   scripts/release-matrix.sh
#
# Exit: 0 unless a target NATIVE to this host failed to build or failed the
# smoke check. Skipped/degraded cells never fail the run. A native artifact
# whose type smoke-check cannot exercise non-interactively (smoke exit 2 —
# e.g. a Windows .exe/.msi installer, which needs an interactive OS install
# even on a Windows host) records `built` with a
# `(smoke unsupported: <reason>)` note — the build signal is real, it is not
# a failure.
#
# Statuses: built · skipped · degraded · failed
#
# Env:
#   KUBEVIEW_SKIP_SMOKE=true         build only — no per-artifact smoke run
#   KUBEVIEW_TYPE_<TARGET>=<type>    per-target jpackage type override, e.g.
#                                  KUBEVIEW_TYPE_MACOS_ARM64=pkg (README's
#                                  headless-dmg caveat) or =msi on Windows
#   (plus every scripts/release-build.sh env var — JAVA_HOME, MVN,
#    KUBEVIEW_SKIP_UI, … — passed straight through)
#
# Per-target logs: server/target/release-logs/<target>.log (+ -smoke.log).

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIST_DIR="$ROOT_DIR/server/target/dist"
LOG_DIR="$ROOT_DIR/server/target/release-logs"
MVN="${MVN:-mvn}"
SKIP_SMOKE="${KUBEVIEW_SKIP_SMOKE:-false}"

log() { echo "release-matrix: $*"; }

# --- host detection (mirrors release-build.sh) ------------------------------------
case "$(uname -s)" in
  Darwin)                         HOST_OS="macos" ;;
  Linux)                          HOST_OS="linux" ;;
  MINGW*|MSYS*|CYGWIN*|Windows_NT) HOST_OS="windows" ;;
  *) echo "release-matrix: unsupported OS '$(uname -s)'" >&2; exit 2 ;;
esac
case "$(uname -m)" in
  arm64|aarch64) HOST_ARCH="arm64" ;;
  x86_64|amd64)  HOST_ARCH="x86_64" ;;
  *)             HOST_ARCH="$(uname -m)" ;;
esac

# --- the matrix ---------------------------------------------------------------------
# id | required OS | required arch (any = host arch) | default jpackage type
MATRIX=(
  "macos-arm64|macos|arm64|dmg"
  "macos-x64|macos|x86_64|dmg"
  "windows|windows|any|exe"
  "linux-deb|linux|any|deb"
  "linux-rpm|linux|any|rpm"
  "linux-appimage|linux|any|appimage"
)

mkdir -p "$DIST_DIR" "$LOG_DIR"

# Project version — needed to name the AppImage artifacts the matrix
# assembles itself (installer artifacts are named by release-build.sh).
VERSION="$("$MVN" -B -q -f "$ROOT_DIR/server/pom.xml" help:evaluate \
            -Dexpression=project.version -DforceStdout 2>/dev/null | tail -1)"
[[ -n "$VERSION" ]] || log "warning: could not resolve project.version — AppImage naming will use 'unknown'"

T_NAME=(); T_STATUS=(); T_DETAIL=()
record() {
  T_NAME+=("$1"); T_STATUS+=("$2"); T_DETAIL+=("$3")
  log "$1: $2 — $3"
}

# newest file/dir produced in dist/ since $MARKER
produced_file() { find "$DIST_DIR" -maxdepth 1 -type f -name 'kubeview-*' -newer "$1" | head -1 || true; }
produced_dir()  { find "$DIST_DIR" -mindepth 1 -maxdepth 1 -type d -newer "$1" | head -1 || true; }

# Runs release-build.sh for one jpackage type; echoes the artifact path on
# success. Returns release-build's exit code.
run_build() {
  local type="$1" tlog="$2"
  KUBEVIEW_RELEASE_TYPE="$type" "$ROOT_DIR/scripts/release-build.sh" \
    >"$tlog" 2>&1
}

# Runs smoke-check.sh; records the outcome in globals SMOKE_OK/SMOKE_NOTE
# (name references avoided for bash 3.2). Exit codes are distinguished:
#   0 → SMOKE_OK=true,  "(smoke ok)"
#   2 → SMOKE_OK=true,  "(smoke unsupported: <reason>)" — UNSUPPORTED is not a
#       failure: the artifact built fine, smoke-check just can't exercise it
#       non-interactively (e.g. a Windows .exe installer on any host).
#   * → SMOKE_OK=false, "smoke failed — see <log>"
run_smoke() {
  local artifact="$1" slog="$2" rc reason
  SMOKE_OK=false; SMOKE_NOTE=""
  if [[ "$SKIP_SMOKE" == "true" ]]; then
    SMOKE_OK=true; SMOKE_NOTE="(smoke skipped)"
    return 0
  fi
  "$ROOT_DIR/scripts/smoke-check.sh" "$artifact" >"$slog" 2>&1
  rc=$?
  case "$rc" in
    0)
      SMOKE_OK=true; SMOKE_NOTE="(smoke ok)" ;;
    2)
      reason="$(grep -o 'UNSUPPORTED — .*' "$slog" | head -1 || true)"
      reason="${reason#UNSUPPORTED — }"
      SMOKE_OK=true
      SMOKE_NOTE="(smoke unsupported${reason:+: $reason})" ;;
    *)
      SMOKE_NOTE="smoke failed — see $slog" ;;
  esac
}

# Linux-only AppImage flow: jpackage --type app-image, then appimagetool when
# present, else the documented tar.gz + launcher-script fallback.
build_appimage() {
  local tlog="$1" slog="$2" marker="$3" appdir artifact tarball stage launcher_rel
  run_build "app-image" "$tlog" || return 1
  appdir="$(produced_dir "$marker")"
  [[ -n "$appdir" ]] || return 1

  if command -v appimagetool >/dev/null; then
    artifact="$DIST_DIR/kubeview-${VERSION:-unknown}-linux-${HOST_ARCH}.AppImage"
    if ! appimagetool "$appdir" "$artifact" >>"$tlog" 2>&1; then
      record "linux-appimage" "failed" "appimagetool failed — see $tlog"
      return 0
    fi
    run_smoke "$artifact" "$slog"
    if $SMOKE_OK; then
      record "linux-appimage" "built" "$artifact $SMOKE_NOTE"
    else
      record "linux-appimage" "failed" "$artifact — $SMOKE_NOTE"
    fi
    return 0
  fi

  # Degraded path (ConOps §4): tar.gz of the app image + a launcher script.
  stage="$(mktemp -d "${TMPDIR:-/tmp}/kubeview-appimage.XXXXXX")"
  cp -R "$appdir" "$stage/" \
    || { echo "cp -R $appdir into staging dir failed" >>"$tlog"; rm -rf "$stage"; return 1; }
  launcher_rel="$(cd "$stage" && find . -type f -path '*/bin/*' \
                    ! -path '*/runtime/*' | head -1 || true)"
  launcher_rel="${launcher_rel#./}"
  if [[ -z "$launcher_rel" ]]; then
    echo "no */bin/* launcher found inside $appdir — refusing to ship a broken tarball" >>"$tlog"
    rm -rf "$stage"
    return 1
  fi
  cat > "$stage/kubeview-run.sh" <<EOF
#!/bin/sh
# KubeView AppImage fallback launcher (ConOps §4 — appimagetool absent on the
# build host). Runs the unpacked jpackage app image next to this script.
exec "\$(dirname "\$0")/$launcher_rel" "\$@"
EOF
  chmod +x "$stage/kubeview-run.sh"
  tarball="$DIST_DIR/kubeview-${VERSION:-unknown}-linux-${HOST_ARCH}-appimage.tar.gz"
  (cd "$stage" && tar -czf "$tarball" .) || { rm -rf "$stage"; return 1; }
  rm -rf "$stage"
  run_smoke "$tarball" "$slog"
  if $SMOKE_OK; then
    record "linux-appimage" "degraded" \
      "$tarball $SMOKE_NOTE (appimagetool absent — tar.gz + launcher per ConOps §4)"
  else
    record "linux-appimage" "failed" "$tarball $SMOKE_NOTE"
  fi
}

# --- run the matrix -------------------------------------------------------------------
log "host: $HOST_OS/$HOST_ARCH — enumerating ${#MATRIX[@]} targets"

for spec in "${MATRIX[@]}"; do
  IFS='|' read -r id req_os req_arch type <<< "$spec"

  if [[ "$req_os" != "$HOST_OS" || ( "$req_arch" != "any" && "$req_arch" != "$HOST_ARCH" ) ]]; then
    need="$req_os"; [[ "$req_arch" == "any" ]] || need="$req_os $req_arch"
    record "$id" "skipped" "requires a $need host (jpackage has no cross-compile)"
    continue
  fi

  # Per-target type override, e.g. KUBEVIEW_TYPE_MACOS_ARM64=pkg.
  override_var="KUBEVIEW_TYPE_$(echo "$id" | tr 'a-z-' 'A-Z_')"
  type="${!override_var:-$type}"

  tlog="$LOG_DIR/$id.log"
  slog="$LOG_DIR/$id-smoke.log"
  marker="$(mktemp)"

  if [[ "$id" == "linux-appimage" ]]; then
    if build_appimage "$tlog" "$slog" "$marker"; then
      rm -f "$marker"; continue
    fi
    rm -f "$marker"
    record "$id" "failed" "app-image build failed — see $tlog"
    continue
  fi

  if ! run_build "$type" "$tlog"; then
    rm -f "$marker"
    record "$id" "failed" "release-build.sh ($type) failed — see $tlog"
    continue
  fi
  artifact="$(produced_file "$marker")"
  # An app-image type override produces a *directory* artifact — fall back.
  [[ -n "$artifact" ]] || artifact="$(produced_dir "$marker")"
  rm -f "$marker"
  if [[ -z "$artifact" ]]; then
    record "$id" "failed" "release-build.sh produced no artifact — see $tlog"
    continue
  fi

  run_smoke "$artifact" "$slog"
  if $SMOKE_OK; then
    record "$id" "built" "$artifact $SMOKE_NOTE"
  else
    record "$id" "failed" "$artifact — $SMOKE_NOTE"
  fi
done

# --- report -----------------------------------------------------------------------------
echo
echo "== KubeView release matrix (host: $HOST_OS/$HOST_ARCH) =="
printf '%-16s %-9s %s\n' "target" "status" "artifact / detail"
printf '%-16s %-9s %s\n' "----------------" "---------" "----------------"
built=0; skipped=0; degraded=0; failed=0
for i in "${!T_NAME[@]}"; do
  printf '%-16s %-9s %s\n' "${T_NAME[$i]}" "${T_STATUS[$i]}" "${T_DETAIL[$i]}"
  case "${T_STATUS[$i]}" in
    built)    built=$((built+1)) ;;
    skipped)  skipped=$((skipped+1)) ;;
    degraded) degraded=$((degraded+1)) ;;
    failed)   failed=$((failed+1)) ;;
  esac
done
echo
echo "matrix: $built built, $degraded degraded, $skipped skipped, $failed failed (logs: $LOG_DIR)"

if [[ "$failed" -gt 0 ]]; then
  exit 1
fi
exit 0
