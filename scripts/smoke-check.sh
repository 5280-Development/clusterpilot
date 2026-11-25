#!/usr/bin/env bash
# REQ-403.3 (ConOps §6) — smoke check for ONE release artifact.
#
# Usage:
#   scripts/smoke-check.sh <artifact>
#
# What it does (the same assertions DesktopLauncherIT makes, in bash):
#   1. installs/extracts the artifact into a temp dir,
#   2. locates the packaged entry point and launches it exactly as the OS
#      does — no args, so the DesktopLauncher resolves a free loopback port
#      itself,
#   3. scrapes the advertised "http://localhost:<port>" session line from the
#      launcher log, then polls GET /api/health until HTTP 200 inside a
#      bounded timeout,
#   4. sends SIGTERM and asserts the process exits — and the health endpoint
#      stops answering — inside a bounded timeout (no leaked server).
#
# Artifact support (a foreign-OS artifact is reported unsupported, never a
# false "failed"):
#   macOS : .dmg (hdiutil attach), .pkg (pkgutil --expand-full),
#           .tar.gz containing a .app or a jpackage app-image dir
#   Linux : .AppImage (runs it; retries --appimage-extract-and-run without
#           FUSE), .deb (dpkg-deb -x), .rpm (rpm2cpio|cpio), .tar.gz app dir
#   .exe/.msi: a Windows installer needs an interactive OS install — it
#   cannot be launched headlessly on ANY host, including Windows — exit 2.
#   (release-matrix maps exit 2 to `built`, not `failed`.) A plain directory
#   (e.g. a jpackage app-image) is treated as already-installed.
#
# Exit codes: 0 pass · 1 assertion failed · 2 usage/unsupported artifact.
#
# Env overrides:
#   CLUSTERPILOT_SMOKE_HEALTH_TIMEOUT  seconds to wait for health 200 (default 60)
#   CLUSTERPILOT_SMOKE_ADVERT_TIMEOUT  seconds to wait for the advertised URL (15)
#   CLUSTERPILOT_SMOKE_EXIT_TIMEOUT    seconds to wait for exit after SIGTERM (30)
#   CLUSTERPILOT_SMOKE_KEEP            keep the temp install dir (default false)

set -euo pipefail

HEALTH_TIMEOUT="${CLUSTERPILOT_SMOKE_HEALTH_TIMEOUT:-60}"
ADVERT_TIMEOUT="${CLUSTERPILOT_SMOKE_ADVERT_TIMEOUT:-15}"
EXIT_TIMEOUT="${CLUSTERPILOT_SMOKE_EXIT_TIMEOUT:-30}"
KEEP_WORK="${CLUSTERPILOT_SMOKE_KEEP:-false}"

log()  { echo "smoke-check: $*"; }
fail() { echo "smoke-check: FAIL — $*" >&2; exit 1; }
unsup() { echo "smoke-check: UNSUPPORTED — $*" >&2; exit 2; }

[[ $# -eq 1 ]] || { echo "usage: $0 <artifact-path>" >&2; exit 2; }
[[ -e "$1" ]] || { echo "smoke-check: artifact not found: $1" >&2; exit 2; }
ART="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"

case "$(uname -s)" in
  Darwin)                        HOST_OS="macos" ;;
  Linux)                         HOST_OS="linux" ;;
  MINGW*|MSYS*|CYGWIN*|Windows_NT) HOST_OS="windows" ;;
  *)                             HOST_OS="other" ;;
esac

WORK="$(mktemp -d "${TMPDIR:-/tmp}/clusterpilot-smoke.XXXXXX")"
INSTALL_DIR="$WORK/install"
LAUNCH_LOG="$WORK/launcher.log"
MNT=""
PID=""
EXTRA_ARG=""

cleanup() {
  local rc=$?
  if [[ -n "$PID" ]] && kill -0 "$PID" 2>/dev/null; then
    kill -9 "$PID" 2>/dev/null || true
  fi
  if [[ -n "$MNT" ]]; then
    hdiutil detach "$MNT" -quiet >/dev/null 2>&1 || true
  fi
  if [[ "$KEEP_WORK" == "true" ]]; then
    echo "smoke-check: work dir kept: $WORK" >&2
  else
    rm -rf "$WORK"
  fi
  exit "$rc"
}
trap cleanup EXIT

# --- install/extract ------------------------------------------------------------

