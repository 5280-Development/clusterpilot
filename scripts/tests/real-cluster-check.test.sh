#!/usr/bin/env bash
# Regression suite for scripts/real-cluster-check.sh + scripts/lib/harness-lib.sh.
#
# Hermetic: stubs kubectl / java (a node health-server) on PATH so the full
# harness lifecycle runs without a cluster or a real jar. Bash 3.2-safe.
#
#   scripts/tests/real-cluster-check.test.sh
#
# Exit 0 when every check passes, 1 otherwise.

set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
HARNESS="$ROOT/scripts/real-cluster-check.sh"
LIB="$ROOT/scripts/lib/harness-lib.sh"

PASS=0; FAIL=0
ok()  { PASS=$((PASS+1)); echo "ok   - $1"; }
bad() { FAIL=$((FAIL+1)); echo "FAIL - $1" >&2; }

# expect <desc> <actual> <expected>
expect() {
  if [[ "$2" == "$3" ]]; then ok "$1"
  else bad "$1 — expected [$3], got [$2]"; fi
}

# zombie-aware liveness for our own children
_alive() {
  kill -0 "$1" 2>/dev/null || return 1
  [[ "$(ps -o stat= -p "$1" 2>/dev/null || true)" != Z* ]]
}

SCRATCH="$(mktemp -d "${TMPDIR:-/tmp}/clusterpilot-harness-test.XXXXXX")"
cleanup_test() {
  pkill -f "$SCRATCH" 2>/dev/null || true
  rm -rf "$SCRATCH"
}
trap cleanup_test EXIT

mk_leg() { # mk_leg <name> <body...>
  local f="$1"; shift
  printf '%s\n' "$@" > "$SCRATCH/$f"
  chmod +x "$SCRATCH/$f"
}

# --- stub toolchain ------------------------------------------------------------
STUBBIN="$SCRATCH/bin"; mkdir -p "$STUBBIN"
cat > "$STUBBIN/kubectl" <<'EOF'
#!/bin/sh
for a in "$@"; do
  case "$a" in
    --raw=/readyz) echo ok; exit 0 ;;
  esac
done
case " $* " in
  *" get-contexts "*) echo docker-desktop; exit 0 ;;
esac
exit 0
EOF
cat > "$STUBBIN/server.cjs" <<'EOF'
require("http").createServer((req, res) => {
  res.writeHead(req.url === "/api/health" ? 200 : 404); res.end();
}).listen(Number(process.env.PORT), "127.0.0.1");
EOF
cat > "$STUBBIN/java" <<EOF
#!/bin/sh
exec node "$STUBBIN/server.cjs"
EOF
chmod +x "$STUBBIN/kubectl" "$STUBBIN/java"
touch "$STUBBIN/fake.jar"

