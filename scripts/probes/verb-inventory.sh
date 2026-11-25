#!/usr/bin/env bash
# REQ-602.5 — default-path verb inventory leg (ConOps §4 zero-mutation, §6
# auditable inventory).
#
# Seam under test: none — this leg issues NO cluster and NO server traffic.
# It is a static source scan of the sibling probe legs, run inside the
# default pass so the "default pass mutates nothing" claim is machine-checked
# rather than asserted.
#
# Scanned set: every *.sh / *.mjs file directly under
# ${CLUSTERPILOT_PROBE_DIR:-scripts/probes} — executable or not. The harness only
# runs executable files as legs, but a non-executable sibling can be sourced
# or `node file.mjs`d by a leg, so the whole directory is audited. Minus this
# file, the sourced library fixture.sh, and every fixture-* leg (the opt-in
# mutation surface, exempt per REQ-602.5).
#
# Allowed surface:
#   .sh   GET requests, the single connect POST on /api/clusters/{ctx}/connect,
#         read-only kubectl (get/describe/logs/top/…), and the ConOps §4
#         sanctioned `kubectl exec … -- true` no-op.
#   .mjs  GET fetches, the same connect POST, and WebSocket send() payloads
#         whose client->server message type is subscribe or unsubscribe.
#
# ---------------------------------------------------------------------------
# Matching strategy (scoped to call sites, not arbitrary text):
# ---------------------------------------------------------------------------
# Comments are stripped before matching — `#` for .sh, `//` and `/* */` for
# .mjs — with quote parity so '#'/'//' inside string literals are preserved.
# .sh backslash line-continuations are joined into logical lines, so a
# wrapped `curl … \` + `-d @f` or `kubectl … \` + `delete pod` still flags;
# multi-line quoted strings join the same way so verb prose inside them
# masks out instead of flagging on the continuation line. Violations report
# the first physical line of the logical line (the call).
#
# Heredoc bodies are stdin data, not commands: a `<<`-delimited span on a
# .sh line marks the following physical lines as data until the delimiter
# reappears alone, so verb-looking prose inside a docs/usage heredoc does
# not flag. Detection runs on the masked line (a `<<EOF` inside a prose
# string is masked out; a `<<` feeding an interpreter tool still flags on
# its own line — `sh <<'EOF'` is an unaudited stdin program).
#
# A second, masked copy of each .sh line blanks the interior of quoted spans
# that contain whitespace (prose strings). Word-level checks — the bareword
# rule and function-argument words — run on the masked line so verb prose in
# strings does not FP; flag-level checks (-X, -d, …) run on the raw segment
# because a quoted flag is still delivered to the tool. `eval`/`sh -c` on a
# quoted literal is audited by scanning the literal's interior as a nested
# program — a wrapped mutation inside it is otherwise invisible to the mask.
#
# Each logical line is split into command segments at | ; & > separators
# found OUTSIDE masked quotes, and every tool check is scoped to the segment
# carrying that tool's token — `curl … | cut -d:` / `| awk -F` / `| grep -F`
# do not flag because those flags belong to the text tool, not curl.
#
# .sh violations (per segment):
#   * curl with any non-GET method literal:
#       -X V · -XV · --request V · --request=V — case-insensitive, and any
#       literal method other than GET flags (POST/PUT/PATCH/DELETE/HEAD/
#       OPTIONS/…). Flag and verb may be split-quoted ("-X" "DELETE").
#       A $-parameterized `-X "$1"`/`"$VAR"` inside a function body is
#       audited at the enclosing function's call sites (a mutating verb
#       word there flags); at top level nothing audits it — it flags.
#       Any other non-literal method (`-X {}` via xargs, substitutions)
#       flags as unauditable.
#       -I/--head (HEAD) flags, including bundled short flags like -sSI —
#       `-I` tokens owned by `xargs` are not curl's (xargs -I {} curl -X {}
#       flags as the non-literal -X it is).
#   * curl carrying a request body without -X:
#       -d · --data* · -F/--form · -T/--upload-file  (implies POST/PUT;
#       `-G`/`--get` on the same segment reverts it to GET — exempted)
#   * wget with `--method=<non-GET>` (non-literal method also flags as
#     unauditable) or `--post-data`/`--post-file`/`--body-*`.
#   * httpie: an `http`/`https` command whose first argument is a non-GET
#     method word (case-insensitive).
#   * cluster-mutating CLIs other than kubectl — helm, oc, kustomize,
#     argocd, flux, tilt, skaffold, terraform, velero, eksctl — flag on their mutating
#     subcommands anywhere in the tail (helm delete|uninstall|install|
#     upgrade|rollback|create|package|push|pull|repo|plugin|dependency|
#     registry|test; oc shares the kubectl list plus exec/rsh — same
#     `-- [env …] true` exemption — adm|new-*|start-build|tag|import-
#     image|login|logout|policy|project|registry|secrets|observe|
#     cancel-build; kustomize edit|create|cfg|fn|localize; argocd
#     delete|create|sync|apply|patch|set|unset|add|rm|remove|rollback|
#     terminate|invoke|run|login|logout|relogin|admin|update|edit|
#     actions|allow|deny|override; flux bootstrap|create|delete|install|
#     uninstall|reconcile|resume|suspend|push|pull|upgrade; tilt up|down|
#     ci|args|disable|enable|patch|trigger|create|delete|apply|install|
#     uninstall|update|edit|set|docker|api|exec; skaffold dev|run|debug|
#     deploy|delete|apply|exec|init|fix|render|build|clean|config;
#     terraform apply|destroy|import|init|workspace|state|taint|untaint|
#     force-unlock|fmt|test|login|logout|get|console; velero delete|
#     create|restore|install|uninstall|snapshot; eksctl create|delete|
#     scale|drain|upgrade|set|unset|update|utils). Read-only
#     invocations (helm list, oc get, terraform plan, kustomize build,
#     velero get, eksctl get) stay clean.
#   * first-word gates resolve through a shared "effective callee" pass —
#     env-prefix assignments, `if`/`while`/`until`/`do`/`then`/`else`/`elif`/
#     `!` guards, and the wrapper chain sudo / env / command / builtin /
#     exec / nice / time / nohup / setsid / stdbuf / xargs / timeout /
#     watch / flock / doas / pkexec / runuser / ionice / taskset / chrt /
#     strace / ltrace / unshare / nsenter / chroot / setpriv (options,
#     VAR=val prefixes, and wrapper-owned positionals like timeout's
#     duration, flock's lockfile, taskset's mask and chroot's newroot
#     consumed per-tool) — so `sudo make deploy`, `env ./mutate`,
#     `timeout 5 make deploy`, `flock /tmp/lock make deploy`,
#     `sudo http delete`, `sudo $cmd delete` and `xargs -n1 k` cannot
#     slip past the runner, exec-path, httpie, source or var-dispatch
#     gates. `command -v`/`-V`/`-p` are queries, not executions —
#     resolution stops at the option and stays clean. Wrappers that take
#     a command STRING — su/sg/runuser/flock `-c '…'` (also --command /
#     --session-command) — are audited like `sh -c`: a quoted literal is
#     scanned as a nested program, a computed or unquoted word flags.
#   * a command position that is a substitution — `` `cmd` `` or `$(cmd)` —
#     runs whatever the substituted text emits: unauditable.
#   * xargs feeding a local function or a gated tool via stdin — the
#     arguments are not in the segment: `xargs -n1 kubectl` flags;
#     `xargs -I{} curl {}` stays clean (the -I/-J/--replace substitution
#     lands in a literal slot the per-flag checks already audit).
#   * a mutating verb/flag handed to an unaudited callee — any locally
#     defined shell function or a variable-dispatched command (`"$X" args`):
#       -X/--request <non-GET> · -d/-F/-T/--data*/--upload-file (the same
#       `-G`/`--get` exemption) · a first argument that is an HTTP verb word
#       (case-insensitive: post/put/patch/delete/head/options/trace/connect)
#       or a mutating kubectl subcommand word ANYWHERE in the arg list —
#       global flags (-n/--context/--kubeconfig/-o) routinely precede the
#       subcommand (`k -n default delete pod` flags).
#     Interprocedural analysis deliberately stops there: mutating args and
#     curl-style flags are flagged; deeper call graphs are not. A bare
#     variable-dispatched command with no args (`$c`) flags outright —
#     whatever the variable holds runs unaudited.
#   * a bareword verb passed to a helper: `request POST "…"` — any word
#     followed by a standalone POST|PUT|PATCH|DELETE token. Whole-token
#     matching means "POSTed", "DELETED", jq filters, or `type:` fields do
#     not match. The check is skipped when the segment's command (or the
#     verb's immediate receiver) is a prose/text/declaring word — echo,
#     printf, cat, grep, sed, awk, jq, cut, tr, sort, test, [, [[, case,
#     for, while, if, local, declare, typeset, export, readonly, unset, set,
#     source, ., and the usual file/text tools.
#   * kubectl followed by a mutating subcommand on the same segment:
#       delete apply patch create replace scale autoscale annotate label
#       drain cordon uncordon taint edit expose run attach cp debug evict set
#       · rollout undo|restart|pause|resume · exec — except the ConOps §4
#       sanctioned no-ops `exec … -- true` / `-- /bin/true` /
#       `-- /usr/bin/true` / `-- env [VAR=x …] true` — plus
#       `kubectl config` mutating subcommands (use-context|set-context|
#       set-cluster|set-credentials|delete-context|delete-cluster|
#       delete-user|rename-context|set — get-contexts/current-context/
#       view stay clean), the krew-plugin subcommands ctx|ns|krew
#       gated as the first word after global options (`kubectl get ns`
#       reads stay clean), and `kubectl auth` resolved to ITS second
#       word — `can-i`/`whoami` are reads (the can-i verb ARGUMENT is
#       audited, never run, so it is exempt from the word-anywhere
#       match) while `auth reconcile` and unenumerated auth
#       subcommands flag.
#   * inline interpreters — `node -e`, `deno eval`, `bun -e`, `python -c`,
#     `ruby -e`, `perl -e`, `php -r`, heredoc/pipe-to-shell stdin programs
#     (`<<`, `<` file redirects, `| sh`, `| sh -s`, `| sudo sh`), or any
#     script argument that
#     does not resolve to a scanned *.sh/*.mjs sibling: the code is not in
#     the scanned surface -> flag, not skip. The same stdin-program gate
#     covers non-interpreter channels — ssh/at/batch/crontab/mysql/
#     mariadb/psql/sqlite3/mongo/mongosh/redis-cli fed by heredoc, by a
#     `< file` redirect, OR by pipe (remote shell, queued job, installed
#     crontab, SQL batch),
#     gated as the segment's effective command so `| grep -F at` stays
#     clean; a `||`-headed use flags conservatively like `|| sh`.
#     `sh -c`/`bash -c`/`eval` on a quoted literal is audited by scanning
#     the literal's interior as a nested program (adjacent quote spans are
#     unquoted-concatenated first: eval "kube""ctl …" is `kubectl …`
#     inside); on a computed string they flag outright, and an unquoted
#     program word (`sh -c oneword`, `sh -c {}`) flags too — it runs a
#     program outside the audited surface.
#   * exec'd or sourced files outside the audited set: `./mutate`,
#     `bash mutate`, `source ./lib.txt`, `. ./mutate`, any `/abs`/`./`/`../`
#     path that does not resolve to a scanned *.sh/*.mjs sibling —
#     including a `..` tail on a "$(dirname …)"-rooted source path.
#   * quote-pair token splitting — `kubectl""`, `dele''te`, `k'u'bectl`,
#     `curl"" -d` — a collapsed copy of each segment (empty pairs dropped,
#     single-token spans unquoted, word-adjacent whitespace spans unquoted)
#     is matched alongside the raw one, the same obfuscation class as
#     `kube\ctl`.
#   * task/build runners — make, npm, npx, yarn, pnpm, bunx, rake, mvn,
#     gradle, cargo, go, just, task, bundle, poetry — they execute code
#     (Makefile targets, package.json scripts, fetched packages) outside
#     the scanned surface.
#   * backslash-obfuscated tool tokens (`kube\ctl`, `c\url`) — flag when
#     de-escaping reveals a gated tool name.
#   * raw channels: nc/ncat/socat/telnet, `openssl s_client`, /dev/tcp,
#     /dev/udp, `eval`/`source`/`sh -c` on computed strings, `source`/`.' of
#     files outside the probe dir — all "not statically auditable" flags.
#
# .mjs violations:
#   * fetch(...) / new Request(...) with a literal non-GET method, or an
#     options object whose nearest preceding `ident = {` declaration —
#     plus any `ident.method =`/`??=`/`||=` mutation or non-object
#     reassignment before the call — carries such a method literal; an
#     options argument that cannot be statically resolved is flagged. A
#     single-argument fetch of a bare identifier resolves the identifier's
#     declaration: `= new Request(...)` (audited at its own site), another
#     expression (a GET — clean), a call result, or nothing -> flagged.
#   * any send(...) call site — including ws["send"](…) bracket dispatch, a
#     `?.` optional-call (fetch?.(…), send?.(…)), a newline between callee
#     and `(`, and one level of ident aliasing (`const f = fetch; f(…)`,
#     `const s2 = ws.send; s2(…)`) — whose payload carries a literal
#     type: "<x>" where <x> is not subscribe/unsubscribe — including a
#     variable payload resolved back to its nearest preceding `ident = {`
#     declaration plus `ident.type =` mutations — or whose payload cannot
#     be statically audited.
#   * fetch/send invoked reflectively — .call(/.apply(/.bind(, the bracket
#     form ws["send"].call(…), or Reflect.apply/.call/.bind with a
#     fetch/send-ish first argument — flags outright as not statically
#     auditable.
#   * non-audited client surface: import/require/dynamic-import() of
#     node:http(s), net, tls, dgram, http2, child_process, vm, undici,
#     axios, got, node-fetch, or DB/queue clients (single/double-quoted or
#     template-literal specifiers); qualified calls like
#     http.request(...)/net.connect(...) (.get excepted — it is a GET);
#     any `request(...)` or `.request(...)` call site; fluent
#     .post(/.put(/.patch( calls; bare or dot-qualified child_process
#     calls (execSync, spawn, exec, fork, … — plain .exec( excepted: it is
#     RegExp.prototype.exec); navigator.sendBeacon; Deno.run/Command/serve/
#     spawn/exec; Bun.spawn/spawnSync/exec/run/serve/write/connect/listen/
#     udpSocket/plugin; worker_threads imports and new Worker(…);
#     Function(…) — with or without `new`; whole-word `eval` in call OR
#     value position — eval(…), (0, eval)(…), eval.call/apply,
#     `const e = eval`, globalThis.eval — matched on a string-masked line
#     so "eval complete"/'eval'/`eval ${x}` inside literals stay clean;
#     and setTimeout/setInterval on
#     a string-literal first argument (the function-arg form stays
#     clean). All flag as "not statically auditable".
#
# Exemption: a POST call site is exempt only when the same logical line
# carries the sanctioned path /api/clusters/<one-segment>/connect anchored at
# both edges — /connect/extra, /evil/connect, and /connect.json all flag.
# The verb and its URL must share a line — keep them together.
#
# Known limits (documented, all fail toward FAIL where feasible):
#   * functions defined in ANOTHER file (fixture.sh, a system lib) are not
#     resolved — `req -d` where req is defined elsewhere evades flag-arg
#     checks (a literal verb word still flags via the bareword rule).
#     Deeper call graphs in general are out of scope.
#   * verbs assembled at runtime evade: string-built method names
#     (`globalThis["fet"+"ch"]`), computed member access, Object.assign/
#     Reflect/spread PAYLOAD mutation, `createRequire`-renamed require,
#     Function()-constructed code bodies (new Function itself flags), and
#     shell-side verb assembly — `SUB=delete; kubectl $SUB pod foo`,
#     `for v in delete apply; do kubectl $v …`, `c='kubectl delete'; $c`
#     is caught only because the bare `$c` dispatch flags, not because the
#     verb is resolved — plus base64'd or otherwise encoded command blobs
#     and code fetched at runtime that was never a sibling file. That is
#     what fixture review and code review are for.
#   * Reflect.apply/.call/.bind is gated only when its first argument is
#     fetch/send-ish — reflective dispatch of any other callee evades.
#   * wrapper-prefix resolution covers the documented tools (sudo/env/
#     command/builtin/exec/nice/time/nohup/setsid/stdbuf/xargs/timeout/
#     watch/flock/doas/pkexec/runuser/ionice/taskset/chrt/strace/ltrace/
#     unshare/nsenter/chroot/setpriv + control guards); sandboxers with
#     their own option DSLs — bwrap, firejail, capsh — and the
#     `env -S/--split-string` string-splitting form are NOT resolved and
#     evade the first-word gates only — segment-wide gates (curl/
#     kubectl/cluster tools/interpreters) still match inside them.
#     A `-c` that belongs to the command WRAPPED under flock
#     (`flock /l tool -c cfg`) is audited as flock's command string and
#     may flag conservatively.
#   * remote-execution and local-file-write channels are outside the
#     audited surface: ssh/scp/rsync remote strings and `git apply`/
#     `patch` targets are not resolved — but gated tool names inside a
#     remote string still flag via the segment-wide raw gates
#     (`ssh host 'kubectl delete pod x'` FAILs). Cloud/cluster CLIs
#     (gcloud/az/aws/kubeadm) and read-only tail/UIs (stern, k9s) are
#     likewise unbounded surfaces left to code review; scp/rsync still
#     flag when fed by xargs.
#   * unenumerated wrappers and channels: systemd-run runs its argument
#     as a unit (wrapper-resolution misses it), `sudo -s`/`-i` and bare
#     `su`/`sg`/`runuser` spawn interactive shells (largely nonfunctional
#     in a hermetic probe anyway), `at -f file`/`batch` read a program
#     from a file rather than stdin, and `kubectl proxy`/`port-forward`
#     open in-cluster channels — not mutations per se (a tunnel plus a
#     client is a two-hop path, like exec, left to code review).
#   * stdin-program inline siblings: `mysql -e`/`psql -c` run a literal
#     command argument rather than stdin — outside the gate added for
#     `<<`/pipe feeds.
#   * `kubectl ctx|ns|krew` flag whenever they lead the subcommand —
#     `kubectl ns` (a read when run bare) flags conservatively along
#     with the kubeconfig-writing forms.
#   * regex literals are only bounded-lexed in decomment_js: '//' and
#     '/*' preceded by '\' or '[' are treated as regex syntax, so a
#     division-adjacent comment like `arr[/*c*/0]` leaks its comment
#     text into the scanned line (fails toward FAIL). A '/*' that
#     still opens and never closes — e.g. `/[a/*]/` — flags the file
#     at the opener line as unaudited (fail closed, not silently
#     unscanned).
#   * heredoc detection misses `<< EOF` with a space before the
#     delimiter and a `<<EOF` glued inside single-token quotes —
#     the body is then scanned as commands and verb-looking prose
#     flags (fails toward FAIL).
#   * alias binding is one level deep (`const f = fetch`); alias-of-alias
#     chains and destructuring-renamed destructures are not resolved.
#   * a bare extensionless command name (`mutate` via PATH) is
#     indistinguishable from a system tool — invoked files are gated on
#     the ./ / ../ / /abs path forms.
#   * fetch() of an inline call expression `fetch(mk())` is flagged only
#     when the argument is a call result via an identifier; generic
#     `.connect(` calls (socket.io-style) are not flagged — an import of
#     socket.io is.
#   * nc/ncat unconditionally flag: use curl or a checked probe for
#     reachability so the traffic stays in the audited surface.
#   * a string literal that reproduces a full call-site pattern
#     (echo "curl -X DELETE x") still flags — word such messages differently.
#   * task-runner flags are unconditional (any make/npm/npx segment) —
#     a runner whose target file happens to be absent is not special-cased.
#   * dynamic code loads beyond the gated literal forms: import("data:…")
#     and import(<nonliteral>) specifiers, `new window.Worker`/
#     `new self.Worker` (qualified Worker forms — nonfunctional under the
#     node probes anyway), and setTimeout/setInterval on a NONLITERAL
#     first argument (a computed or aliased code string evades; only the
#     string-literal form is gated).
#   * the .mjs whole-word eval gate masks string/template interiors
#     wholesale, so a live eval inside a `${…}` interpolation of a
#     template literal — `${eval(code)}` — is invisible to it (accepted
#     residual: smask does not lex interpolation depth).
#
# Leg contract (see scripts/real-cluster-check.sh header):
#   exit 0 PASS · 2 SKIP (probe dir absent — nothing to audit) · 1 FAIL —
#   every violation printed as file:line for triage.
#
# Standalone:
#   ./scripts/probes/verb-inventory.sh
#   CLUSTERPILOT_PROBE_DIR=/path/to/probes ./scripts/probes/verb-inventory.sh
set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PROBE_DIR="${CLUSTERPILOT_PROBE_DIR:-$ROOT_DIR/scripts/probes}"
SELF="verb-inventory.sh"

