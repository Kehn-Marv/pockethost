# Security policy

PocketHost runs other people's code on a phone and can expose it to a network, so security reports
are welcome and are handled before feature work.

## Supported versions

Only the latest release on the default branch receives fixes. PocketHost is at version 0.1.0 and
has not had an independent security review.

## Reporting a vulnerability

Please report privately. Do not open a public issue for an unfixed vulnerability.

1. Use the repository host's private vulnerability reporting ("Report a vulnerability" under the
   Security tab) if it is enabled.
2. Otherwise, contact a maintainer listed in the repository and ask for a private channel before
   sending details.

Include:

- the PocketHost version or commit, the Android version and the device model;
- which component is affected (app, `core` library, relay, embedded runtime);
- steps to reproduce, and what an attacker gains;
- whether the issue needs another app on the device, network access, physical access or root.

What to expect:

- an acknowledgement within 7 days;
- an assessment, and a fix or mitigation plan, within 30 days for confirmed issues;
- credit in the release notes if you want it.

## Scope

In scope:

- Bypassing the access token on the LAN gateway or through the relay.
- Reading or changing another project's files, secrets or environment through PocketHost itself
  (as opposed to through native code, which is a documented limitation, see below).
- Recovering secrets, database contents or keys from PocketHost's storage without the device's
  credentials.
- Request smuggling, header injection, or denial of service against the gateway or relay that is
  out of proportion to the attacker's effort.
- Weaknesses in the backup format, the tunnel protocol or the relay's device authentication.
- Secrets appearing in logs, events, notifications or backups when the user did not include them.

Out of scope, because they are documented limits of an unrooted Android app rather than bugs
(see [docs/THREAT_MODEL.md](docs/THREAT_MODEL.md)):

- A hosted project that uses native code, ctypes or another program to bypass the filesystem
  guard. All projects run under one Linux user ID; the guard is defence in depth, not a sandbox.
- Other apps on the same phone connecting to a workload's loopback port (127.0.0.1). Android does
  not restrict loopback connections between apps.
- Attacks that need root on the device, an unlocked device in the attacker's hands, or a
  compromised relay server that the user runs.
- Vulnerabilities in packages a user installs into a project with pip.

## Handling secrets in reports

Never include real access tokens, bot tokens, device tokens or backup passphrases in a report.
Rotate any token you used while testing.