install_artifact() {
  mkdir -p "$INSTALL_DIR"
  case "$ART" in
    *.dmg)
      [[ "$HOST_OS" == "macos" ]] \
        || unsup "a .dmg can only be exercised on macOS (host: $HOST_OS)"
      MNT="$WORK/mnt"; mkdir -p "$MNT"
      hdiutil attach -nobrowse -readonly -mountpoint "$MNT" "$ART" >/dev/null \
        || fail "hdiutil attach failed for $ART"
      cp -R "$MNT/"*.app "$INSTALL_DIR/" 2>/dev/null \
        || fail "no .app bundle inside $ART"
      hdiutil detach "$MNT" -quiet >/dev/null && MNT="" || true
      ;;
    *.pkg)
      [[ "$HOST_OS" == "macos" ]] \
        || unsup "a .pkg can only be exercised on macOS (host: $HOST_OS)"
      pkgutil --expand-full "$ART" "$INSTALL_DIR/pkg" >/dev/null \
        || fail "pkgutil --expand-full failed for $ART"
      ;;
    *.tar.gz|*.tgz)
      tar -xzf "$ART" -C "$INSTALL_DIR" \
        || fail "could not extract $ART"
      ;;
    *.deb)
      [[ "$HOST_OS" == "linux" ]] \
        || unsup "a .deb can only be exercised on Linux (host: $HOST_OS)"
      command -v dpkg-deb >/dev/null || unsup "dpkg-deb not installed"
      dpkg-deb -x "$ART" "$INSTALL_DIR" || fail "dpkg-deb -x failed for $ART"
      ;;
    *.rpm)
      [[ "$HOST_OS" == "linux" ]] \
        || unsup "an .rpm can only be exercised on Linux (host: $HOST_OS)"
      command -v rpm2cpio >/dev/null || unsup "rpm2cpio not installed"
      (cd "$INSTALL_DIR" && rpm2cpio "$ART" | cpio -idm --quiet) \
        || fail "rpm extract failed for $ART"
      ;;
    *.AppImage)
      [[ "$HOST_OS" == "linux" ]] \
        || unsup "an .AppImage can only be exercised on Linux (host: $HOST_OS)"
      cp "$ART" "$INSTALL_DIR/app.AppImage"
      chmod +x "$INSTALL_DIR/app.AppImage"
      ;;
    *.exe|*.msi)
      unsup "a Windows installer needs an interactive OS install — cannot be launched headlessly (host: $HOST_OS)"
      ;;
    *)
      if [[ -d "$ART" ]]; then
        cp -R "$ART/" "$INSTALL_DIR/" 2>/dev/null \
          || cp -R "$ART" "$INSTALL_DIR/"
      else
        unsup "unrecognized artifact type: $ART"
      fi
      ;;
  esac
}

# --- entry point ------------------------------------------------------------------

# Prints the executable to launch. Search order: macOS .app bundle, top-level
# launcher script (degraded AppImage tarball), top-level *.exe (jpackage
# Windows app-image puts clusterpilot.exe at the app-dir root), jpackage
# <app>/bin/<launcher> layout (deb/rpm/app-image — the bundled runtime's
# bin/ is excluded), AppRun.
find_launcher() {
  local dir="$1" app f
  app="$(find "$dir" -maxdepth 5 -type d -name '*.app' | head -1 || true)"
  if [[ -n "$app" && -d "$app/Contents/MacOS" ]]; then
    for f in "$app/Contents/MacOS/"*; do
      [[ -f "$f" && -x "$f" ]] && { echo "$f"; return 0; }
    done
  fi
  for f in "$dir"/*.sh "$dir"/*/*.sh; do
    [[ -f "$f" && -x "$f" ]] && { echo "$f"; return 0; }
  done
  for f in "$dir"/*.exe "$dir"/*/*.exe; do
    [[ -f "$f" ]] && { echo "$f"; return 0; }
  done
  while IFS= read -r f; do
    case "$f" in
      */runtime/*|*/jre/*|*/bin/java|*/bin/keytool) continue ;;
    esac
    [[ -x "$f" ]] && { echo "$f"; return 0; }
  done < <(find "$dir" -type f -path '*/bin/*' | sort)
  while IFS= read -r f; do
    [[ -x "$f" ]] && { echo "$f"; return 0; }
  done < <(find "$dir" -maxdepth 3 \( -name 'AppRun' -o -name '*.AppImage' \) | sort)
  return 1
}

# --- launch / poll / terminate ----------------------------------------------------

