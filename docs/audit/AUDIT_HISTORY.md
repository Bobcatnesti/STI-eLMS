# Audit history

## Cycle 1 - first full multi-platform audit

Baseline commit: `f679862`.

Performed: static audits of Android, Windows, Apple code and documentation
by three independent agents; dynamic audits of Android (phone) and Windows
(desktop) by two more agents; Linux port finished in parallel and compiled
on an Ubuntu box.

Results:
- Dynamic: Android 11/11 PASS, Windows 11/11 PASS (see DYNAMIC_AUDIT.md).
- Static: 42 Android, 33 Windows, 24 Apple and 26 documentation findings
  (see STATIC_AUDIT.md and FINDINGS.md).
- No Critical severity findings.

Fixes landed from cycle 1: documentation corrections (root README,
workflow destinations), platform fix batches delegated to agents, and
installer packaging (deb/msi/dmg/ipa) added to CI.

Open at the end of cycle 1: the platform fix batches, the Linux
intermittent store crash, Mac-only Apple compilation, and the audit
cycle-2 re-run.
