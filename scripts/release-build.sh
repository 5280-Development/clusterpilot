#!/usr/bin/env bash
# REQ-403.1 (ConOps D3) — one-command ClusterPilot release build.
#
# Runs `./gradlew -Prelease :server:releasePackage` which:
#   1. builds clusterpilot.jar (fat jar, embedded UI),
#   2. stages the jar + flat runtime deps into build/package-input/,
#   3. jlinks a trimmed runtime into build/jlink-runtime/,
#   4. invokes jpackage into build/dist/,
# then renames the produced installer to
#   clusterpilot-<version>-<os>-<arch>.<ext>
# so every artifact carries version + architecture in its name.
#
# Usage:
#   scripts/release-build.sh [jpackage-type]
#
#   jpackage-type defaults per OS: dmg (macOS), deb (Linux), exe (Windows).
#   Override with arg 1 or CLUSTERPILOT_RELEASE_TYPE (dmg|pkg|exe|msi|deb|rpm|app-image).
#
# Env overrides:
#   JAVA_HOME            JDK with jlink/jpackage (default: ~/.sdkman/candidates/java/current)
#   GRADLEW              gradle executable (default: $ROOT_DIR/gradlew)
#   CLUSTERPILOT_MAIN_CLASS  packaged entry point (default: io.github.fifty280.cluster.pilot.launcher.DesktopLauncher,
#                        REQ-403.2 — resolves the port, boots ClusterPilotApplication, opens
#                        the UI in the default browser; override to package the plain
#                        java -jar entry point instead)
#   CLUSTERPILOT_APP_VERSION installer --app-version (default: project version minus any -SUFFIX;
#                        macOS/Windows installers require numeric a.b.c, and macOS bundlers
#                        reject a leading 0 — so 0.0.1 coerces to 1. The artifact FILENAME
#                        always keeps the true project version.)
#   CLUSTERPILOT_SKIP_UI     skip the npm UI build (default: false)
#   CLUSTERPILOT_SKIP_TESTS  skip unit tests during the release package (default: false)
#
# Signing/notarization: artifacts are UNSIGNED (ConOps §4 — out of scope).
# Hook points documented in packaging/README.md.

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SERVER_BUILD="$ROOT_DIR/server/build.gradle"
DIST_DIR="$ROOT_DIR/server/build/dist"

# Prefer the project's toolchain JDK 21 when present (keeps the bundled runtime
# on the same major as java.version); fall back to sdkman 'current' otherwise.
if [[ -z "${JAVA_HOME:-}" ]]; then
  if [[ -x "$HOME/.sdkman/candidates/java/21.0.2-tem/bin/jlink" ]]; then
    JAVA_HOME="$HOME/.sdkman/candidates/java/21.0.2-tem"
  else
    JAVA_HOME="$HOME/.sdkman/candidates/java/current"
  fi
else
  # CI Windows runners hand a C:\... path to git-bash — normalize for -x tests.
  case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*|Windows_NT) JAVA_HOME="$(cygpath -u "$JAVA_HOME")" ;;
  esac
fi
export JAVA_HOME
GRADLEW="${GRADLEW:-$ROOT_DIR/gradlew}"

EXE_SUFFIX=""
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*|Windows_NT) EXE_SUFFIX=".exe" ;;
esac
if [[ ! -x "$JAVA_HOME/bin/jpackage$EXE_SUFFIX" || ! -x "$JAVA_HOME/bin/jlink$EXE_SUFFIX" ]]; then
  echo "release-build: JAVA_HOME ($JAVA_HOME) has no jpackage/jlink — point it at a full JDK 21+." >&2
  exit 2
fi

# --- platform detection -------------------------------------------------------
case "$(uname -s)" in
  Darwin)                        OS_TAG="macos";   DEFAULT_TYPE="dmg" ;;
  Linux)                         OS_TAG="linux";   DEFAULT_TYPE="deb" ;;
  MINGW*|MSYS*|CYGWIN*|Windows_NT) OS_TAG="windows"; DEFAULT_TYPE="exe" ;;
  *) echo "release-build: unsupported OS '$(uname -s)'" >&2; exit 2 ;;
