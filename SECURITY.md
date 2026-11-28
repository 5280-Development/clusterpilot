# Security Policy

## Reporting a vulnerability

Please **do not** open a public issue for security reports. Use GitHub's
private vulnerability reporting ("Report a vulnerability" under the
repository's Security tab), or contact the maintainer directly.

Include: affected version/commit, reproduction steps, and the impact
(remote code execution, credential exposure, privilege escalation, etc.).

## Scope notes for reporters

ClusterPilot handles sensitive material by design — context worth knowing:

- **Local mode** binds `127.0.0.1` only, uses your filesystem kubeconfig,
  and can hold cluster credentials in memory. It intentionally exposes
  full cluster access to the local user.
- **Hosted mode** is fail-closed: it refuses to boot without
  `CLUSTERPILOT_HOSTED_MODE` plus configured OIDC/credential-store env vars,
  isolates credentials per owner, and must never echo credential material
  in API responses (several ITs assert this).
- Findings about credentials leaking into API responses, logs, browser
  storage, or across owner/session boundaries are in scope and high-value.
- The app can open local loopback listeners (port-forwards) and spawn
  subprocesses (helm); local-mode trust-boundary issues should weigh that
  this is a desktop-style app running with the user's own privileges.

## Supported versions

Security fixes are applied to `main`; there are no maintained release
branches yet.