if [[ ! -d "$PROBE_DIR" ]]; then
  echo "verb-inventory: SKIP — probe dir absent: $PROBE_DIR" >&2
  exit 2
fi
if ! command -v awk >/dev/null 2>&1; then
  echo "verb-inventory: SKIP — awk not on PATH" >&2
  exit 2
fi

cell() { printf '%-30s %-5s %s\n' "$1" "$2" "$3"; }

# ---------------------------------------------------------------------------
# The scanner. One awk invocation per file; emits
#   V|<file>:<line>|<reason>   per violation
#   E|<file>:<line>|<reason>   per sanctioned-exemption note
# ---------------------------------------------------------------------------
IFS= read -r -d '' AWK_PROG <<'AWK_EOF' || true
# Comment strippers — quote-aware so '#'/'//' inside literals survive.
# Shell: '#' starts a comment at BOL or after unquoted whitespace.
function decomment_sh(s,   i,c,n,out) {
  n = length(s); out = ""
  for (i = 1; i <= n; i++) {
    c = substr(s, i, 1)
    if (QT == "" && c == "#" && (i == 1 || substr(s, i-1, 1) ~ /[ \t]/)) break
    if (QT != "" && c == "\\") { out = out substr(s, i, 2); i++; continue }
    if (QT == "" && (c == "\"" || c == "'")) QT = c
    else if (c == QT) QT = ""
    out = out c
  }
  QT = ""
  return out
}
# JS: '//' to EOL, '/* ... */' blocks (INBLOCK persists across lines),
# quote/template-literal tracking; '#' also stripped (shebang, shell-ish).
# Regex literals are not fully lexed, but the two most common comment-shaped
# sequences inside them are guarded: '//' or '/*' immediately preceded by
# '\' or '[' is regex syntax (/\/*/, /[/*]/, /\.replace(/\/*$/,…)), not a
# comment opener. A '/*' that still opens and never closes is flagged at
# END — the file tail would otherwise be silently unaudited (fail closed).
function decomment_js(s,   i,c,two,n,out,e,pc) {
  n = length(s); out = ""; i = 1
  while (i <= n) {
    c = substr(s, i, 1); two = substr(s, i, 2)
    if (INBLOCK) {
      e = index(substr(s, i), "*/")
      if (e == 0) return out
      i += e + 1; INBLOCK = 0; continue
    }
    pc = (i > 1 ? substr(s, i - 1, 1) : "")
    if (QT == "" && two == "//" && pc != "\\" && pc != "[") break
    if (QT == "" && two == "/*") {
      if (pc == "\\" || pc == "[") { out = out two; i += 2; continue }
      INBLOCK = 1; INBLOCK_LINE = NR; i += 2; continue
    }
    if (QT == "" && c == "#" && (i == 1 || substr(s, i-1, 1) ~ /[ \t]/)) break
    if (QT != "" && c == "\\") { out = out substr(s, i, 2); i += 2; continue }
    if (QT == "" && (c == "\"" || c == "'" || c == "`")) QT = c
    else if (c == QT) QT = ""
    out = out c
    i++
  }
  QT = ""
  return out
}

# Blank the interior of quoted spans that contain whitespace (prose strings),
# preserving length. Word-level checks run on this masked line; single-token
# quotes stay visible (a quoted verb is still a verb argument).
function wmask(s,   i,c,n,out,q,j,inner,k) {
  n = length(s); out = s; i = 1
  while (i <= n) {
    c = substr(s, i, 1)
    if (c == "\"" || c == "'") {
      q = c; inner = ""; j = i + 1
      while (j <= n) {
        c = substr(s, j, 1)
        if (c == "\\" && j < n) { inner = inner substr(s, j, 2); j += 2; continue }
        if (c == q) break
        inner = inner c; j++
      }
      if (inner ~ /[ \t]/)
        for (k = i + 1; k < j && k <= n; k++)
          out = substr(out, 1, k - 1) " " substr(out, k + 1)
      i = j + 1; continue
    }
    i++
  }
  return out
}

# Blank the interior of EVERY "…"/'…'/`…` quoted span, preserving length —
# for gates whose word must not be seen inside string/template literals at
# all (the .mjs whole-word eval gate: "eval complete" is prose, not a call
# site; eval("…") still flags because the eval( text sits outside quotes).
function smask(s,   i,c,n,out,q,j,k) {
  n = length(s); out = s; i = 1
  while (i <= n) {
    c = substr(s, i, 1)
    if (c == "\"" || c == "'" || c == "`") {
      q = c; j = i + 1
      while (j <= n) {
        c = substr(s, j, 1)
        if (c == "\\" && j < n) { j += 2; continue }
        if (c == q) break
        j++
      }
      for (k = i + 1; k < j && k <= n; k++)
        out = substr(out, 1, k - 1) " " substr(out, k + 1)
      i = j + 1; continue
    }
    i++
  }
  return out
}