esac

case "$(uname -m)" in
  arm64|aarch64) ARCH_TAG="arm64" ;;
  x86_64|amd64)  ARCH_TAG="x86_64" ;;
  *)             ARCH_TAG="$(uname -m)" ;;
esac

RELEASE_TYPE="${CLUSTERPILOT_RELEASE_TYPE:-${1:-$DEFAULT_TYPE}}"
MAIN_CLASS="${CLUSTERPILOT_MAIN_CLASS:-io.github.fifty280.cluster.pilot.launcher.DesktopLauncher}"
SKIP_UI="${CLUSTERPILOT_SKIP_UI:-false}"
SKIP_TESTS="${CLUSTERPILOT_SKIP_TESTS:-false}"

# --- resolve project version --------------------------------------------------
VERSION="$(sed -n "s/^version = '\(.*\)'/\1/p" "$SERVER_BUILD" | head -1)"
if [[ -z "$VERSION" ]]; then
  echo "release-build: could not resolve version from $SERVER_BUILD" >&2
  exit 1
fi
# Installers on macOS/Windows want a numeric a.b.c — strip any -SNAPSHOT/-rc suffix.
APP_VERSION="${CLUSTERPILOT_APP_VERSION:-${VERSION%%-*}}"
# macOS bundlers reject a leading-zero version component ("The first number in an
# app-version cannot be zero or negative"): 0.0.1 -> 0.1 -> 1.
while [[ "$APP_VERSION" == 0.* ]]; do APP_VERSION="${APP_VERSION#0.}"; done

echo "release-build: version=$VERSION app-version=$APP_VERSION os=$OS_TAG arch=$ARCH_TAG type=$RELEASE_TYPE main-class=$MAIN_CLASS"

# --- build --------------------------------------------------------------------
mkdir -p "$DIST_DIR"
MARKER="$(mktemp)"

GRADLE_ARGS=(
  -Prelease
  "-Pclusterpilot.skip.ui=$SKIP_UI"
  "-Pclusterpilot.release.jdk.home=$JAVA_HOME"
  "-Pclusterpilot.release.type=$RELEASE_TYPE"
  "-Pclusterpilot.release.main-class=$MAIN_CLASS"
  "-Pclusterpilot.release.app-version=$APP_VERSION"
)
[[ "$SKIP_TESTS" == "true" ]] && GRADLE_ARGS+=(-x test)

"$GRADLEW" -p "$ROOT_DIR" "${GRADLE_ARGS[@]}" :server:releasePackage

# --- normalize artifact name --------------------------------------------------
ARTIFACT="$(find "$DIST_DIR" -maxdepth 1 -type f -newer "$MARKER" \
            \( -name '*.dmg' -o -name '*.pkg' -o -name '*.exe' -o -name '*.msi' \
               -o -name '*.deb' -o -name '*.rpm' -o -name '*.AppImage' \
               -o -name '*.tar.gz' \) | head -1)"
rm -f "$MARKER"

if [[ -z "$ARTIFACT" ]]; then
  # app-image produces a directory, not a file — report it and leave naming to
  # the caller (matrix task decides per-OS packaging of app images).
  ARTIFACT_DIR="$(find "$DIST_DIR" -mindepth 1 -maxdepth 1 -type d | head -1)"
  if [[ -n "$ARTIFACT_DIR" ]]; then
    echo "release-build: produced app-image directory: $ARTIFACT_DIR"
    exit 0
  fi
  echo "release-build: jpackage produced no artifact in $DIST_DIR" >&2
  exit 1
fi

EXT="${ARTIFACT##*.}"
[[ "$ARTIFACT" == *.tar.gz ]] && EXT="tar.gz"
FINAL="$DIST_DIR/clusterpilot-${VERSION}-${OS_TAG}-${ARCH_TAG}.${EXT}"
mv -f "$ARTIFACT" "$FINAL"

if [[ ! -s "$FINAL" ]]; then
  echo "release-build: artifact is empty: $FINAL" >&2
  exit 1
fi

echo "release-build: OK -> $FINAL ($(du -h "$FINAL" | cut -f1) bytes, unsigned)"
