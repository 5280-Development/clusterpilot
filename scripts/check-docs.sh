#!/usr/bin/env bash
# REQ-605 (ConOps §4, §6, D5) — doc-vs-source cross-check for
# scripts/README.md.
#
# The README is the harness contract doc; this script is the gate that keeps
# it honest. Pure text scan — no cluster, no server, no network, no jar.
# Bash 3.2-safe.
#
# What it checks:
#   * FORWARD env vars — every CLUSTERPILOT_*/PLAYWRIGHT_* env var read anywhere
#     in the shipped sources (scripts/*.sh, scripts/lib/, scripts/probes/,
#     scripts/tests/, ui/playwright.config.ts, ui/e2e/*.ts) must be named in
#     scripts/README.md.
#   * REVERSE env vars — every such var the README names must still be read
#     by some shipped source: a rename in code leaves a stale doc name, and
#     that flags too.
#   * FILE NAMES — every shipped file under scripts/ (top level, lib/,
#     probes/, tests/) plus ui/playwright.config.ts and ui/e2e/*.ts must be
#     named in the README by repo-relative path.
#   * FLAGS — every --flag on a top-level script's `usage:` line or its
#     `#   scripts/…` header synopsis must appear in the README.
#   * CONTRACT TOKENS — the semantics REQ-605 requires (skip-gate, leg exit
#     0/2/1 = PASS/SKIP/FAIL, --with-fixture + fixture_apply/fixture_teardown
#     trap teardown, clusterpilot-e2e + clusterpilot.dev/e2e, the D5 findings
#     convention, one-time `npx playwright install chromium`, the TMPDIR
#     concurrency caveat) each have a required token; absence flags.
#   * REVERSE PATHS — every `scripts/…` path the README references must
#     exist: doc references to renamed-away files flag.
#
# Usage:
#   scripts/check-docs.sh
#
# Exit codes: 0 README is complete vs sources · 1 gap found or README absent
# · 2 usage error.

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DOC="$ROOT_DIR/scripts/README.md"