# Return the quote char left open at the end of s ("" when balanced).
# Same quote/escape rules as decomment_sh — used to join multi-line quoted
# strings into one logical line so the interior masks out instead of
# leaking verb-looking prose into the next physical line.
function open_quote(s,   i,c,q,n) {
  n = length(s); q = ""
  for (i = 1; i <= n; i++) {
    c = substr(s, i, 1)
    if (q == "\"" && c == "\\") { i++; continue }
    if (q == "" && (c == "\"" || c == "'")) q = c
    else if (c == q) q = ""
  }
  return q
}

# First non-flag token of an argument string — the positional a wrapper or
# interpreter treats as its target. "" when the args are only flags
# (`sh -s`, `| sh` — i.e. a stdin program, not a file).
function first_positional(rest,   nT,T,j) {
  nT = split(rest, T, /[ \t]+/)
  for (j = 1; j <= nT; j++)
    if (T[j] != "" && T[j] !~ /^-/) return T[j]
  return ""
}

# Collapse shell quote-pair concatenation for token-level matching — the
# same obfuscation class as backslash de-escaping:
#   '' / ""   -> dropped entirely            (kubectl""  -> kubectl)
#   'u' / "u" -> quotes dropped, text kept   (k'u'bectl  -> kubectl)
#   'a b'     -> whitespace span — quotes dropped when the span is part of
#                a WORD (abuts non-space on either side: kube'ctl del'ete),
#                kept verbatim when it stands alone (a prose string or an
#                -c/eval literal — first_word_unquoted still sees them)
# mview=1 — the input is already whitespace-masked: a word-adjacent
# whitespace span is by definition a fully-blanked prose interior, i.e.
# PART of the token (`X="…"$V"…"` is one word) — drop it entirely so the
# token glues shut instead of leaving bare spaces that fake a `VAR= cmd`
# empty-assignment boundary for effective-callee resolution.
function collapse_q(s, mview,   out,i,c,n,q,j,inner,prev,nxt) {
  n = length(s); out = ""; i = 1
  while (i <= n) {
    c = substr(s, i, 1)
    if (c == "\"" || c == "'") {
      q = c; inner = ""; j = i + 1
      while (j <= n) {
        c = substr(s, j, 1)
        if (q == "\"" && c == "\\" && j < n) { inner = inner substr(s, j, 2); j += 2; continue }
        if (c == q) break
        inner = inner c; j++
      }
      if (j > n) { out = out substr(s, i); break }          # unclosed — keep rest
      if (inner == "") { i = j + 1; continue }              # '' / "" — drop
      if (inner ~ /[ \t]/) {
        prev = (i > 1 ? substr(s, i - 1, 1) : " ")
        nxt = (j < n ? substr(s, j + 1, 1) : " ")
        if (prev ~ /[^ \t]/ || nxt ~ /[^ \t]/) {            # word-adjacent span
          if (mview) { i = j + 1; continue }                # masked interior — glue
          out = out inner; i = j + 1; continue
        }
        out = out substr(s, i, j - i + 1); i = j + 1; continue
      }
      out = out inner; i = j + 1; continue                  # 'tok' -> tok
    }
    out = out c; i++
  }
  return out
}

# Unquote-concatenate the FIRST shell word of str — adjacent quoted spans
# and bare characters form one word ("kube""ctl delete" is the single word
# `kubectl delete`). Returns the resolved word; "" when str is blank. Used
# to audit eval / sh -c interiors exactly as the shell would read them.
function first_word_unquoted(str,   i,c,q,n,out) {
  sub(/^[ \t]+/, "", str)
  n = length(str); out = ""; i = 1
  while (i <= n) {
    c = substr(str, i, 1)
    if (c == " " || c == "\t") break
    if (c == "\"" || c == "'") {
      q = c; i++
      while (i <= n && substr(str, i, 1) != q) {
        if (q == "\"" && substr(str, i, 1) == "\\" && i < n) { out = out substr(str, i + 1, 1); i += 2; continue }
        out = out substr(str, i, 1); i++
      }
      i++; continue
    }
    if (c == "\\" && i < n) { out = out substr(str, i + 1, 1); i += 2; continue }
    out = out c; i++
  }
  return out
}

# Split a line into command segments at | ; & > separators that survive the
# mask (i.e. sit outside prose strings). Fills rsegs/msegs (raw/masked views
# of the same spans) and seps (the separator char that PRECEDED each
# segment — "" for the first, so a `>`-headed span is known to be a
# redirect target, not a command); returns the count.
function split_segments(raw, masked, rsegs, msegs, seps,   i,n,c,start,ns) {
  n = length(raw); start = 1; ns = 0
  for (i = 1; i <= n; i++) {
    c = substr(masked, i, 1)
    if (c == "|" || c == ";" || c == "&" || c == ">") {
      if (i > start) {
        ns++
        rsegs[ns] = substr(raw, start, i - start)
        msegs[ns] = substr(masked, start, i - start)
        seps[ns] = (ns == 1 ? "" : substr(raw, start - 1, 1))
      }
      start = i + 1
    }
  }
  if (start <= n) {
    ns++
    rsegs[ns] = substr(raw, start)
    msegs[ns] = substr(masked, start)
    seps[ns] = (ns == 1 ? "" : substr(raw, start - 1, 1))
  }
  return ns
}