launch() {
  mkdir -p "$WORK/home"
  # Deterministic local-mode boot (mirrors DesktopLauncherIT): scratch HOME,
  # no ambient kubeconfig/profile/ports, headless so the launcher logs the UI
  # URL instead of opening a browser in CI.
  env -u KUBECONFIG -u PORT -u SERVER_PORT -u SPRING_PROFILES_ACTIVE \
      HOME="$WORK/home" \
      JAVA_TOOL_OPTIONS="-Djava.awt.headless=true -Duser.home=$WORK/home" \
      "$LAUNCHER" ${EXTRA_ARG:+$EXTRA_ARG} </dev/null >>"$LAUNCH_LOG" 2>&1 &
  PID=$!
  log "launched $LAUNCHER (pid $PID)"
}

alive() { [[ -n "$PID" ]] && kill -0 "$PID" 2>/dev/null; }

# Zombie-aware liveness: a SIGTERMed child is a zombie until we `wait` for it,
# and `kill -0` still succeeds on zombies.
running() {
  alive || return 1
  local state
  state="$(ps -o stat= -p "$PID" 2>/dev/null || true)"
  [[ "$state" != Z* ]]
}

advertised_port() {
  sed -n 's/.*http:\/\/localhost:\([0-9][0-9]*\).*/\1/p' "$LAUNCH_LOG" 2>/dev/null | head -1 || true
}

health_status() {
  # curl prints 000 via -w on connection failure; `|| true` only masks the
  # exit code (under `set -e`) — it must NOT echo, or the status doubles.
  curl -s -o /dev/null -w '%{http_code}' --max-time 2 \
    "http://localhost:$1/api/health" 2>/dev/null || true
}

tail_log() { tail -30 "$LAUNCH_LOG" 2>/dev/null | sed 's/^/smoke-check:   /' >&2; }

# --- main -------------------------------------------------------------------------

install_artifact

if [[ "$ART" == *.AppImage ]]; then
  LAUNCHER="$INSTALL_DIR/app.AppImage"
else
  LAUNCHER="$(find_launcher "$INSTALL_DIR")" \
    || fail "no executable entry point found inside $ART"
fi
log "artifact=$ART entry=$LAUNCHER"

launch

# Bounded wait for the "Starting ClusterPilot desktop session on
# http://localhost:<port>" advertisement (no-arg packaged invocation — the
# launcher picks the port).
deadline=$(( $(date +%s) + ADVERT_TIMEOUT ))
PORT=""
while [[ -z "$PORT" && $(date +%s) -lt $deadline ]]; do
  PORT="$(advertised_port)"
  if ! running && [[ -z "$PORT" ]]; then
    if [[ "$ART" == *.AppImage && -z "$EXTRA_ARG" ]] \
       && grep -qi 'fuse' "$LAUNCH_LOG" 2>/dev/null; then
      log "AppImage needs FUSE — retrying with --appimage-extract-and-run"
      EXTRA_ARG="--appimage-extract-and-run"
      launch
    else
      tail_log
      fail "launcher exited before advertising its port"
    fi
  fi
  [[ -z "$PORT" ]] && sleep 0.5
done
if [[ -z "$PORT" ]]; then
  tail_log
  fail "no http://localhost:<port> line in launcher log within ${ADVERT_TIMEOUT}s"
fi
log "launcher advertised http://localhost:$PORT"

# Bounded poll for GET /api/health -> 200.
deadline=$(( $(date +%s) + HEALTH_TIMEOUT ))
code="000"
while [[ $(date +%s) -lt $deadline ]]; do
  code="$(health_status "$PORT")"
  [[ "$code" == "200" ]] && break
  running || { tail_log; fail "launcher died while polling health (last status $code)"; }
  sleep 0.5
done
[[ "$code" == "200" ]] || { tail_log; fail "GET /api/health never answered 200 within ${HEALTH_TIMEOUT}s (last status $code)"; }
log "GET /api/health -> 200 on port $PORT"

# SIGTERM and assert clean, bounded exit — plus no leaked server still
# holding the port afterwards.
kill -TERM "$PID" 2>/dev/null || true
deadline=$(( $(date +%s) + EXIT_TIMEOUT ))
while running && [[ $(date +%s) -lt $deadline ]]; do sleep 0.5; done
wait "$PID" 2>/dev/null || true
if running; then
  tail_log
  fail "launcher did not exit within ${EXIT_TIMEOUT}s of SIGTERM"
fi
sleep 0.5
code="$(health_status "$PORT")"
[[ "$code" != "200" ]] \
  || fail "server still answering /api/health after shutdown (leaked process)"

log "SIGTERM -> clean exit; health endpoint closed"
log "PASS ($ART)"