[[ $# -eq 0 ]] || { echo "usage: $0" >&2; exit 2; }

if [[ ! -s "$DOC" ]]; then
  echo "check-docs: FAIL — $DOC absent or empty" >&2
  exit 1
fi

MISSING=0
miss() { MISSING=$((MISSING+1)); echo "check-docs: MISSING — $*" >&2; }

# --- sources under audit -------------------------------------------------------
# Explicit globs only — ui/node_modules is never scanned.
ENV_SOURCES=()
for f in "$ROOT_DIR"/scripts/*.sh \
         "$ROOT_DIR"/scripts/lib/*.sh \
         "$ROOT_DIR"/scripts/probes/* \
         "$ROOT_DIR"/scripts/tests/*.sh \
         "$ROOT_DIR"/ui/playwright.config.ts \
         "$ROOT_DIR"/ui/e2e/*.ts; do
  [[ -f "$f" ]] && ENV_SOURCES+=("$f")
done

# --- forward: every env var the sources read is named in the doc ---------------
src_vars="$(grep -hoE '(CLUSTERPILOT|PLAYWRIGHT)_[A-Z0-9_]+' \
            "${ENV_SOURCES[@]}" | sort -u)"
for v in $src_vars; do
  grep -Fq "$v" "$DOC" \
    || miss "env var '$v' is read by shipped sources but never named in scripts/README.md"
done

# --- reverse: every env var the doc names is still read by a source -------------
doc_vars="$(grep -oE '(CLUSTERPILOT|PLAYWRIGHT)_[A-Z0-9_]+' "$DOC" | sort -u)"
for v in $doc_vars; do
  grep -qhF "$v" "${ENV_SOURCES[@]}" \
    || miss "env var '$v' is named in scripts/README.md but read by no shipped source (stale name?)"
done

# --- shipped file names --------------------------------------------------------
for f in "$ROOT_DIR"/scripts/*.sh \
         "$ROOT_DIR"/scripts/lib/* \
         "$ROOT_DIR"/scripts/probes/* \
         "$ROOT_DIR"/scripts/tests/*.sh \
         "$ROOT_DIR"/ui/playwright.config.ts \
         "$ROOT_DIR"/ui/e2e/*.ts; do
  [[ -f "$f" ]] || continue
  rel="${f#"$ROOT_DIR"/}"
  grep -Fq "$rel" "$DOC" \
    || miss "shipped file '$rel' is never named in scripts/README.md"
done

# --- invocation flags ------------------------------------------------------------
# The documented CLI surface is the top-level scripts' `usage:` output lines
# plus their `#   scripts/…` header synopses; every --flag found there must
# appear in the README.
flags="$( { grep -hEi 'usage:' "$ROOT_DIR"/scripts/*.sh; \
           grep -hE '^#[[:space:]]+scripts/' "$ROOT_DIR"/scripts/*.sh; } \
          | grep -oE '\--[a-zA-Z][a-zA-Z0-9-]*' | sort -u )"
for fl in $flags; do
  grep -Fq -- "$fl" "$DOC" \
    || miss "flag '$fl' is on a shipped script's usage line but absent from scripts/README.md"
done

# --- required contract tokens ----------------------------------------------------
# req <literal token> <why REQ-605 needs it documented>
req() { grep -Fq -- "$1" "$DOC" || miss "$2"; }
req "KUBECONFIG"   "ambient env: KUBECONFIG (kubeconfig the contexts come from) not documented"
req "TMPDIR"       "TMPDIR work-dir root / concurrency caveat not documented"
req "mktemp"       "TMPDIR isolation recipe (mktemp -d) not documented"
req "MVN"          "MVN override (maven binary for the jar build fallback / release) not documented"
req "JAVA_HOME"    "JAVA_HOME (JDK with jpackage/jlink for release-build) not documented"
req "PORT"         "PORT env passed to the launched jar not documented"
req "SPRING_PROFILES_ACTIVE" "env -u SPRING_PROFILES_ACTIVE local-mode guarantee not documented"
req "docker-desktop" "default context docker-desktop not documented"
req "/api/health"  "health endpoint GET /api/health not documented"
req "skip-gate"    "skip-gate semantics (unreachable context → SKIP, jar never launched, exit 0) not documented"
req "SKIP"         "leg SKIP semantics not documented"
req "PASS"         "leg PASS semantics not documented"
req "FAIL"         "leg FAIL semantics not documented"
req "exit 0"       "leg exit 0 = PASS not documented"
req "exit 2"       "leg exit 2 = SKIP not documented"
req "exit 1"       "leg exit 1 = FAIL not documented"
req "--with-fixture" "--with-fixture flag semantics not documented"
req "fixture_apply"  "fixture_apply hook not documented"
req "fixture_teardown" "fixture_teardown hook not documented"
req "trap"           "trap-guaranteed fixture teardown not documented"
req "clusterpilot-e2e"   "fixture namespace clusterpilot-e2e not documented"
req "clusterpilot.dev/e2e" "fixture label clusterpilot.dev/e2e not documented"
req "e2e-artifacts"  "ui/e2e-artifacts artifact location not documented"
req "playwright install" "one-time 'npx playwright install chromium' setup not documented"
req "test:e2e"       "'npm run test:e2e' entry point not documented"
req "FIX-"           "D5 findings convention (failures become FIX- task files) not documented"

# --- reverse: scripts/ paths the doc references must exist -----------------------
doc_paths="$(grep -oE 'scripts/[A-Za-z0-9_/.-]+' "$DOC" | sort -u)"
# Sentence/markdown punctuation glued to a path tail is not part of it. The
# pattern sits in a variable — bash 3.2's [[ ]] tokenizer chokes on ; and )
# inside a literal bracket class.
PUNCT_TAIL='*[].,:;)]'
for p in $doc_paths; do
  while [[ "$p" == $PUNCT_TAIL ]]; do p="${p%?}"; done
  [[ -e "$ROOT_DIR/$p" ]] \
    || miss "scripts/README.md references '$p' — no such file or directory (stale reference?)"
done

if [[ $MISSING -gt 0 ]]; then
  echo "check-docs: FAIL — $MISSING gap(s) between scripts/README.md and shipped sources" >&2
  exit 1
fi
echo "check-docs: PASS — scripts/README.md names every shipped script, flag, env var, and required contract token"
exit 0