# A single-`<` input redirect feeds the command's stdin from a file —
# `mysql db < dump.sql` is the same unaudited-program channel as
# `mysql db <<EOF` or `gen | mysql`. Runs on the MASKED segment (prose
# strings already blanked) with arithmetic $(())/(()) spans, $(…)
# substitution interiors, and […]/[[…]] test brackets blanked first —
# their `<` is a comparison, not a redirect. `<<`/`<<<` heredoc and
# herestring forms are the sibling arm's job; a GLUED `<(` is an argv
# process substitution and `<=`/`<&` fd-duplication are not stdin file
# feeds — but `<` + whitespace + `<(`/`$(` is a redirect OF the
# substitution's output, a real feed (`mysql < <(zcat dump.gz)`).
# Glued forms count (`mysql<f` ≡ `mysql < f`).
function has_input_redirect(m,   s) {
  s = m
  gsub(/\$\(\([^()]*\)\)/, " ", s)   # $(( a < b )) arithmetic
  gsub(/\(\([^()]*\)\)/, " ", s)     # (( a < b )) arithmetic command
  # a `<` whose redirect TARGET is a substitution still feeds stdin —
  # `cmd < <(gen)` (the idiomatic compressed-restore feed, `<` redirect of
  # process-subst output) and `cmd < $(gen)` (computed path). Check before
  # the $(…) interior blanking hides them; the glued `<(x)` argv form is
  # excluded below, only when the `(` immediately follows `<`.
  if (s ~ /(^|[^<])<[ \t]*<[ \t]*\(/ || s ~ /(^|[^<])<[ \t]*\$\(/) return 1
  gsub(/\$\([^()]*\)/, " ", s)       # $(…) substitution interiors
  gsub(/\[\[[^]]*\]\]/, " ", s)      # [[ a < b ]] extended test
  gsub(/\[[^]]*\]/, " ", s)          # [ a \< b ] test brackets
  return s ~ /(^|[^<])(<[^ \t<=(\t&]|<[ \t]+[^ \t<&])/
}

# Consume wrapper option tokens at the head of t (the text after a wrapper
# name). argflags = short-opt letters that take a SEPARATE argument when
# they end a bundle (-u root, -n 5); longargs = |-list of long options
# taking a separate argument; pospat = regex a wrapper-owned positional
# must match and poscount = how many to consume (timeout's duration,
# flock's lockfile, taskset's mask, chrt's priority, chroot's newroot) —
# a positional that does not match is treated as the command itself,
# which fails toward FAIL when the wrapper misuse hides a gated word.
# `--` ends option parsing. env/sudo/exec may also carry VAR=val
# prefixes before the command.
function eat_opts(t, tool,   argflags,longargs,pospat,poscount,tok) {
  argflags = ""; longargs = ""; pospat = ""; poscount = 0
  if (tool == "sudo")   { argflags = "CDRTUghprtu";  longargs = "user|group|host|prompt|chdir|role|type|timeout|close-from|command-timeout|askpass|login-class|other-user" }
  if (tool == "env")    { argflags = "uCS";          longargs = "unset|chdir|split-string|argv0" }
  if (tool == "nice")   { argflags = "n";            longargs = "adjustment" }
  if (tool == "time")   { argflags = "fo";           longargs = "format|output" }
  if (tool == "stdbuf") { argflags = "ioe";          longargs = "input|output|error" }
  if (tool == "exec")   { argflags = "a" }
  if (tool == "xargs")  { argflags = "aIiLnPsdEeJRS"; longargs = "arg-file|replace|max-lines|max-args|max-procs|max-chars|delimiter|eof|process-slot-var" }
  if (tool == "timeout") { argflags = "ks";          longargs = "kill-after|signal"; pospat = "^[0-9]+(\\.[0-9]+)?[smhd]?$"; poscount = 1 }
  if (tool == "watch")  { argflags = "n";            longargs = "interval" }
  if (tool == "flock")  { argflags = "wE";           longargs = "timeout|conflict-exit-code|wait"; poscount = 1 }
  if (tool == "doas")   { argflags = "uC";           longargs = "user|config" }
  if (tool == "pkexec") { argflags = "u";            longargs = "user" }
  if (tool == "runuser") { argflags = "ugs";         longargs = "user|group|shell" }
  if (tool == "ionice") { argflags = "cnp";          longargs = "class|classdata|pid" }
  if (tool == "taskset") { argflags = "cp";          longargs = "cpu-list|pid"; pospat = "^[0-9a-fA-Fx]+([-:,][0-9a-fA-Fx]*)*$"; poscount = 1 }
  if (tool == "chrt")   { argflags = "p";            longargs = "pid"; pospat = "^[0-9]+$"; poscount = 1 }
  if (tool == "strace") { argflags = "abeEoOpsSuUX"; longargs = "attach|output|env|user|string-limit|sort-by|columns|trace|exclude|inject|fault|status|trace-path|decode-fds|decode-pids|watch|summary" }
  if (tool == "ltrace") { argflags = "aADeFLnopsuxX"; longargs = "output|library|filter|debug|align|indent|username|pid|dlopen|config" }
  if (tool == "unshare") { argflags = "SG";          longargs = "setuid|setgid|propagation|setperm|mount-proc" }
  if (tool == "nsenter") { argflags = "tSG";         longargs = "target|setuid|setgid" }
  if (tool == "chroot") { argflags = "";             longargs = "userspec|groups"; poscount = 1 }
  if (tool == "setpriv") { argflags = "d";           longargs = "reuid|regid|euid|egid|groups|securebits|selinux-label|apparmor-profile|bounds|inh-caps|ambient-caps|pdeathsig" }
  for (;;) {
    sub(/^[ \t]+/, "", t)
    if (t == "") return ""
    if (t ~ /^--([ \t]|$)/) { sub(/^--[ \t]*/, "", t); return t }
    if (t !~ /^-/) {
      if ((tool == "env" || tool == "sudo" || tool == "exec") &&
          match(t, /^[A-Za-z_][A-Za-z0-9_]*=([^ \t"']+|"[^"]*"|'[^']*')*[ \t]+/)) {
        t = substr(t, RSTART + RLENGTH); continue
      }
      if (poscount > 0) {
        match(t, /^[^ \t]+/); tok = substr(t, RSTART, RLENGTH)
        if (pospat == "" || tok ~ pospat) { t = substr(t, RLENGTH + 1); poscount--; continue }
      }
      return t
    }
    match(t, /^[^ \t]+/); tok = substr(t, 1, RLENGTH); t = substr(t, RLENGTH + 1)
    if (tool == "xargs" && (tok ~ /^--replace/ || tok ~ /^-[A-Za-z0-9]*[iIJ]/)) E_XREP = 1
    if (tok ~ /^--[A-Za-z][A-Za-z-]*=/) continue
    if (tok ~ /^--[A-Za-z]/ && longargs != "" && substr(tok, 3) ~ "^(" longargs ")$") {
      sub(/^[ \t]+/, "", t); match(t, /^[^ \t]+/); if (RSTART > 0) t = substr(t, RLENGTH + 1)
      continue
    }
    if (tok ~ /^-[A-Za-z0-9]+$/ && index(argflags, substr(tok, length(tok), 1)) > 0) {
      sub(/^[ \t]+/, "", t); match(t, /^[^ \t]+/); if (RSTART > 0) t = substr(t, RLENGTH + 1)
    }
  }
}

# Effective-callee resolution — the word actually executed after stripping
# env-prefix assignments, control-word guards (!, if, while, …) and known
# wrapper prefixes (sudo/env/command/builtin/exec/nice/time/nohup/setsid/
# stdbuf/xargs plus timeout/watch/flock/doas/pkexec/runuser/ionice/taskset/
# chrt/strace/ltrace/unshare/nsenter/chroot/setpriv). Command words are
# tokenized at shell metacharacters too — glued `mysql<<EOF`, `bash<<EOF`,
# `mysql<f` resolve to mysql/bash, and a leading `[n]<`/`[n]>` redirect is
# consumed with its target so `< f cmd` resolves cmd like `cmd < f` does.
# A word followed by `)` or `()` — a one-line case arm `pat) cmd ;;` or a
# one-line function def `name() { cmd; }` — resolves through the
# pattern/name token to the body command (only when a command word
# follows: the `)` of `(cmd)` is a closer, not an arm delimiter).
# First-word gates
# (task runners, exec'd paths, variable dispatch, httpie, source) run on
# E_CMD so `sudo make`, `env ./mutate`, `timeout 5 make` or `xargs -n1 k`
# cannot slip past them the way they slip past a first-word check.
# Out via globals:
#   E_CMD  — the effective callee word; "-opt" when resolution stopped at a
#            wrapper option (command -v is a query, not an execution);
#            "$(subst)" when command position is a $(…)/backtick
#            substitution — it runs whatever the substitution emits
#   E_OFF  — segment offset of the text after E_CMD (the mask preserves
#            positions, so raw and masked views share it)
#   E_VIA  — wrappers consumed, space-separated ("sudo xargs ")
#   E_XREP — an xargs -i/-I/-J/--replace was seen (stdin feeds argument
#            SLOTS, not argv — `xargs -I{} curl {}` stays clean while
#            `xargs -n1 kubectl` flags: its subcommand rides stdin)
function effcmd(seg,   t,w) {
  E_CMD = ""; E_OFF = 1; E_VIA = ""; E_XREP = 0
  t = seg
  sub(/^[ \t]+/, "", t)
  if (t ~ /^\$\(/ || t ~ /^`/) { E_CMD = "$(subst)"; return E_CMD }
  sub(/^[!({]+/, "", t)
  while (match(t, /^[A-Za-z_][A-Za-z0-9_]*=([^ \t"']+|"[^"]*"|'[^']*')*[ \t]+/))
    t = substr(t, RSTART + RLENGTH)
  for (;;) {
    sub(/^[ \t]+/, "", t)
    sub(/^[!({]+/, "", t)
    if (t == "") { E_CMD = ""; return "" }
    if (!match(t, /^[^ \t<>&|;(){}]+/)) {
      # shell metacharacter at word position — a redirect operator; the
      # command word sits after its target (`< f cmd` is `cmd < f`
      # rotated). Consume the operator and its target so the effective
      # callee still resolves; a lone trailing metachar leaves "".
      sub(/^[<>&|;(){}]+(&[0-9-]+)?[ \t]*[^ \t<>&|;(){}]*/, "", t)
      continue
    }
    w = substr(t, 1, RLENGTH); t = substr(t, RLENGTH + 1)
    if (t ~ /^[ \t]*\(\)[ \t]*\{?[ \t]*[^ \t<>&|;){}]/) {
      # `name() {` / `name ()` — a one-line function definition; the name
      # is not the command. Consume the `()` and keep resolving into the
      # body (the `{` opener is stripped at loop top when it survives).
      sub(/^[ \t]*\(\)[ \t]*\{?[ \t]*/, "", t); continue
    }
    if (t ~ /^[ \t]*\)[ \t]*[^ \t<>&|;)]/) {
      # `pat)` — a one-line case arm (pat|pat) cmd ;; — `)` delimits the
      # pattern list, not the command; keep resolving when a command word
      # follows. A `)` followed by a metachar or EOL is a closer (the `)`
      # of `(cmd)` whose `(` was stripped at loop top), so the word just
      # taken stands as the command in that case.
      sub(/^[ \t]*\)+[ \t]*/, "", t); continue
    }
    if (w ~ /^[0-9]+$/ && t ~ /^[<>]/) {
      # [n]< / [n]> fd redirect glued to the word — consume it and its
      # target so the command word after it still resolves
      sub(/^[<>]+(&[0-9-]+)?[ \t]*[^ \t<>&|;(){}]*/, "", t)
      continue
    }
    if (w ~ /^(if|elif|while|until|then|else|do|!)$/) { E_VIA = E_VIA w " "; continue }
    if (w ~ /^\$\(/ || w ~ /^`/) { E_CMD = "$(subst)"; return E_CMD }
    if (w == "command" || w == "builtin") {
      E_VIA = E_VIA w " "
      sub(/^[ \t]+/, "", t)
      if (t ~ /^--([ \t]|$)/) { sub(/^--[ \t]*/, "", t); continue }
      if (t ~ /^-/) { E_CMD = "-opt"; return E_CMD }   # -v/-V/-p — a query
      continue
    }
    if (w ~ /^(sudo|env|nice|time|nohup|setsid|stdbuf|exec|xargs|timeout|watch|flock|doas|pkexec|runuser|ionice|taskset|chrt|strace|ltrace|unshare|nsenter|chroot|setpriv)$/) {
      E_VIA = E_VIA w " "
      t = eat_opts(t, w)
      continue
    }
    E_CMD = w
    E_OFF = length(seg) - length(t) + 1
    return w
  }
}

# First kubectl subcommand — global options may precede it, so consume
# leading option tokens (including the argument of known arg-taking
# flags: -n/--context/--kubeconfig/-o/…) and return the tail starting at
# the first non-option word. Applied twice for `kubectl auth` — once to
# resolve `auth` itself, once to resolve auth's own subcommand.
function kubectl_sub(t,   ktok,kf) {
  for (;;) {
    sub(/^[ \t]+/, "", t)
    if (t == "") return ""
    match(t, /^[^ \t]+/); ktok = substr(t, RSTART, RLENGTH)
    if (ktok !~ /^-/) break
    t = substr(t, RLENGTH + 1)
    if (ktok ~ /^--?[A-Za-z]/ && ktok !~ /=/) {
      kf = ktok; gsub(/^--?/, "", kf)
      if (kf ~ /^(n|s|o|l|f|v|namespace|context|kubeconfig|cluster|user|server|token|as|as-group|output|selector|field-selector|filename|request-timeout|certificate-authority|client-certificate|client-key|insecure-skip-tls-verify|v|verbosity)$/) {
        sub(/^[ \t]+/, "", t); match(t, /^[^ \t]+/)
        if (RSTART > 0) t = substr(t, RLENGTH + 1)
      }
    }
  }
  return t
}

# First whole mutating-subcommand token in `tail` from a |-separated list
# ("" when none) — kubectl-sibling tools share this shape.
function gated_word(tail, list,   m) {
  if (match(tail, "(^|[ \t;])(" list ")([ \t;]|$)")) {
    m = substr(tail, RSTART, RLENGTH)
    gsub(/^[ \t;]+|[ \t;]+$/, "", m)
    return m
  }
  return ""
}

# Brace-depth at the start of each logical line — used to tell a function
# body (where a $-parameterized -X method is audited at the enclosing
# call sites) from top level (where nothing audits it).
function compute_fdepth(   i,d,mm,bb,o,c) {
  d = 0
  for (i = 1; i <= N; i++) {
    FD[i] = d
    mm = wmask(L[i])
    gsub(/\$\{[^}]*\}/, " ", mm)              # ${VAR} expansions aren't blocks
    bb = mm
    o = gsub(/\{/, "", bb); c = gsub(/\}/, "", bb)
    d += o - c
    if (d < 0) d = 0
  }
}

function file_exists(p,   r) {
  r = (getline _ < p)
  close(p)
  return r >= 0
}

function addv(i, verb, reason,   k) {
  k = i SUBSEP verb
  if (k in SEEN) return
  SEEN[k] = 1
  if (verb == "POST" && L[i] ~ CONNECT) {
    printf "E|%s:%d|%s\n", FILE, LINEOF[i], reason " — connect POST (sanctioned)"
    return
  }
  printf "V|%s:%d|%s\n", FILE, LINEOF[i], reason
}

# Consume one -X/--request flag at the head of `rest`: the flag token may
# itself be quoted and the verb a separate quoted word ("-X" "DELETE").
# M_VERB out: the verb, "$" for a $-parameterized method (a pass-through —
# audited at the enclosing function's call sites), or "?" for any other
# non-literal (xargs {}, substitutions — unauditable). M_REST: the rest.
function take_method_flag(rest,   m,tail) {
  if (!match(rest, /["']?(-X|--request)["']?[ \t=]*/)) { M_REST = rest; M_VERB = ""; return 0 }
  tail = substr(rest, RSTART + RLENGTH)
  if (match(tail, /^["']?[A-Za-z]+/)) {
    m = substr(tail, RSTART, RLENGTH); sub(/^["']/, "", m)
    M_VERB = toupper(m)
  } else if (tail ~ /^["']?\$/)
    M_VERB = "$"
  else
    M_VERB = "?"
  M_REST = tail
  return 1
}

# Mutating curl-style flags / HTTP verbs / kubectl subcommands handed to an
# unaudited callee (a local function or a variable-dispatched command) reach
# whatever it wraps — flag the call site.
function flag_callee_args(i, callee, args, margs, fd,   rest,m,v,arg1,arg2,larg,kv) {
  if (args ~ /(^|[^A-Za-z0-9_])(-d|--data|-F|--form|-T|--upload-file)/ &&
      args !~ /(^|[^A-Za-z0-9_])(-G|--get)([ \t"']|$)/)
    addv(i, "POST", "data/upload flag passed to " callee " — unaudited command")
  rest = args
  while (take_method_flag(rest)) {
    if (M_VERB == "?")
      addv(i, "SCRIPT", "non-literal -X/--request passed to " callee " — not statically auditable")
    else if (M_VERB == "$") {
      if (fd == 0)
        addv(i, "SCRIPT", "$-parameterized -X/--request passed to " callee " at top level — not statically auditable")
    }
    else if (M_VERB != "GET")
      addv(i, M_VERB, "-X/--request " M_VERB " passed to " callee " — unaudited command")
    rest = M_REST
  }
  sub(/^[ \t]+/, "", margs)
  arg1 = margs; sub(/[ \t].*$/, "", arg1)
  arg2 = margs; sub(/^[^ \t]+[ \t]+/, "", arg2); sub(/[ \t].*$/, "", arg2)
  gsub(/^["']+|["']+$/, "", arg1); gsub(/^["']+|["']+$/, "", arg2)
  larg = tolower(arg1)
  if (larg ~ /^(post|put|patch|delete|head|options|trace|connect)$/)
    addv(i, toupper(larg), "HTTP verb '" toupper(larg) "' passed to " callee " — unaudited command")
  # a mutating kubectl subcommand can sit anywhere in the arg list — global
  # flags (-n/--context/--kubeconfig/-o) routinely precede the subcommand
  if (match(margs, /(^|[ \t"';])exec([ \t"';]|$)/)) {
    addv(i, "KUBECTL", "'exec' passed to " callee " — unaudited command")
  } else if (match(margs, /(^|[ \t"';])(delete|apply|patch|create|replace|scale|autoscale|annotate|label|drain|cordon|uncordon|taint|edit|expose|run|attach|cp|debug|evict|set)([ \t"';]|$)/)) {
    kv = substr(margs, RSTART, RLENGTH)
    gsub(/^[ \t"';]+|[ \t"';]+$/, "", kv)
    addv(i, "KUBECTL", "mutating subcommand '" kv "' passed to " callee " — unaudited command")
  } else if (margs ~ /(^|[ \t"';])rollout[ \t"']+(undo|restart|pause|resume)([ \t"';]|$)/) {
    addv(i, "KUBECTL", "mutating 'rollout …' passed to " callee " — unaudited command")
  }
}

# A script argument — the first positional after the tool name — must
# resolve to a scanned *.sh/*.mjs sibling in the audited probe dir. A
# positional with any other (or no) extension is unaudited code: `bash
# mutate`, `sh ./lib.txt`, `node helper.js` all flag.
function audit_script_arg(i, tool, rest,   p,base) {
  p = first_positional(rest)
  gsub(/^["']+|["']+$/, "", p)
  if (p == "") return
  if (p !~ /\.(sh|mjs)$/) {
    addv(i, "SCRIPT", "'" tool "' runs '" p "' — outside the audited *.sh/*.mjs surface")
    return
  }
  if (p ~ /^(\/|~|\.\.)/ || (p ~ /^\$/ && p !~ /^\$\(dirname/)) {
    addv(i, "SCRIPT", "'" tool "' runs '" p "' — outside the audited probe dir")
    return
  }
  base = p; sub(/.*\//, "", base)
  if (!file_exists(PROBEDIR "/" base))
    addv(i, "SCRIPT", "'" tool "' runs '" p "' — script not in the audited probe dir")
}

# Split the logical line into command segments and run the gate battery on
# each — first on the raw segment, then again on its quote-collapsed form
# when it differs (kubectl"" / dele''te / k'u'bectl token splits).
function scan_sh(i, s,   masked,nseg,rsegs,msegs,seps,si,nseg2,nmseg2,sd,bb,o,c) {
  masked = wmask(s)
  nseg = split_segments(s, masked, rsegs, msegs, seps)
  sd = FD[i]
  for (si = 1; si <= nseg; si++) {
    bb = msegs[si]; gsub(/\$\{[^}]*\}/, " ", bb)
    o = gsub(/\{/, "", bb); c = gsub(/\}/, "", bb)
    sd += o - c; if (sd < 0) sd = 0
    do_seg(i, rsegs[si], msegs[si], seps[si], sd)
    nseg2 = collapse_q(rsegs[si], 0); nmseg2 = collapse_q(msegs[si], 1)
    if (nseg2 != rsegs[si] || nmseg2 != msegs[si])
      do_seg(i, nseg2, nmseg2, seps[si], sd)
  }
}

function do_seg(i, seg, mseg, sep, fd,   ec,ecq,eoff,evia,xrep,rest,m,v,tail,kv,fname,mt,off,args,ma,p,tool,sp,spb,base,nrm,segx,cr,kt,kw) {
    ec = effcmd(mseg); eoff = E_OFF; evia = E_VIA; xrep = E_XREP
    ecq = ec; gsub(/^["']+|["']+$/, "", ecq)

    # curl — any explicit non-GET method, -I/--head (HEAD), body flags.
    # -X/--request: the flag token may be split-quoted from its verb
    # ("-X" "DELETE"); a $-parameterized method is audited at the enclosing
    # function's call sites; any other non-literal (-X {} via xargs) is
    # unauditable. -I tokens belonging to `xargs` (xargs -I {} curl …) are
    # not curl flags — the -X {} substitution flags instead. A $-method
    # inside a function is audited at its call sites; at top level nothing
    # audits it.
    if (seg ~ /(^|[^A-Za-z0-9_.-])curl([ \t;<]|$)/) {
      rest = seg
      while (take_method_flag(rest)) {
        if (M_VERB == "?")
          addv(i, "SCRIPT", "curl -X/--request has a non-literal method — not statically auditable")
        else if (M_VERB == "$") {
          if (fd == 0)
            addv(i, "SCRIPT", "curl -X/--request has a $-parameterized method at top level — not statically auditable")
        }
        else if (M_VERB != "GET")
          addv(i, M_VERB, "curl -X/--request " M_VERB " — non-GET request")
        rest = M_REST
      }
      segx = seg; gsub(/xargs[ \t]+(-[A-Za-z0-9]+[ \t]+)*/, "xargs ", segx)
      if (segx ~ /(^|[ \t"'])-[A-Za-z]*I[A-Za-z]*([ \t"']|$)/ ||
          segx ~ /(^|[^A-Za-z0-9_])--head([ \t"']|$)/)
        addv(i, "HEAD", "curl -I/--head sends a non-GET (HEAD) request")
      if (seg ~ /(^|[^A-Za-z0-9_])(-d|--data|-F|--form|-T|--upload-file)/ &&
          seg !~ /(^|[^A-Za-z0-9_])(-G|--get)([ \t"']|$)/)
        addv(i, "POST", "curl data/upload flag implies a non-GET request")
    }

    # wget — --method <non-GET>, non-literal --method, --post/--body flags
    if (seg ~ /(^|[^A-Za-z0-9_.-])wget([ \t<]|$)/) {
      if (match(seg, /--method[ \t=]*["']?[A-Za-z]+/)) {
        m = substr(seg, RSTART, RLENGTH)
        match(m, /[A-Za-z]+$/)
        v = toupper(substr(m, RSTART, RLENGTH))
        if (v != "GET")
          addv(i, v, "wget --method " v " — non-GET request")
      } else if (seg ~ /--method[ \t=]/) {
        addv(i, "SCRIPT", "wget --method has a non-literal verb — not auditable")
      }
      if (seg ~ /(^|[^A-Za-z0-9_])--(post|body)-(data|file)([ \t=]|$)/)
        addv(i, "POST", "wget --post/--body flag implies a non-GET request")
    }

    # httpie — http/https command whose first argument is a non-GET verb
    # (resolved through wrappers: `sudo http delete` still flags)
    if (ecq == "http" || ecq == "https") {
      mt = substr(mseg, eoff)
      sub(/^[ \t]+/, "", mt); sub(/[ \t].*$/, "", mt)
      gsub(/^["']+|["']+$/, "", mt)
      if (tolower(mt) ~ /^(post|put|patch|delete|head|options|trace|connect)$/)
        addv(i, toupper(mt), "httpie '" toupper(mt) "' — non-GET request")
    }

    # kubectl — mutating subcommands; `exec … -- true` is ConOps §4 sanctioned.
    # `<` bounds the tool name so kubectl<<EOF resolves at all
    if (match(seg, /(^|[^A-Za-z0-9_.-])kubectl([ \t<]|$)/)) {
      tail = substr(seg, RSTART + RLENGTH)
      # first subcommand word after any global options — `kubectl get ns`
      # reads stay clean; `auth` resolves ITS second word below
      kt = kubectl_sub(tail)
      kw = kt; sub(/[ \t].*$/, "", kw)
      if (kw == "auth") {
        # `kubectl auth` — can-i/whoami are reads (the can-i verb ARGUMENT
        # is audited, never run, so it must not reach the word-anywhere
        # mutating match); reconcile applies RBAC changes; anything else
        # is an unaudited auth subcommand
        kt = kubectl_sub(substr(kt, length(kw) + 1))
        kw = kt; sub(/[ \t].*$/, "", kw)
        if (kw == "reconcile")
          addv(i, "KUBECTL", "kubectl auth reconcile applies RBAC changes — mutates cluster state")
        else if (kw != "" && kw != "can-i" && kw != "whoami")
          addv(i, "KUBECTL", "kubectl auth " kw " — unaudited auth subcommand — outside the audited surface")
      } else if (tail ~ /(^|[ \t;])exec([ \t;]|$)/) {
        if (tail !~ /--[ \t]+["']?(env[ \t]+([A-Za-z_][A-Za-z0-9_]*=[^ \t"']+[ \t]+)*)?["']?(\/(usr\/)?bin\/)?true["']?([ \t]|$)/)
          addv(i, "KUBECTL", "kubectl exec runs in-cluster — only 'exec … -- [env …] true' is sanctioned")
      } else if (match(tail, /(^|[ \t;])(delete|apply|patch|create|replace|scale|autoscale|annotate|label|drain|cordon|uncordon|taint|edit|expose|run|attach|cp|debug|evict|set)([ \t;]|$)/)) {
        kv = substr(tail, RSTART, RLENGTH)
        gsub(/^[ \t;]+|[ \t;]+$/, "", kv)
        addv(i, "KUBECTL", "kubectl " kv " mutates cluster state")
      } else if (tail ~ /(^|[ \t;])rollout[ \t]+(undo|restart|pause|resume)([ \t;]|$)/) {
        addv(i, "KUBECTL", "kubectl rollout undo/restart/pause/resume mutates cluster state")
      } else if (tail ~ /(^|[ \t;])config[ \t]+(use-context|set-context|set-cluster|set-credentials|delete-context|delete-cluster|delete-user|rename-context|set)([ \t;]|$)/) {
        addv(i, "KUBECTL", "kubectl config <mutating-subcommand> writes kubeconfig — outside the audited surface")
      } else if (kw == "ctx" || kw == "ns" || kw == "krew") {
        # krew-plugin subcommands ctx/ns/krew write kubeconfig or fetch and
        # run plugin code — gated as the FIRST subcommand word (kw above)
        addv(i, "KUBECTL", "kubectl " kw " — krew-plugin subcommand writes kubeconfig / runs plugin code — outside the audited surface")
      }
    }

    # kubectl's siblings — cluster-mutating CLIs with no auditable surface
    # at all: helm/oc/kustomize/argocd/flux/tilt/skaffold/terraform flag on
    # their mutating subcommands (subcommand may sit anywhere in the tail —
    # global flags precede it); read-only invocations (helm list, oc get,
    # terraform plan, kustomize build) stay clean. `oc exec`/`oc rsh` keep
    # the kubectl `… -- [env …] true` exemption.
    if (match(seg, /(^|[^A-Za-z0-9_.-])(helm|oc|kustomize|argocd|flux|tilt|skaffold|terraform|velero|eksctl)([ \t<]|$)/)) {
      tool = substr(seg, RSTART, RLENGTH); gsub(/[^A-Za-z]/, "", tool)
      tail = substr(seg, RSTART + RLENGTH)
      if (tool == "oc") {
        if (tail ~ /(^|[ \t;])(exec|rsh)([ \t;]|$)/) {
          if (tail !~ /--[ \t]+["']?(env[ \t]+([A-Za-z_][A-Za-z0-9_]*=[^ \t"']+[ \t]+)*)?["']?(\/(usr\/)?bin\/)?true["']?([ \t]|$)/)
            addv(i, "OC", "oc exec/rsh runs in-cluster — only '… -- [env …] true' is sanctioned")
        } else if ((kv = gated_word(tail, "delete|apply|patch|create|replace|scale|autoscale|annotate|label|drain|cordon|uncordon|taint|edit|expose|run|attach|cp|debug|evict|set|adm|cancel-build|import-image|login|logout|new-app|new-build|new-project|observe|policy|project|registry|secrets|start-build|tag")) != "") {
          addv(i, "OC", "oc " kv " mutates cluster or config state — outside the audited surface")
        } else if (tail ~ /(^|[ \t;])rollout[ \t]+(undo|restart|pause|resume)([ \t;]|$)/) {
          addv(i, "OC", "oc rollout undo/restart/pause/resume mutates cluster state")
        }
      } else if (tool == "helm" && (kv = gated_word(tail, "delete|uninstall|install|upgrade|rollback|create|package|push|pull|repo|plugin|dependency|dep|registry|test")) != "") {
        addv(i, "HELM", "helm " kv " mutates cluster or tool state — outside the audited surface")
      } else if (tool == "kustomize" && (kv = gated_word(tail, "edit|create|cfg|fn|localize")) != "") {
        addv(i, "KUSTOMIZE", "kustomize " kv " writes outside the audited surface")
      } else if (tool == "argocd" && (kv = gated_word(tail, "delete|create|sync|apply|patch|set|unset|add|rm|remove|rollback|terminate|invoke|run|login|logout|relogin|admin|update|edit|actions|allow|deny|override")) != "") {
        addv(i, "ARGOCD", "argocd " kv " mutates cluster or tool state — outside the audited surface")
      } else if (tool == "flux" && (kv = gated_word(tail, "bootstrap|create|delete|install|uninstall|reconcile|resume|suspend|push|pull|upgrade")) != "") {
        addv(i, "FLUX", "flux " kv " mutates cluster or tool state — outside the audited surface")
      } else if (tool == "tilt" && (kv = gated_word(tail, "up|down|ci|args|disable|enable|patch|trigger|create|delete|apply|install|uninstall|update|edit|set|docker|api|exec")) != "") {
        addv(i, "TILT", "tilt " kv " mutates cluster or tool state — outside the audited surface")
      } else if (tool == "skaffold" && (kv = gated_word(tail, "dev|run|debug|deploy|delete|apply|exec|init|fix|render|build|clean|config")) != "") {
        addv(i, "SKAFFOLD", "skaffold " kv " mutates cluster or tool state — outside the audited surface")
      } else if (tool == "terraform" && (kv = gated_word(tail, "apply|destroy|import|init|workspace|state|taint|untaint|force-unlock|fmt|test|login|logout|get|console")) != "") {
        addv(i, "TERRAFORM", "terraform " kv " mutates infrastructure or tool state — outside the audited surface")
      } else if (tool == "velero" && (kv = gated_word(tail, "delete|create|restore|install|uninstall|snapshot")) != "") {
        addv(i, "VELERO", "velero " kv " mutates cluster or tool state — outside the audited surface")
      } else if (tool == "eksctl" && (kv = gated_word(tail, "create|delete|scale|drain|upgrade|set|unset|update|utils")) != "") {
        addv(i, "EKSCTL", "eksctl " kv " mutates cluster or tool state — outside the audited surface")
      }
    }

    # interpreters — inline code, stdin programs, or scripts outside the
    # audited set are unaudited; the same code belongs in a scanned file.
    # `<` bounds the tool name so python<<EOF / python<f resolve at all
    if (match(seg, /(^|[^A-Za-z0-9_.-])(node|nodejs|deno|bun|python[0-9.]*|ruby|perl|php)([ \t<]|$)/)) {
      tool = substr(seg, RSTART, RLENGTH); gsub(/[^A-Za-z0-9.]/, "", tool)
      rest = substr(seg, RSTART + RLENGTH)
      if (seg ~ /(^|[ \t])(-e|--eval|-E|-c|-r|-p|-print)([ \t=]|$)/ ||
          seg ~ /[ \t]eval[ \t]/ || seg ~ /<<-?[ \t]*[A-Za-z_"']/ ||
          rest ~ /^[ \t]*[0-9]*</)
        addv(i, "SCRIPT", "'" tool "' runs unaudited inline/stdin code — put it in an audited *.mjs/*.sh file")
      else
        audit_script_arg(i, tool, rest)
    }
    # sh-family — matched on the MASKED segment so quoted prose mentioning
    # "sh" does not flag. `| sh`, `| sh -s`, `| sudo sh` are stdin programs;
    # `-c "literal"` is audited by recursively scanning the quoted interior
    # (a wrapped mutation inside it is otherwise invisible to the mask);
    # `-c` on a computed string flags outright.
    # `<` bounds the tool name so sh<<EOF / bash<script resolve at all
    if (match(mseg, /(^|[^A-Za-z0-9_.-])(sh|bash|zsh|dash)([ \t<]|$)/)) {
      tool = substr(mseg, RSTART, RLENGTH); gsub(/[^A-Za-z0-9_.\/-]/, "", tool)
      rest = substr(seg, RSTART + RLENGTH)
      if (rest ~ /(-c|command)[ \t]+["']?[$`(]/) {
        addv(i, "SCRIPT", "'" tool " -c' on a computed string — not statically auditable")
      } else if (match(rest, /(^|[ \t])(-c|--command)([ \t]|$)/)) {
        cr = substr(rest, RSTART + RLENGTH); sub(/^[ \t]+/, "", cr)
        if (cr ~ /^["']/) {
          p = first_word_unquoted(cr)
          if (p != "" && DEPTH < 6) { DEPTH++; scan_sh(i, p); DEPTH-- }
        } else if (cr != "") {
          # unquoted program word — a partially-quoted one is unquoted-
          # concatenated and scanned for a named verb, but it still flags:
          # `sh -c oneword` runs a program outside the audited surface
          if (index(cr, "\"") > 0 || index(cr, "'") > 0) {
            p = first_word_unquoted(cr)
            if (p != "" && DEPTH < 6) { DEPTH++; scan_sh(i, p); DEPTH-- }
          }
          addv(i, "SCRIPT", "'" tool " -c' on an unquoted program word — not statically auditable")
        }
      } else if (seg ~ /<<-?[ \t]*[A-Za-z_"']/ ||
                 rest ~ /^[ \t]*[0-9]*</) {
        addv(i, "SCRIPT", "'" tool "' runs a stdin script — not statically auditable")
      } else if (first_positional(rest) == "" ||
                 rest ~ /(^|[ \t])-s([ \t]|$)/) {
        addv(i, "SCRIPT", "'" tool "' runs a stdin script — not statically auditable")
      } else {
        audit_script_arg(i, tool, rest)
      }
    }

    # privilege/lock wrappers that take a command STRING — su/sg/runuser/
    # flock -c '…' — the string is a nested program: audit a quoted literal
    # exactly like `sh -c`, flag a computed or unquoted program word. The
    # tool name and -c are matched on the MASKED segment so prose strings
    # mentioning "su -c" do not flag; the interior is read from the raw one.
    if (match(mseg, /(^|[^A-Za-z0-9_.-])(su|sg|runuser|flock)[ \t]+/)) {
      rest = substr(seg, RSTART + RLENGTH); mt = substr(mseg, RSTART + RLENGTH)
      if (mt ~ /(-c|--command|--session-command)[ \t]+["']?[$`(]/) {
        addv(i, "SCRIPT", "wrapper -c on a computed string — not statically auditable")
      } else if (match(mt, /(^|[ \t])(-c|--command|--session-command)([ \t]|$)/)) {
        cr = substr(rest, RSTART + RLENGTH); sub(/^[ \t]+/, "", cr)
        if (cr ~ /^["']/) {
          p = first_word_unquoted(cr)
          if (p != "" && DEPTH < 6) { DEPTH++; scan_sh(i, p); DEPTH-- }
        } else if (cr != "") {
          if (index(cr, "\"") > 0 || index(cr, "'") > 0) {
            p = first_word_unquoted(cr)
            if (p != "" && DEPTH < 6) { DEPTH++; scan_sh(i, p); DEPTH-- }
          }
          addv(i, "SCRIPT", "wrapper -c on an unquoted program word — not statically auditable")
        }
      }
    }

    # stdin programs beyond the interpreters — ssh runs the body on a
    # remote shell, at/batch queue it, crontab installs it, mysql/psql &c
    # execute it as SQL. Gated as the segment's EFFECTIVE command (sudo
    # mysql <<EOF resolves to mysql) fed by heredoc, by a `<` file
    # redirect (`mysql db < dump.sql` is the idiomatic SQL feed), or by
    # pipe — `cmd | ssh host` is the same channel as `ssh host <<EOF`.
    # Glued `cmd<<EOF`/`cmd<f` tokens resolve too (effcmd tokenizes at
    # shell metacharacters). A `||`-headed use (`x || ssh host`) flags
    # conservatively like `|| sh` does.
    if (ecq ~ /^(ssh|at|batch|crontab|mysql|mariadb|psql|sqlite3|mongo|mongosh|redis-cli)$/ &&
        (sep == "|" || seg ~ /<<-?[ \t]*[A-Za-z_"']/ || has_input_redirect(mseg)))
      addv(i, "SCRIPT", "'" ecq "' runs a stdin program — not statically auditable")

    # raw channels — no auditable verb surface at all
    if (seg ~ /(^|[^A-Za-z0-9_.-])(nc|ncat|socat|telnet)[ \t]/ ||
        seg ~ /(^|[^A-Za-z0-9_.-])openssl[ \t]+s_client/)
      addv(i, "RAW", "raw socket client — not statically auditable")
    if (seg ~ /\/dev\/(tcp|udp)\//)
      addv(i, "RAW", "/dev/tcp|/dev/udp channel — not statically auditable")
    if (seg ~ /(^|[ \t])eval[ \t]+["']?[$`(]/) {
      addv(i, "SCRIPT", "eval on a computed string — not statically auditable")
    } else if (match(seg, /(^|[ \t])eval[ \t]+/)) {
      cr = substr(seg, RSTART + RLENGTH); sub(/^[ \t]+/, "", cr)
      if (cr ~ /^["']/) {
        # eval on a quoted literal — audit the whole unquoted word (adjacent
        # spans concatenate: eval "kube""ctl …" is `kubectl …` inside)
        p = first_word_unquoted(cr)
        if (p != "" && DEPTH < 6) { DEPTH++; scan_sh(i, p); DEPTH-- }
      } else if (cr != "") {
        if (index(cr, "\"") > 0 || index(cr, "'") > 0) {
          p = first_word_unquoted(cr)
          if (p != "" && DEPTH < 6) { DEPTH++; scan_sh(i, p); DEPTH-- }
        }
        addv(i, "SCRIPT", "eval on an unquoted program word — not statically auditable")
      }
    }
    if ((ecq == "." || ecq == "source") &&
        match(seg, /(^|[^A-Za-z0-9_.-])(source|\.)[ \t]+["']?[^ \t"']+/)) {
      sp = substr(seg, RSTART, RLENGTH)
      sub(/^.*(source|\.)[ \t]+/, "", sp); sub(/[ \t].*$/, "", sp)
      spb = sp; gsub(/^["']+|["']+$/, "", spb); sub(/.*\//, "", spb)
      if (sp ~ /^["']?\$\(dirname/) {
        # $(dirname …)-rooted — probe-dir relative by construction UNLESS a
        # `..` in the literal tail walks out of the audit root
        if (seg ~ /\.\./)
          addv(i, "SCRIPT", "sources '" sp "' — '..' escapes the audited probe dir")
        else if (seg ~ /\.(js|cjs|py|rb|pl|php|ts|txt|conf|json|ya?ml|toml|ini|env|data|bin|blob)(["' \t]|$)/)
          addv(i, "SCRIPT", "sources '" sp "' — outside the audited *.sh/*.mjs surface")
      }
      else if (spb != "" && spb !~ /\.(sh|mjs)$/)
        addv(i, "SCRIPT", "sources '" sp "' — outside the audited *.sh/*.mjs surface")
      else if (sp ~ /^["']?(\/|~|\.\.)/ || sp ~ /^["']?\$/)
        addv(i, "SCRIPT", "sources '" sp "' — outside the audited probe dir")
      else if (spb != "" && !file_exists(PROBEDIR "/" spb))
        addv(i, "SCRIPT", "sources '" sp "' — file not in the audited probe dir")
    }

    # exec'd path — `./helper`, `../x`, `/abs/tool` — stays clean only when
    # it resolves to a scanned *.sh/*.mjs sibling in the probe dir. A `>`-
    # headed segment is a redirect target, not a command (>/dev/null &c).
    if (sep != ">" && (ecq ~ /^\.{1,2}\// || ecq ~ /^\//)) {
      p = ecq; base = p; sub(/.*\//, "", base)
      if (!(base ~ /\.(sh|mjs)$/ && file_exists(PROBEDIR "/" base)))
        addv(i, "SCRIPT", "executed path '" p "' does not resolve to an audited *.sh/*.mjs sibling")
    }

    # command position is a substitution — `` `cat f` `` or `$(cat f)` run
    # whatever the file emits; nothing here can audit it
    if (ec == "$(subst)")
      addv(i, "SCRIPT", "command position is a $(…)/backtick substitution — not statically auditable")

    # task/build runners — make/npm/npx/… execute code outside the scanned
    # surface (Makefile, package.json scripts, fetched packages)
    if (ecq ~ /^(make|npm|npx|yarn|pnpm|bunx|rake|mvn|gradle|cargo|just|task|go|bundle|poetry)$/)
      addv(i, "SCRIPT", "'" ecq "' runs unaudited build/task-runner code")

    # xargs feeds argv from stdin — a wrapped local function or gated tool
    # receives unaudited arguments (-i/-I/-J/--replace substitute into the
    # literal slots, which the per-flag checks already audit)
    if (evia ~ /xargs/ && ec != "" && ec != "-opt" && ec != "$(subst)") {
      if (ecq in FUNC)
        addv(i, "SCRIPT", "xargs runs local function '" ecq "' with stdin-supplied args — not statically auditable")
      else if (!xrep && ecq ~ /^(curl|wget|http|https|kubectl|helm|oc|kustomize|argocd|flux|tilt|skaffold|terraform|velero|eksctl|sh|bash|zsh|dash|node|nodejs|deno|bun|python[0-9.]*|ruby|perl|php|eval|source|nc|ncat|socat|telnet|ssh|scp|rsync|make|npm|npx|yarn|pnpm|bunx|rake|mvn|gradle|cargo|just|task|go|bundle|poetry)$/)
        addv(i, "SCRIPT", "xargs supplies unaudited stdin args to '" ecq "' — not statically auditable")
    }

    # backslash-obfuscated tool tokens — `kube\ctl delete`, `c\url -d x` —
    # flag only when de-escaping reveals a gated tool name that was NOT
    # already present (a `\n` inside a curl argument must not flag)
    nrm = mseg; gsub(/\\/, "", nrm)
    if (nrm != mseg &&
        nrm ~ /(^|[^A-Za-z0-9_.])(kubectl|curl|wget|http|https|sh|bash|zsh|dash|node|deno|bun|python3?|ruby|perl|php|eval|source|nc|ncat|socat|telnet|make|npm|npx)([ \t;]|$)/ &&
        mseg !~ /(^|[^A-Za-z0-9_.])(kubectl|curl|wget|http|https|sh|bash|zsh|dash|node|deno|bun|python3?|ruby|perl|php|eval|source|nc|ncat|socat|telnet|make|npm|npx)([ \t;]|$)/)
      addv(i, "SCRIPT", "backslash-obfuscated command token — not statically auditable")

    # locally-defined functions and variable-dispatched commands are
    # unaudited callees — flag mutating flags/verb words at the call site
    for (fname in FUNC) {
      if (match(mseg, "(^|[ \t=!(`]|\\$\\()" fname "[ \t]+")) {
        off = RSTART + RLENGTH
        flag_callee_args(i, "function '" fname "'",
                         substr(seg, off), substr(mseg, off), fd)
      }
    }
    if (ec ~ /^"?\$\{?[A-Za-z_][A-Za-z0-9_]*\}?"?$/) {
      args = substr(seg, eoff); ma = substr(mseg, eoff)
      if (ma ~ /^[ \t]*$/)
        addv(i, "SCRIPT", "bare variable-dispatched command '" ec "' — not statically auditable")
      else
        flag_callee_args(i, "variable-dispatched '" ec "'", args, ma, fd)
    }

    # bareword verb handed to a helper — skipped when the segment command or
    # the verb's receiver is a prose/text/declaring word
    if (!(ecq in SAFE)) {
      rest = mseg
      while (match(rest, /[A-Za-z_][A-Za-z0-9_.-]*[ \t]+["']?(POST|PUT|PATCH|DELETE)([^A-Za-z0-9_]|$)/)) {
        m = substr(rest, RSTART, RLENGTH)
        kv = m; sub(/[ \t].*$/, "", kv)
        v = m; sub(/^[^ \t]+[ \t]+["']?/, "", v); sub(/[^A-Za-z0-9_].*$/, "", v)
        if (!(kv in SAFE))
          addv(i, v, "bare '" v "' argument to '" kv "'")
        rest = substr(rest, RSTART + RLENGTH)
      }
    }
}

# Collect shell function names defined anywhere in the file (name() { … } or
# `function name {`) plus `alias name=…` definitions so call sites can be
# audited against mutating args.
function collect_funcs(   i,s,nm) {
  for (i = 1; i <= N; i++) {
    s = L[i]
    while (match(s, /(^|[^A-Za-z0-9_])alias[ \t]+[A-Za-z_][A-Za-z0-9_]*=/)) {
      nm = substr(s, RSTART, RLENGTH)
      sub(/.*alias[ \t]+/, "", nm); sub(/=$/, "", nm)
      FUNC[nm] = 1
      s = substr(s, RSTART + RLENGTH)
    }
    while (match(s, /[A-Za-z_][A-Za-z0-9_]*[ \t]*\(\)[ \t]*\{/)) {
      nm = substr(s, RSTART, RLENGTH)
      sub(/[ \t]*\(\)[ \t]*\{$/, "", nm)
      sub(/^.*[^A-Za-z0-9_]/, "", nm)
      FUNC[nm] = 1
      s = substr(s, RSTART + RLENGTH)
    }
    while (match(s, /(^|[^A-Za-z0-9_])function[ \t]+[A-Za-z_][A-Za-z0-9_]*/)) {
      nm = substr(s, RSTART, RLENGTH)
      sub(/.*function[ \t]+/, "", nm)
      FUNC[nm] = 1
      s = substr(s, RSTART + RLENGTH)
    }
  }
}

# Extract the quoted scalar after the last ':' in a `key: "value"` segment.
function qval(seg,   v) {
  v = seg; sub(/^.*:[ \t]*["']/, "", v); sub(/["'].*$/, "", v)
  return v
}

# Resolve `id` used at logical line `upto` to its NEAREST preceding
# `id = {` declaration (inclusive), then audit for mutations between that
# declaration and `upto`: a non-object reassignment (`id = expr`) or a
# watched-property assignment (`id.prop = "v"` / `id['prop'] = "v"`).
# Out via globals: R_DECL, R_TEXT, R_REASSIGN, R_MUTLINE, R_MUTVAL, R_MUTRAW.
function resolve_obj(id, upto, prop,   d,esc,e,line,rest,mm) {
  esc = id; gsub(/\$/, "\\\\$", esc)
  R_DECL = 0; R_TEXT = ""; R_REASSIGN = 0; R_MUTLINE = 0; R_MUTVAL = ""; R_MUTRAW = 0
  for (d = 1; d <= upto; d++)
    if (match(L[d], "(^|[^A-Za-z0-9_$])" esc "[ \t]*=[ \t]*\\{"))
      R_DECL = d
  if (!R_DECL) return
  R_TEXT = L[R_DECL]
  for (e = 1; e <= 8 && index(R_TEXT, "}") == 0 && R_DECL + e <= N; e++)
    R_TEXT = R_TEXT " " L[R_DECL + e]
  for (d = R_DECL + 1; d <= upto; d++) {
    line = L[d]
    if (match(line, "(^|[^A-Za-z0-9_$])" esc "[ \t]*([-+*/%]|\\|\\||&&|\\?\\?)?=[^={ \t]")) { R_REASSIGN = d; continue }
    if (prop != "" &&
        match(line, "(^|[^A-Za-z0-9_$])" esc "[ \t]*(\\.[ \t]*" prop "|\\[[ \t]*[\"']" prop "[\"'][ \t]*\\])[ \t]*([-+*/%]|\\|\\||&&|\\?\\?)?=")) {
      R_MUTLINE = d; R_MUTVAL = ""; R_MUTRAW = 0
      rest = substr(line, RSTART + RLENGTH)
      if (match(rest, /^[ \t]*["'][^"']*["']/)) {
        mm = substr(rest, RSTART, RLENGTH)
        sub(/^[ \t]*["']/, "", mm); sub(/["']$/, "", mm)
        R_MUTVAL = mm
      } else
        R_MUTRAW = 1
    }
  }
}

# Flag a resolved options/payload object by its declared or mutated prop.
# prop = "method" allows only GET; prop = "type" allows subscribe/unsubscribe.
function audit_resolved(id, i, prop, what,   dval,allowed) {
  if (R_REASSIGN) {
    printf "V|%s:%d|%s '%s' reassigned — not statically auditable\n", FILE, LINEOF[R_REASSIGN], what, id
    return
  }
  if (R_MUTLINE) {
    if (R_MUTVAL == "")
      printf "V|%s:%d|%s '%s'.%s mutated — not statically auditable\n", FILE, LINEOF[R_MUTLINE], what, id, prop
    else {
      if (prop == "method")
        allowed = (toupper(R_MUTVAL) == "GET")
      else
        allowed = (R_MUTVAL == "subscribe" || R_MUTVAL == "unsubscribe")
      if (!allowed)
        printf "V|%s:%d|%s '%s' mutated to %s '%s'\n", FILE, LINEOF[R_MUTLINE], what, id, prop, R_MUTVAL
    }
    return
  }
  if (match(R_TEXT, "[\"']?" prop "[\"']?[ \t]*:[ \t]*[\"'][A-Za-z0-9_-]+[\"']")) {
    dval = qval(substr(R_TEXT, RSTART, RLENGTH))
    if (prop == "method") {
      if (toupper(dval) != "GET")
        printf "V|%s:%d|%s '%s' declared method '%s'\n", FILE, LINEOF[R_DECL], what, id, dval
    } else if (dval != "subscribe" && dval != "unsubscribe") {
      printf "V|%s:%d|%s '%s' declared with type '%s' (allowed: subscribe/unsubscribe)\n", FILE, LINEOF[R_DECL], what, id, dval
    }
  } else {
    printf "V|%s:%d|%s '%s' — declared object has no auditable '%s' literal\n", FILE, LINEOF[R_DECL], what, id, prop
  }
}

# Resolve the option-object identifier in call text `t` and audit it.
# Returns 1 when an ident resolved to a declaration, else 0.
function audit_opts(t, i, prop, what,   nid,ids,jj,id) {
  nid = split(t, ids, /[^A-Za-z0-9_$]+/)
  for (jj = 1; jj <= nid; jj++) {
    id = ids[jj]
    if (id == "" || id ~ /^[0-9]/ || (id in BUILTIN)) continue
    resolve_obj(id, i, prop)
    if (!R_DECL) continue
    audit_resolved(id, i, prop, what)
    return 1
  }
  return 0
}

# Escape an identifier for safe interpolation into a dynamic regex ($ is
# legal in JS idents).
function alias_esc(a,   e) { e = a; gsub(/\$/, "\\\\$", e); return e }

# ident = fetch / ident = obj.fetch / ident = ws.send — one level of alias
# binding so calls through the alias still enter the fetch/send call gates
# (deeper alias-of-alias chains are a documented limit).
function collect_aliases(   i,s,nm,m) {
  for (i = 1; i <= N; i++) {
    s = L[i]
    while (match(s, /(^|[^A-Za-z0-9_$])([A-Za-z_$][A-Za-z0-9_$]*)[ \t]*=[ \t]*([A-Za-z_$][A-Za-z0-9_$]*[ \t]*\.[ \t]*)?fetch([^A-Za-z0-9_$.]|$)/)) {
      m = substr(s, RSTART, RLENGTH)
      nm = m; sub(/[ \t]*=.*$/, "", nm); sub(/^[^A-Za-z0-9_$]/, "", nm)
      ALFETCH[nm] = 1
      s = substr(s, RSTART + RLENGTH)
    }
    while (match(s, /(^|[^A-Za-z0-9_$])([A-Za-z_$][A-Za-z0-9_$]*)[ \t]*=[ \t]*([A-Za-z_$][A-Za-z0-9_$]*[ \t]*\.[ \t]*)?send([^A-Za-z0-9_$.]|$)/)) {
      m = substr(s, RSTART, RLENGTH)
      nm = m; sub(/[ \t]*=.*$/, "", nm); sub(/^[^A-Za-z0-9_$]/, "", nm)
      ALSEND[nm] = 1
      s = substr(s, RSTART + RLENGTH)
    }
  }
}

function scan_mjs(i, s,   t,k,rest,seg,val,nlit,arg,esc,d,callF,callS,callR,m,mn,a) {
  # non-audited client modules — http(s) sockets, raw channels, alt clients,
  # DB/queue clients, and child_process (the .mjs sh -c: a whole un-audited
  # shell). Covers static `import "…"`/`from "…"`, `require("…")`, and the
  # dynamic `await import("…")` form.
  if (s ~ /(from[ \t]+["'`]|import[ \t]*\(?[ \t]*["'`]|require[ \t]*\(["'`])(node:)?(http|https|http2|net|tls|dgram|child_process|worker_threads|vm|undici|axios|got|node-fetch|needle|superagent|request|socket\.io|mqtt|redis|ioredis|amqplib|kafkajs|pg|mysql2?|mongodb|grpc)(["'`\/]|$)/)
    addv(i, "SCRIPT", "imports a non-audited network/db/client module — keep traffic on audited fetch()/WS")
  # child_process call sites — unaudited shell even when the import line was
  # smuggled past the module gate; dot-qualified cp.execSync/spawn( too
  # (plain .exec( stays exempt — it is RegExp.prototype.exec)
  if (s ~ /(^|[^A-Za-z0-9_$.])(execSync|execFileSync|spawnSync|execFile|exec|spawn|fork)[ \t]*\(/ ||
      s ~ /\.(execSync|execFileSync|spawnSync|execFile|spawn|fork)[ \t]*\(/)
    addv(i, "SCRIPT", "child_process-style call — unaudited shell outside the audited surface")
  # reflective dispatch on fetch/send — .call/.apply/.bind, the bracket form
  # ws["send"].call(…), and Reflect.apply/call/bind with a fetch/send-ish
  # first argument all route around the literal-call gates; so does calling
  # an alias bound via ident = fetch / ident = ws.send
  if (s ~ /(^|[^A-Za-z0-9_$])(fetch|send)[ \t]*\.[ \t]*(call|apply|bind)[ \t]*\(/ ||
      s ~ /\[["'`](fetch|send)["'`]\][ \t]*\.[ \t]*(call|apply|bind)[ \t]*\(/)
    addv(i, "SCRIPT", "reflective dispatch of fetch/send (.call/.apply/.bind) — not statically auditable")
  if (match(s, /(^|[^A-Za-z0-9_$])Reflect[ \t]*\.[ \t]*(apply|call|bind)[ \t]*\(/)) {
    m = substr(s, RSTART + RLENGTH)
    if (m ~ /^[ \t]*fetch([^A-Za-z0-9_$.]|$)/ ||
        m ~ /^[ \t]*[A-Za-z_$][A-Za-z0-9_$.]*\.[ \t]*(send|fetch)([^A-Za-z0-9_$]|$)/ ||
        m ~ /^[ \t]*[A-Za-z_$][A-Za-z0-9_$.]*[ \t]*\[[ \t]*["'`](send|fetch)["'`]/)
      addv(i, "SCRIPT", "Reflect.apply/call/bind on fetch/send — not statically auditable")
  }
  for (a in ALFETCH)
    if (s ~ "(^|[^A-Za-z0-9_$])" alias_esc(a) "[ \t]*\\.[ \t]*(call|apply|bind)[ \t]*\\(")
      addv(i, "SCRIPT", "reflective dispatch of aliased fetch — not statically auditable")
  for (a in ALSEND)
    if (s ~ "(^|[^A-Za-z0-9_$])" alias_esc(a) "[ \t]*\\.[ \t]*(call|apply|bind)[ \t]*\\(")
      addv(i, "SCRIPT", "reflective dispatch of aliased send — not statically auditable")
  # residual unaudited channels — browser beacon API and the Deno runtime
  if (s ~ /(^|[^A-Za-z0-9_$])sendBeacon[ \t]*\(/)
    addv(i, "SCRIPT", "navigator.sendBeacon — POST outside the audited fetch/WS surface")
  if (s ~ /(^|[^A-Za-z0-9_$])Deno[ \t]*\.[ \t]*(run|Command|serve|spawn|exec)/)
    addv(i, "SCRIPT", "Deno API call — outside the audited runtime surface")
  if (s ~ /(^|[^A-Za-z0-9_$])Bun[ \t]*\.[ \t]*(spawn|spawnSync|exec|run|serve|write|connect|listen|udpSocket|plugin)/)
    addv(i, "SCRIPT", "Bun API call — outside the audited runtime surface")
  if (s ~ /(^|[^A-Za-z0-9_$])(new[ \t]+)?Function[ \t]*\(/)
    addv(i, "SCRIPT", "Function(…) — runtime code construction — not statically auditable")
  # whole-word eval — smask hides string/template interiors so "eval
  # complete", 'eval', and `eval ${x}` prose do not FP while eval(…),
  # eval.call, `const e = eval`, and globalThis.eval still flag
  if (smask(s) ~ /(^|[^A-Za-z0-9_$])eval([^A-Za-z0-9_$]|$)/)
    addv(i, "SCRIPT", "eval — runtime code execution — not statically auditable")
  if (s ~ /(^|[^A-Za-z0-9_$])(setTimeout|setInterval)[ \t]*\([ \t]*["'`]/)
    addv(i, "SCRIPT", "setTimeout/setInterval on a code string — runtime code execution — not statically auditable")
  if (s ~ /(^|[^A-Za-z0-9_$])new[ \t]+Worker[ \t]*\(/)
    addv(i, "SCRIPT", "new Worker(…) — worker_threads runtime channel — not statically auditable")
  if (match(s, /(^|[^A-Za-z0-9_$])(http|https|http2|net|tls|dgram|undici)[ \t]*\.[ \t]*[A-Za-z_$]+[ \t]*\(/)) {
    m = substr(s, RSTART, RLENGTH)
    match(m, /\.[ \t]*[A-Za-z_$]+[ \t]*\($/)
    mn = m; sub(/.*\.[ \t]*/, "", mn); sub(/[ \t]*\($/, "", mn)
    if (mn != "get")
      addv(i, "SCRIPT", "non-fetch client call '." mn "(…)' — not statically auditable")
  }
  if (s ~ /(^|[^A-Za-z0-9_$])request[ \t]*\(/)
    addv(i, "SCRIPT", "request(…) call — not statically auditable")
  if (s ~ /\.(post|put|patch)[ \t]*\(/)
    addv(i, "SCRIPT", "fluent mutating call (…post/put/patch(…)) — not statically auditable")

  # call gates — bracket dispatch, optional-call `?.(`, and
  # newline-before-paren all count
  callF = (s ~ /(^|[^A-Za-z0-9_$])fetch[ \t]*(\?\.[ \t]*)?\(/ || s ~ /\[["'`]fetch["'`]\][ \t]*(\?\.[ \t]*)?\(/)
  callR = (s ~ /new[ \t]+(window\.)?Request[ \t]*\(/)
  callS = (s ~ /(^|[^A-Za-z0-9_$])\.?send[ \t]*(\?\.[ \t]*)?\(/ || s ~ /\[["'`]send["'`]\][ \t]*(\?\.[ \t]*)?\(/)
  if (i < N && L[i + 1] ~ /^[ \t]*\(/) {
    if (!callF && (s ~ /(^|[^A-Za-z0-9_$])fetch[ \t]*(\?\.[ \t]*)?$/ || s ~ /\[["'`]fetch["'`]\][ \t]*(\?\.[ \t]*)?$/)) callF = 1
    if (!callR && s ~ /new[ \t]+(window\.)?Request[ \t]*$/) callR = 1
    if (!callS && (s ~ /(^|[^A-Za-z0-9_$])\.?send[ \t]*(\?\.[ \t]*)?$/ || s ~ /\[["'`]send["'`]\][ \t]*(\?\.[ \t]*)?$/)) callS = 1
  }
  # one level of ident aliasing — const f = fetch; f(…) / s2 = ws.send; s2(…)
  for (a in ALFETCH)
    if (match(s, "(^|[^A-Za-z0-9_$])" alias_esc(a) "[ \t]*(\\?\\.[ \t]*)?\\(")) { callF = 1; break }
  for (a in ALSEND)
    if (match(s, "(^|[^A-Za-z0-9_$])" alias_esc(a) "[ \t]*(\\?\\.[ \t]*)?\\(")) { callS = 1; break }

  t = s
  for (k = 1; k <= 3 && index(t, ")") == 0 && i + k <= N; k++) t = t " " L[i + k]

  # fetch(...) and new Request(...) — literal method or resolved options
  if (callF || callR) {
    nlit = 0; rest = t
    while (match(rest, /["']?method["']?[ \t]*:[ \t]*["'][A-Za-z]+["']/)) {
      seg = substr(rest, RSTART, RLENGTH); nlit++
      val = toupper(qval(seg))
      if (val != "GET")
        addv(i, val, (callR ? "Request" : "fetch") " method '" val "' — non-GET request")
      rest = substr(rest, RSTART + RLENGTH)
    }
    if (nlit == 0 && index(t, ",") > 0) {
      if (!audit_opts(t, i, "method", (callR ? "Request options" : "fetch options")))
        printf "V|%s:%d|%s argument is not statically auditable\n", FILE, LINEOF[i], \
          (callR ? "new Request() options" : "fetch() options")
    }
    if (nlit == 0 && callF && index(t, ",") == 0) {
      # single-argument fetch — classify the argument
      arg = t; sub(/^[^(]*\(/, "", arg); sub(/\)[^)]*$/, "", arg)
      gsub(/^[ \t]+|[ \t;]+$/, "", arg)
      if (arg ~ /^["'`]/ || arg == "") {
        # literal/empty — GET
      } else if (arg ~ /^new[ \t]+(window\.)?Request/) {
        # audited at the Request site
      } else if (arg ~ /^[A-Za-z_$][A-Za-z0-9_$]*$/) {
        esc = arg; gsub(/\$/, "\\\\$", esc)
        for (d = i; d >= 1; d--) {
          if (match(L[d], "(^|[^A-Za-z0-9_$])" esc "[ \t]*=[ \t]*new[ \t]+(window\\.)?Request")) break
          if (match(L[d], "(^|[^A-Za-z0-9_$])" esc "[ \t]*=[ \t]*[A-Za-z_$][A-Za-z0-9_$.]*[ \t]*\\(")) {
            printf "V|%s:%d|fetch() argument '%s' is a call result — not statically auditable\n", FILE, LINEOF[d], arg
            break
          }
          if (match(L[d], "(^|[^A-Za-z0-9_$])" esc "[ \t]*=[^=]")) break
        }
        if (d == 0)
          printf "V|%s:%d|fetch() argument '%s' is not statically auditable\n", FILE, LINEOF[i], arg
      } else if (arg ~ /^[A-Za-z_$][A-Za-z0-9_$.]*[ \t]*\(/) {
        printf "V|%s:%d|fetch() of a call-returned value is not statically auditable\n", FILE, LINEOF[i]
      }
      # other expressions — GET
    }
  }

  # send(...) — every literal type: "<x>" must be a control type; variable
  # payloads resolve to the nearest preceding `= {` decl plus mutations
  if (callS) {
    t = s
    for (k = 1; k <= 2 && index(t, ")") == 0 && i + k <= N; k++) t = t " " L[i + k]
    nlit = 0; rest = t
    while (match(rest, /["']?type["']?[ \t]*:[ \t]*["'][A-Za-z0-9_-]+["']/)) {
      seg = substr(rest, RSTART, RLENGTH); nlit++
      val = qval(seg)
      if (val != "subscribe" && val != "unsubscribe")
        printf "V|%s:%d|WS message type '%s' (allowed: subscribe/unsubscribe)\n", FILE, LINEOF[i], val
      rest = substr(rest, RSTART + RLENGTH)
    }
    if (nlit == 0 && !audit_opts(t, i, "type", "WS send payload"))
      printf "V|%s:%d|WS send payload is not statically auditable (send {type:\"subscribe\"|\"unsubscribe\"} or a const carrying that literal)\n", FILE, LINEOF[i]
  }
}

BEGIN {
  INBLOCK = 0; QT = ""; DEPTH = 0
  CONNECT = "/api/clusters/[^/\"']+/connect([^A-Za-z0-9_/.-]|$)"
  split("ws socket send JSON stringify parse WebSocket console log error Buffer process Math Object Array String Number Boolean Promise Date RegExp Error TypeError Symbol Map Set Intl undefined null true false require module exports global fetch Response Request Headers setTimeout setInterval clearTimeout clearInterval URL addEventListener close readyState OPEN CONNECTING new await async const let var import export from return typeof instanceof void delete in of if else for while do switch case break continue try catch finally throw function class extends this super static get set yield default", bl, " ")
  for (x in bl) BUILTIN[bl[x]] = 1
  split("echo printf cat grep egrep fgrep rg sed awk gawk nawk mawk jq cut tr sort head tail wc test [ [[ case for while until if elif then do done else fi esac select local declare typeset export readonly unset set shift read source . ls cd pwd basename dirname realpath which type hash sleep true false : wait jobs bg fg kill comm diff paste join uniq tee find date uname hostname id whoami logger git mkdir rmdir touch chmod chown cp mv ln rm", safew, " ")
  for (x in safew) SAFE[safew[x]] = 1
}
{
  if (LANG == "mjs") {
    NL++; L[NL] = decomment_js($0); LINEOF[NL] = NR
  } else {
    s = decomment_sh($0); st = NR
    while (s ~ /\\[ \t]*$/ && (getline nxt) > 0) {
      sub(/\\[ \t]*$/, "", s)
      s = s " " decomment_sh(nxt)
    }
    while (open_quote(s) != "" && (getline nxt) > 0)
      s = s " " decomment_sh(nxt)
    NL++; L[NL] = s; LINEOF[NL] = st
    # heredoc bodies — stdin data, not commands. `<<`-introduced delimiters
    # are found on the MASKED line (a `<<EOF` inside a whitespace-bearing
    # prose string is masked out; a single-token quoted `"<<EOF"` is not a
    # heredoc — the `<<` sits inside quotes), then body lines are skipped
    # until each delimiter in order. Fails toward FAIL: a delimiter line
    # that never appears just skips to EOF like the shell would.
    ms = wmask(s)
    while (match(ms, /<<-?[ \t]*["']?[A-Za-z_][A-Za-z0-9_.]*/)) {
      if (RSTART > 1 && substr(ms, RSTART - 1, 1) == "<") {
        ms = substr(ms, RSTART + 1); continue   # "<<<" — a hereSTRING, not a heredoc
      }
      if (RSTART > 1 && substr(ms, RSTART - 1, 1) ~ /["']/) {
        ms = substr(ms, RSTART + 2); continue   # '"<<EOF"' — quoted token
      }
      hd = substr(ms, RSTART, RLENGTH)
      sub(/^<<-?[ \t]*["']?/, "", hd); sub(/["']$/, "", hd)
      gsub(/\./, "\\\\.", hd)
      HD[++NHD] = hd
      ms = substr(ms, RSTART + RLENGTH)
    }
    while (NHD > 0 && (getline nxt) > 0) {
      if (nxt ~ "^[ \t]*" HD[1] "[ \t]*$") {
        for (h = 1; h < NHD; h++) HD[h] = HD[h + 1]
        delete HD[NHD]; NHD--
      }
    }
  }
}
END {
  N = NL
  if (INBLOCK)
    printf "V|%s:%d|unterminated '/*' block comment — file tail not audited (regex literal? division-adjacent comment?) — not statically auditable\n", FILE, INBLOCK_LINE
  if (LANG == "sh") { collect_funcs(); compute_fdepth() }
  else              collect_aliases()
  for (i = 1; i <= N; i++) {
    if (L[i] ~ /^[ \t]*$/) continue
    if (LANG == "mjs") scan_mjs(i, L[i])
    else               scan_sh(i, L[i])
  }
}
AWK_EOF

VIOLATIONS=0; EXEMPTIONS=0; SCANNED=0
VOUT=(); EOUT=()

for f in "$PROBE_DIR"/*.sh "$PROBE_DIR"/*.mjs; do
  [[ -f "$f" ]] || continue
  base="${f##*/}"
  case "$base" in
    "$SELF" | fixture.sh | fixture-*) continue ;;
  esac
  SCANNED=$((SCANNED + 1))
  lang="${base##*.}"
  while IFS= read -r ol; do
    case "$ol" in
      V\|*) VIOLATIONS=$((VIOLATIONS + 1)); VOUT+=("${ol#V|}") ;;
      E\|*) EXEMPTIONS=$((EXEMPTIONS + 1)); EOUT+=("${ol#E|}") ;;
    esac
  done < <(awk -v FILE="$base" -v LANG="$lang" -v PROBEDIR="$PROBE_DIR" "$AWK_PROG" "$f")
done

if [[ "$VIOLATIONS" -gt 0 ]]; then
  cell "verb-inventory" "FAIL" \
    "$VIOLATIONS mutating call site(s) in $SCANNED audited file(s)"
  echo "----- violations (file:line) -----"
  for v in ${VOUT[@]+"${VOUT[@]}"}; do echo "  $v"; done
  for e in ${EOUT[@]+"${EOUT[@]}"}; do echo "  exempt: $e"; done
  echo "----- end violations -----"
  exit 1
fi

detail="$SCANNED file(s): GET + connect POST + WS subscribe/unsubscribe only"
[[ "$EXEMPTIONS" -gt 0 ]] && detail="$detail ($EXEMPTIONS connect-POST exemption)"
cell "verb-inventory" "PASS" "$detail"
exit 0
