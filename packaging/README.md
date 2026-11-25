# ClusterPilot Packaging (REQ-403.1 / ConOps D3)

One scripted release build produces a per-platform installer that bundles a
`jlink`-trimmed JRE, the ClusterPilot server jar, and the embedded UI. Launching
the installed app runs `io.github.fifty280.cluster.pilot.ClusterPilotApplication` (the same
`java -jar` behavior as today); the phase-5 wave-2 desktop launcher will swap
that entry point to also open the default browser.

## Quick start

```bash
scripts/release-build.sh            # picks the native installer type for your OS
scripts/release-build.sh pkg        # or pass a jpackage --type explicitly
```

Output lands in `server/build/dist/` as
`clusterpilot-<version>-<os>-<arch>.<ext>` — e.g.
`clusterpilot-0.0.1-SNAPSHOT-macos-arm64.dmg`.

Requires a full JDK 21+ on `JAVA_HOME` (script defaults to
`~/.sdkman/candidates/java/current`; jlink/jpackage must be present) and
Maven. A real release builds the Angular UI inline; set
`CLUSTERPILOT_SKIP_UI=true` for a server-only packaging loop.

## Platform matrix

jpackage must run on the target OS — there is no cross-compilation.
`scripts/release-matrix.sh` (REQ-403.3) enumerates the full matrix, invokes
`release-build.sh` once per target reachable on the host, smoke-checks each
produced artifact with `scripts/smoke-check.sh`, and prints a per-target
status table:

```bash
scripts/release-matrix.sh        # full enumeration; exits 0 unless a NATIVE target fails
```

| OS / arch        | `--type` default | Other native types      | Notes |
|------------------|------------------|-------------------------|-------|
| macOS arm64/x64  | `dmg`            | `pkg`, `app-image`      | Arch follows the build machine's `uname -m`; build once per arch. **Headless/CI caveat:** the dmg bundler drives Finder via `osascript` to style the window, which can block without a GUI/TCC automation grant — on headless runners, use `CLUSTERPILOT_TYPE_MACOS_ARM64=pkg scripts/release-matrix.sh` (same payload, no Finder dependency). |
| Windows x64      | `exe`            | `msi`                   | `--app-version` must be numeric `a.b.c` (script strips `-SNAPSHOT`). `.exe`/`.msi` are *installers* — they can't be launched non-interactively even on Windows, so smoke-check reports UNSUPPORTED and the cell records `built (smoke unsupported: …)`. Use `CLUSTERPILOT_TYPE_WINDOWS=app-image` for a directory artifact the smoke check CAN launch. |
| Linux x64/arm64  | `deb`            | `rpm`, `app-image`      | `rpm` requires `rpmbuild` installed. |
| Linux AppImage   | —                | (best-effort)           | Not a native jpackage type: run `--type app-image`, then `appimagetool`. If that toolchain is brittle, degrade to a `tar.gz` of the app image + launcher script (ConOps §4). |

### Per-target status semantics

Every enumerated cell ends the run with exactly one status:

| Status     | Meaning |
|------------|---------|
| `built`    | Native target: artifact produced and smoke-checked — `(smoke ok)`; `(smoke skipped)` under `CLUSTERPILOT_SKIP_SMOKE=true`; `(smoke unsupported: <reason>)` when the artifact type can't be exercised non-interactively (e.g. a Windows `.exe`/`.msi` installer — smoke-check exit 2 is mapped here, never to `failed`). |
| `skipped`  | Off-OS or off-arch target — jpackage cannot cross-compile, so the cell is a skip line, **never** a failure. |
| `degraded` | AppImage cell built the documented fallback instead of an `.AppImage` (see below). Counts as success. |
| `failed`   | A native target's build or smoke check failed — the matrix exits non-zero. |

The matrix exits `0` when no native target failed — a fully-off-OS host prints
all `skipped` and still exits `0`. Per-target jpackage type overrides:
`CLUSTERPILOT_TYPE_<TARGET>=<type>` (e.g. `CLUSTERPILOT_TYPE_MACOS_ARM64=pkg`,
`CLUSTERPILOT_TYPE_WINDOWS=msi` — or `=app-image` for a launchable directory
artifact). Build/smoke logs land in
`server/build/release-logs/<target>[-smoke].log`.

Per-cell builds are deliberately unbounded (maven + jpackage times vary
wildly by host): a wedged bundler — the headless-dmg Finder hang above — will
block the run, so on headless/CI runners prefer the `CLUSTERPILOT_TYPE_<TARGET>`
override over relying on an external kill.

### AppImage degradation rules (ConOps §4)

On Linux the `linux-appimage` cell first runs `jpackage --type app-image`.
Then:

- `appimagetool` **present** → produce
  `clusterpilot-<version>-linux-<arch>.AppImage` → status `built`.
- `appimagetool` **absent** → package the app-image directory as
  `clusterpilot-<version>-linux-<arch>-appimage.tar.gz` plus a generated
  `clusterpilot-run.sh` launcher at the archive root (execs
  `<appdir>/bin/<app>`) → status `degraded`. Consumers extract and run
  `clusterpilot-run.sh`; the artifact is still smoke-checked like any other.

### Artifact smoke check (`scripts/smoke-check.sh`)

```bash
scripts/smoke-check.sh server/build/dist/clusterpilot-<version>-<os>-<arch>.<ext>
```

Installs/extracts the artifact to a temp dir (`.dmg` via `hdiutil`, `.pkg`
via `pkgutil --expand-full`, `.tar.gz` via tar, `.deb`/`rpm` via
`dpkg-deb`/`rpm2cpio`, `.AppImage` run directly with an
`--appimage-extract-and-run` fallback), launches the packaged entry point
**with no arguments** (the DesktopLauncher resolves a free port itself),
scrapes the advertised `http://localhost:<port>`, polls `GET /api/health` to
HTTP 200 inside a bounded timeout, then SIGTERMs and asserts a clean exit
with no leaked server — the same assertions `DesktopLauncherIT` makes.
Foreign-OS artifacts (e.g. a `.deb` on macOS) report `UNSUPPORTED` (exit 2)
rather than a false failure — as do Windows `.exe`/`.msi` installers on
**every** host, since they need an interactive OS install (the matrix maps
exit 2 to `built (smoke unsupported: …)`, never `failed`). Tunables:
`CLUSTERPILOT_SMOKE_{HEALTH,ADVERT,EXIT}_TIMEOUT`, `CLUSTERPILOT_SMOKE_KEEP`.

## How it works (`server/pom.xml`, `release` profile)

Run only via `./gradlew -Prelease :server:releasePackage` — never part of the normal build.

1. `prepare-package`: a second `jar` goal writes the **thin** `clusterpilot.jar`
   (classes + embedded UI static assets) to `build/package-input/`, and
   `dependency:copy-dependencies` stages all runtime jars beside it. The Boot
   fat jar is deliberately *not* used — it is not a flat classpath; the thin
   jar + deps layout is what makes `--main-class` a working entry point.
2. `package`: `jlink` builds a trimmed runtime from a curated module list
   (`clusterpilot.release.modules`) into `build/jlink-runtime/`.
3. `package`: `jpackage` assembles the installer
   (`--runtime-image` = the trimmed JRE) into `build/dist/`.
4. `scripts/release-build.sh` renames the artifact to carry
   version + OS + arch.

### Tunables (maven properties, all `-D`-overridable)

| Property | Default | Purpose |
|---|---|---|
| `clusterpilot.release.type` | `dmg` | jpackage `--type` — the matrix drives this per OS. |
| `clusterpilot.release.main-class` | `io.github.fifty280.cluster.pilot.ClusterPilotApplication` | Packaged entry point. Wave-2 launcher handoff = override this one property. |
| `clusterpilot.release.app-version` | `${project.version}` | Installer version; numeric `a.b.c` on macOS/Windows — the script strips `-SNAPSHOT` suffixes and any leading `0.` components (macOS bundlers reject them: `0.0.1` → `1`). The artifact **filename** always carries the true project version. |
| `clusterpilot.release.modules` | curated Spring Boot list | jlink `--add-modules`. |
| `clusterpilot.release.jdk.home` | `${java.home}` | JDK supplying `jlink`/`jpackage`. |
| `clusterpilot.release.{input,runtime,dist}.dir` | `build/…` | Staging dirs. |

Bare Gradle equivalent of the script (mind `--type` and `app-version` yourself):

```bash
./gradlew -Prelease :server:releasePackage \
  -Pclusterpilot.release.type=deb -Pclusterpilot.release.app-version=0.0.1
```

## Signing & notarization — out of scope (ConOps §4)

All artifacts are **unsigned**. Hook points when signing lands:

- **macOS:** add `--mac-sign --mac-signing-key-user-name <identity>` (and
  `--mac-signing-keychain`) to the `jpackage-installer` execution, then
  notarize the produced `.dmg`/`.pkg` with `xcrun notarytool` in
  `scripts/release-build.sh` after the jpackage step.
- **Windows:** sign `clusterpilot-*.exe`/`.msi` post-build with `signtool sign`
  in the release script (or `--win-sign` is not a jpackage flag — exe/msi
  signing is a post step; also consider signing the inner launcher exe via
  `--resource-dir` packaging hooks).
- **Linux:** `debsigs`/`rpm --addsign` on the produced package; publish a
  detached `.asc` beside the artifact.