run_stubbed() { # run_stubbed <probe-dir> [extra env VAR=val ...] -- [harness args]
  local probes="$1"; shift
  local envs=() args=()
  while [[ $# -gt 0 && "$1" != "--" ]]; do envs+=("$1"); shift; done
  [[ "${1:-}" == "--" ]] && shift
  args=("$@")
  env PATH="$STUBBIN:$PATH" CLUSTERPILOT_PROBE_DIR="$probes" \
      CLUSTERPILOT_CHECK_JAR="$STUBBIN/fake.jar" "${envs[@]+"${envs[@]}"}" \
      "$HARNESS" ${args[@]+"${args[@]}"} 2>&1
}

echo "== harness regression suite =="

# ==============================================================================
# 1. harness_stop_jar must return inside its bound for a SIGTERM-ignoring child
# ==============================================================================
(
  . "$LIB"
  bash -c 'trap "" TERM; exec sleep 60' &
  HARNESS_PID=$!
  harness_stop_jar 2
) &
stop_pid=$!
deadline=$(( $(date +%s) + 8 ))
while _alive "$stop_pid" && [[ $(date +%s) -lt $deadline ]]; do sleep 0.2; done
if _alive "$stop_pid"; then
  kill -9 "$stop_pid" 2>/dev/null || true
  pkill -9 -f 'exec sleep 60' 2>/dev/null || true
  bad "harness_stop_jar 2 still blocked after 8s against trap-TERM child"
else
  wait "$stop_pid" 2>/dev/null
  ok "harness_stop_jar 2 returned within bound for SIGTERM-ignoring child"
fi

# ==============================================================================
# 2. skip-gate: mixed .sh/.mjs legs enumerate in sorted filename order
# ==============================================================================
mkdir -p "$SCRATCH/probes-order"
PROBE_ORDER="$SCRATCH/probes-order"
cat > "$PROBE_ORDER/02-alpha.mjs" <<'EOF'
#!/usr/bin/env node
process.exit(0);
EOF
cat > "$PROBE_ORDER/05-mike.sh" <<'EOF'
#!/bin/sh
exit 0
EOF
cat > "$PROBE_ORDER/10-zulu.sh" <<'EOF'
#!/bin/sh
exit 0
EOF
chmod +x "$PROBE_ORDER"/*
out="$(KUBECONFIG=/dev/null CLUSTERPILOT_PROBE_DIR="$PROBE_ORDER" "$HARNESS" 2>&1)"
rc=$?
expect "skip-gate exit code" "$rc" "0"
order="$(echo "$out" | grep -E '^(02-alpha|05-mike|10-zulu)' | awk '{print $1}' | tr '\n' ' ' | sed 's/ $//')"
expect "leg enumeration order (sorted filenames)" \
  "$order" "02-alpha.mjs 05-mike.sh 10-zulu.sh"
echo "$out" | grep -q "jar not launched" \
  && ok "skip-gate: jar not launched" \
  || bad "skip-gate: missing 'jar not launched' log line"

# ==============================================================================
# 3. stub 0/2/1 suite against stubbed cluster+jar
# ==============================================================================
mkdir -p "$SCRATCH/probes-021"
PROBE_021="$SCRATCH/probes-021"
cat > "$PROBE_021/01-pass.sh" <<'EOF'
#!/bin/sh
echo "pass leg says hi"
exit 0
EOF
cat > "$PROBE_021/02-skip.sh" <<'EOF'
#!/bin/sh
exit 2
EOF
cat > "$PROBE_021/03-fail.sh" <<'EOF'
#!/bin/sh
echo "deliberate failure output"
exit 1
EOF
chmod +x "$PROBE_021"/*
out="$(run_stubbed "$PROBE_021")"
rc=$?
expect "stub 0/2/1 suite exit code" "$rc" "1"
echo "$out" | grep -Eq '^01-pass\.sh +PASS' && ok "01-pass cell PASS" \
  || bad "01-pass cell not PASS"
echo "$out" | grep -Eq '^02-skip\.sh +SKIP' && ok "02-skip cell SKIP" \
  || bad "02-skip cell not SKIP"
echo "$out" | grep -Eq '^03-fail\.sh +FAIL' && ok "03-fail cell FAIL" \
  || bad "03-fail cell not FAIL"
echo "$out" | grep -q "deliberate failure output" \
  && ok "FAIL leg log dumped under cell" \
  || bad "FAIL leg log not dumped"

# ==============================================================================
# 4. per-leg timeout: a hung leg is killed and reported FAIL, run continues
# ==============================================================================
mkdir -p "$SCRATCH/probes-timeout"
PROBE_TO="$SCRATCH/probes-timeout"
cat > "$PROBE_TO/01-slow.sh" <<'EOF'
#!/bin/sh
sleep 45 &
wait
EOF
cat > "$PROBE_TO/02-after.sh" <<'EOF'
#!/bin/sh
exit 0
EOF
chmod +x "$PROBE_TO"/*
t0=$(date +%s)
out="$(run_stubbed "$PROBE_TO" CLUSTERPILOT_CHECK_LEG_TIMEOUT=3)"
rc=$?
elapsed=$(( $(date +%s) - t0 ))
if [[ $elapsed -lt 20 ]]; then
  ok "timed-out leg bounded (elapsed ${elapsed}s < 20s of a 45s sleep)"
else
  bad "leg timeout did not bound the run (elapsed ${elapsed}s)"
fi
expect "timeout suite exit code" "$rc" "1"
echo "$out" | grep -Eq '^01-slow\.sh +FAIL.*[Tt]imed? ?out|01-slow\.sh +FAIL.*timeout' \
  && ok "01-slow cell FAIL (timeout)" \
  || bad "01-slow cell not a timeout FAIL: $(echo "$out" | grep '^01-slow')"
echo "$out" | grep -Eq '^02-after\.sh +PASS' \
  && ok "run continues past the timed-out leg" \
  || bad "run did not continue past timed-out leg"
sleep 0.5
pgrep -f "$PROBE_TO/01-slow.sh|sleep 45" >/dev/null 2>&1 \
  && bad "timed-out leg left a running process" \
  || ok "timed-out leg left no running process"

# ==============================================================================
# 5. fixture: absent fixture.sh -> exit 2; --with-fixture applies + tears down
# ==============================================================================
mkdir -p "$SCRATCH/probes-fixture"
PROBE_FX="$SCRATCH/probes-fixture"
cat > "$PROBE_FX/05-normal.sh" <<'EOF'
#!/bin/sh
exit 0
EOF
cat > "$PROBE_FX/fixture-10-seeded.sh" <<'EOF'
#!/bin/sh
exit 0
EOF
chmod +x "$PROBE_FX"/*
out="$(run_stubbed "$PROBE_FX" -- --with-fixture)"
rc=$?
expect "--with-fixture with absent fixture.sh" "$rc" "2"

cat > "$PROBE_FX/fixture.sh" <<EOF
#!/bin/sh
fixture_apply()    { touch "$SCRATCH/fixture-applied"; }
fixture_teardown() { touch "$SCRATCH/fixture-torndown"; }
EOF
out="$(run_stubbed "$PROBE_FX")"
rc=$?
expect "default run exit (fixture present, no flag)" "$rc" "0"
echo "$out" | grep -q '^fixture-10-seeded' \
  && bad "fixture-* leg ran without --with-fixture" \
  || ok "fixture-* legs excluded without --with-fixture"
[[ ! -f "$SCRATCH/fixture-applied" ]] \
  && ok "fixture.sh not sourced without --with-fixture" \
  || bad "fixture.sh was sourced without --with-fixture"

out="$(run_stubbed "$PROBE_FX" -- --with-fixture)"
rc=$?
expect "--with-fixture run exit" "$rc" "0"
echo "$out" | grep -Eq '^fixture-10-seeded\.sh +PASS' \
  && ok "fixture-* leg runs under --with-fixture" \
  || bad "fixture-* leg missing under --with-fixture"
[[ -f "$SCRATCH/fixture-applied" ]] \
  && ok "fixture_apply ran" || bad "fixture_apply did not run"
sleep 0.3
[[ -f "$SCRATCH/fixture-torndown" ]] \
  && ok "fixture_teardown ran on EXIT" || bad "fixture_teardown did not run"

# a genuine teardown FAIL must reach the console and fail an otherwise-clean
# run — a deleted-log FAIL while the cluster stays mutated is a false success
cat > "$PROBE_FX/fixture.sh" <<EOF
#!/bin/sh
fixture_apply()    { :; }
fixture_teardown() { echo "fixture_teardown: FAIL — namespace still present" >&2; return 1; }
EOF
out="$(run_stubbed "$PROBE_FX" -- --with-fixture)"
rc=$?
expect "--with-fixture exit code when teardown FAILs" "$rc" "1"
echo "$out" | grep -q "fixture_teardown: FAIL" \
  && ok "teardown FAIL line visible on console" \
  || bad "teardown FAIL line invisible: $out"

# ==============================================================================
# 6. SIGINT mid-leg: the running leg's process tree is killed, not orphaned —
#    async children inherit SIG_IGN, so Ctrl-C alone leaves a fixture-* leg
#    racing fixture_teardown's namespace delete
# ==============================================================================
mkdir -p "$SCRATCH/probes-sigint"
PROBE_SI="$SCRATCH/probes-sigint"
cat > "$PROBE_SI/fixture-10-sleeper.sh" <<EOF
#!/bin/sh
echo \$\$ > "$SCRATCH/sigint-leg.pid"
sleep 60 &
echo \$! > "$SCRATCH/sigint-leg-child.pid"
wait
EOF
cat > "$PROBE_SI/fixture.sh" <<EOF
#!/bin/sh
fixture_apply()    { :; }
fixture_teardown() { touch "$SCRATCH/sigint-torndown"; }
EOF
chmod +x "$PROBE_SI/fixture-10-sleeper.sh"
# Faithful Ctrl-C needs two things this test shell cannot provide itself:
#   1. the harness is an async child, so it inherited SIG_IGN for SIGINT —
#      POSIX forbids a shell from resetting a signal ignored on entry, so a
#      perl trampoline (not `trap -`) restores SIG_DFL before exec
#   2. a terminal sends SIGINT to the whole foreground process group —
#      non-interactive bash only exits on SIGINT when its foreground child
#      dies of it too — so setsid() gives the harness its own group and the
#      test signals the group; the leg still ignores INT and must be killed
#      by cleanup (the orphan mechanism under test)
perl -MPOSIX -e 'POSIX::setsid() >= 0 or die "setsid: $!";
                 $SIG{INT}="DEFAULT"; exec @ARGV' \
     env PATH="$STUBBIN:$PATH" CLUSTERPILOT_PROBE_DIR="$PROBE_SI" \
     CLUSTERPILOT_CHECK_JAR="$STUBBIN/fake.jar" \
     "$HARNESS" --with-fixture > "$SCRATCH/sigint-run.out" 2>&1 &
si_harness=$!
deadline=$(( $(date +%s) + 30 ))
while [[ ! -s "$SCRATCH/sigint-leg.pid" ]] && _alive "$si_harness" \
      && [[ $(date +%s) -lt $deadline ]]; do sleep 0.2; done
if [[ ! -s "$SCRATCH/sigint-leg.pid" ]]; then
  kill -9 -- "-$si_harness" 2>/dev/null || kill -9 "$si_harness" 2>/dev/null || true
  bad "SIGINT check: sleeper leg never started: $(cat "$SCRATCH/sigint-run.out")"
else
  si_leg="$(cat "$SCRATCH/sigint-leg.pid")"
  si_child="$(cat "$SCRATCH/sigint-leg-child.pid" 2>/dev/null || true)"
  kill -s INT -- "-$si_harness" 2>/dev/null   # Ctrl-C: INT the whole group
  deadline=$(( $(date +%s) + 10 ))
  while _alive "$si_harness" && [[ $(date +%s) -lt $deadline ]]; do sleep 0.2; done
  _alive "$si_harness" && { kill -9 "$si_harness" 2>/dev/null || true; }
  wait "$si_harness" 2>/dev/null || true
  sleep 0.5
  if _alive "$si_leg"; then
    kill -9 "$si_leg" 2>/dev/null || true
    bad "SIGINT orphaned the running fixture-* leg (pid $si_leg still alive)"
  else
    ok "SIGINT killed the running fixture-* leg"
  fi
  if [[ -z "$si_child" ]]; then
    bad "SIGINT check: leg child pid never recorded"
  elif _alive "$si_child"; then
    kill -9 "$si_child" 2>/dev/null || true
    bad "SIGINT orphaned the leg's child process (pid $si_child still alive)"
  else
    ok "SIGINT killed the leg's whole process tree"
  fi
  [[ -f "$SCRATCH/sigint-torndown" ]] \
    && ok "fixture_teardown still ran on the SIGINT path" \
    || bad "fixture_teardown skipped on SIGINT path"
fi

# ==============================================================================
# 7. no leaks: harness work dirs removed, stub java server reaped
# ==============================================================================
leftover_work="$(find "${TMPDIR:-/tmp}" -maxdepth 1 -name 'clusterpilot-real-cluster.*' -newer "$STUBBIN/fake.jar" 2>/dev/null | wc -l | tr -d ' ')"
expect "harness work dirs cleaned up" "$leftover_work" "0"
pgrep -f "$STUBBIN/server.cjs" >/dev/null 2>&1 \
  && bad "stub java server still running after teardown" \
  || ok "stub java server reaped after teardown"

echo
echo "harness regression suite: $PASS pass, $FAIL fail"
[[ $FAIL -eq 0 ]]
