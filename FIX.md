[← Back to README](README.md)

# FIX

Open work. Status: planned, no code changed. Bugs found by code reading; none reproduced. Low-priority TODOs: `grep -rn TODO`.

## 1. Clear cache on uninstall

Automatic; deletes what menu "Clear cache" deletes (offline store + web HTTP cache). Keeps login, settings, Downloads. Never on upgrade.

| Platform | Plan |
| --- | --- |
| Android, iOS | none: OS removes app data |
| Windows MSI | new `STIeLMS.exe --clear-cache` (handled in `Program.cs` before single-instance check): remove `offline-cache` + `WebView2\EBWebView\Default\Cache` under `%LOCALAPPDATA%\STI eLMS Cache`. `STIeLMS.wxs`: run it before `RemoveFiles`, impersonated, errors ignored, if `REMOVE="ALL" AND NOT UPGRADINGPRODUCTCODE`. Uninstalling user only |
| Linux `.deb` | `build-deb.sh` adds `postrm`: on `remove` only, per `getent passwd` user, `runuser` (never delete as root) `rm -rf` `~/.local/share/STIeLMSCache/{offline-cache,offline-render}` + `~/.cache/STIeLMSCache`. Misses custom XDG paths; Debian discourages touching home dirs |
| macOS | not possible: drag-to-Trash runs no code |
| Flatpak | no hook: `flatpak uninstall --delete-data ph.sti.elmscache` (also deletes login) |
| Windows ZIP, raw Linux binary | no uninstaller |

Steps:

1. Windows flag + MSI action; CI smoke test: seed files, uninstall, assert cache gone, `settings.conf` kept.
2. Linux `postrm`; CI: install `.deb`, seed, remove, assert the same.
3. Update platform docs.
4. PR (CI builds, no release) -> merge (publishes release).

## 2. Bugs

| Platform | Bug | Where | Fix |
| --- | --- | --- | --- |
| Android | Unchecking Documents can drop most queued extensionless pages | `SiteCrawler.pruneQueue` + `guessMime` | keep unknown-extension URLs queued; filter after fetch |
| Windows | Unchecking Enrolled can delete finished-course pages; unchecking Finished deletes nothing | `MainForm.CacheKeyFor` | classify by stored keep class |
| iOS | `applicationDidBecomeActive` likely never called (scene-based app) | `ReleaseUpdateChecker.swift` | observe `scenePhase` / `didBecomeActiveNotification` |

## 3. Improvement

Cached URLs are never re-downloaded, so pages go stale (seen on Android, iOS): refetch after an age limit.

## 4. Security: encrypt sensitive local data at rest

**Status: planned; repository inspection found no application-level encryption for the offline store. No code has been changed for this item.**

### 4.1 Goal and threat model

Protect STI eLMS content and authentication state stored on a device, especially if application files, backups, or a device's storage are copied or accessed by another local user. Encryption must be performed locally; do not add a backend, cloud key service, or remote dependency.

Use OS-backed account/device protection as the foundation, then application-level authenticated encryption for the app-managed offline store. This does not protect data from malware or an attacker who can access the application while it is unlocked, nor does it replace device encryption, OS updates, or account security.

### 4.2 Data inventory and policy

| Data | Sensitivity | Required handling |
| --- | --- | --- |
| STI / Microsoft passwords | Critical | Never collect or store them in the app. Continue delegating authentication to the STI / Microsoft login flow. |
| Session cookies, refresh/access tokens, other authentication material | Critical | Keep in the WebView's platform-managed session store; rely on and verify the platform's protected storage. Never copy secrets into settings, logs, cache metadata, or debug exports. |
| Offline HTML, JSON, messages, notifications, course pages, calendar and to-do content | High | Encrypt all app-managed cached payloads. |
| Course files and other app-managed cached downloads | High | Encrypt while in the application-managed cache. |
| Offline index, URL mappings, MIME types, timestamps, account association and other cache metadata | Medium–High | Encrypt and authenticate; payload-only encryption is insufficient because the index reveals browsing and course activity. |
| WebView cookies, local storage, service/HTTP cache and persistent browser profile | Critical / High | Protect using supported OS and WebView profile protections. Audit each engine's actual behavior; do not assume encrypting the offline store also protects the WebView profile. |
| Application settings (cache limit, UI preferences, toggles) | Low | No blanket encryption required. Keep secrets and account-sensitive identifiers out of settings where possible. |
| Account identifiers used for cache partitioning | Medium | Minimize and protect them with encrypted metadata or a non-reversible, keyed identifier. |
| Debug logs and exported diagnostics | Variable | Redact cookies, tokens, authorization headers, message bodies, private URLs and personal/course content. Warn before sharing diagnostics. |
| Files explicitly saved to the user's Downloads folder | Variable | Separate from the managed cache. Do not silently relocate or encrypt user-owned downloads; document that their protection depends on the destination volume and OS account. |

### 4.3 Encryption design for the app-managed offline store

Use **AES-256-GCM** (authenticated encryption) for each stored payload and encrypted metadata. Compress before encrypting:

```text
STI eLMS response
       |
       v
Compression (existing zstd / platform encoding)
       |
       v
AES-256-GCM encryption + authentication tag
       |
       v
Encrypted payload on disk
```

Reading reverses the operations: read ciphertext, verify and decrypt it, then decompress and serve the plaintext to the WebView. Never serve unauthenticated or partially decrypted content.

Requirements:

- Generate cryptographically random keys with the platform cryptographic APIs. Never hardcode a key, derive it from a username/device identifier, or store it beside the cache.
- Use a fresh, unique nonce for every encryption with a given AES-GCM key (use the standard 96-bit nonce); store the nonce and authentication tag with the ciphertext.
- Use a versioned on-disk envelope with an explicit algorithm/version, nonce, tag and ciphertext. Authenticate relevant format/version and record context as additional authenticated data (AAD).
- Do not reuse a nonce after a failed write, retry, crash or migration. Treat nonce uniqueness as a correctness requirement, not an optimization.
- Encrypt the index and any account/cache metadata that can reveal page URLs, MIME types, timestamps, identifiers or learning activity.
- Ensure temporary files, migration files, previews and crash leftovers do not leave plaintext copies behind. Use atomic writes and restrictive permissions; clean up failed temporary writes.
- Keep plaintext only in memory as long as needed. Do not write decrypted content to diagnostic logs or temporary disk files.
- On authentication-tag failure, refuse to serve the entry, report a safe diagnostic without content, and handle corruption without crashing or silently accepting modified data.
- Preserve existing compression, size limits, eviction, reference counting, concurrency guarantees and offline-serving behavior.
- Do not change the current format in a way that causes one platform to read another platform's entries incorrectly. The new format needs an explicit version and coordinated support across all five implementations.

### 4.4 Content identifiers and deduplication

The current offline stores use unkeyed SHA-1 hashes of stored bytes as payload filenames. This is a content identifier, not encryption or integrity protection.

For the encrypted format:

- Replace new payload identifiers with keyed HMAC-SHA-256 identifiers generated with a key protected by the OS. This avoids exposing a direct, reusable unkeyed content hash of cached material.
- Scope the identifier key to the account/cache partition so identifiers do not correlate content across separate accounts. Deduplication can continue within one account.
- Do not use a plain hash as a substitute for an AES-GCM authentication tag.
- Keep legacy SHA-1 entries readable only during a controlled migration; new writes must use the new identifier format.

### 4.5 Key storage by platform

| Platform | Preferred key protection | Notes |
| --- | --- | --- |
| Android | Android Keystore | Generate and retain a non-exportable AES/HMAC key where supported. Keep app data private and backup disabled. Verify behavior on the minimum supported Android version and devices without hardware-backed Keystore support. |
| Windows | DPAPI, CurrentUser scope | Protect a random data-encryption key for the current Windows user. Do not use machine-wide scope unless there is a documented requirement. Consider WebView2's own cookie/profile protection separately. |
| Linux | Secret Service / desktop keyring | Store key material in the user's unlocked keyring where available. Linux systems may be headless or lack an unlocked keyring: provide an explicit passphrase-based fallback using a well-reviewed password KDF (prefer Argon2id; otherwise a suitable supported alternative) with a random salt and stored parameters. Never silently fall back to plaintext or store the key unprotected. Document that full-disk encryption is still recommended. |
| iOS | Apple Keychain | Store the random key with an appropriate device-only accessibility class. Apply appropriate iOS file-protection attributes to app-managed files and verify background/locked-device behavior. |
| macOS | Apple Keychain | Store the random key in the user's login keychain and set appropriate file permissions. Verify behavior when the keychain is locked or unavailable. |

If a secure key cannot be obtained, do not create or overwrite encrypted data using a plaintext fallback. Show a clear error and stop the affected cache operation until the user can unlock/recover the key or choose a documented recovery path.

### 4.6 WebView profile and authentication storage

The persistent WebView profile is separate from the app-owned offline store. It holds cookies, local storage and HTTP cache, and currently persists across launches.

- Audit Android WebView, Windows WebView2, Linux WebKitGTK, iOS WKWebView and macOS WKWebView individually.
- Use supported platform/engine protections for cookies and profile data, and use OS file protection / restrictive directory permissions where available.
- Verify what is encrypted by the OS or browser engine rather than assuming all profile files are protected.
- Do not attempt to encrypt opaque WebView databases or cache files in place while the engine is running; doing so risks corruption and session loss.
- Where an engine offers no reliable application-level profile encryption, document the limitation and rely on supported full-disk / OS account encryption, or design a separately tested encrypted-volume/profile approach before claiming coverage.
- Preserve the current in-app STI / Microsoft login flow. The app must not start storing passwords itself.

### 4.7 Account isolation and key lifecycle

The current account-switch behavior demotes old cache entries instead of immediately deleting them. Encryption must make account separation real, not just an eviction priority.

- Give each account/cache partition a separate data-encryption key and keyed content-identifier key.
- Associate each cache record with its account partition using authenticated metadata. Do not trust an editable plaintext account ID in the index as the sole access control.
- On account switch, never serve the previous account's cache to the new account. Keep old data only if explicitly retained, and make it inaccessible without its original key.
- Provide an explicit action to clear one account's stored data and destroy its associated key after successful deletion/confirmation. Key destruction provides cryptographic erasure for encrypted data, including residual ciphertext that could not be securely overwritten.
- Handle logout, expired sessions, key loss, keychain reset, Windows profile changes and Linux keyring/passphrase loss without silently generating a replacement key that makes existing data appear to belong to the current account.
- Document recovery limitations: if the only key is lost, encrypted cache content is unrecoverable.

### 4.8 Backward-compatible migration

Existing releases have unencrypted offline cache files, a TSV index and persistent WebView profiles. Migration must be explicit, safe and recoverable.

1. Introduce a versioned encrypted-store format while retaining a read-only legacy reader.
2. Obtain/create the protected key before starting migration. If unavailable, leave the existing cache intact and explain why migration cannot proceed.
3. Migrate one payload at a time: read legacy bytes, validate/decompress as required, encrypt, write to a temporary destination, read back and authenticate/decrypt it, then atomically publish the encrypted entry.
4. Preserve URL mappings, MIME types, timestamps, account association, size accounting, deduplication, eviction priorities and existing cache-limit behavior.
5. Write the new encrypted index atomically only after the referenced payloads have been migrated and verified. Make migration restartable after process termination or power loss.
6. Do not delete or overwrite the legacy source until all migrated records and the new index have been verified. After successful migration, remove old plaintext payloads, old index files, temporary plaintext files and stale migration artifacts.
7. If migration fails, retain a usable legacy cache and report the failure; never leave the application pointing at a partially migrated store.
8. Add tests for interrupted migration, corrupt legacy entries, missing keys, authentication failures, account changes, duplicate content, large files, cache eviction and rollback/restart.
9. Coordinate migration behavior and format version across Android, Windows, Linux, iOS and macOS. Keep the iOS/macOS shared Swift sources byte-identical where the repository requires it.

### 4.9 Performance and compatibility constraints

- Keep encryption streaming for large files; avoid loading entire videos or documents into memory solely to encrypt them.
- Benchmark crawl throughput, cache reads, cold launch, memory use and disk usage on all platforms.
- Keep compression before encryption because ciphertext does not compress effectively.
- Preserve the existing 500 MB default cache limit and 100 MB–8 GB range unless measurements justify a separately reviewed change.
- Do not weaken authentication or nonce handling to improve speed.
- Preserve the existing cross-platform cache behavior and offline fallback limitations. Encryption must not be used to imply that Linux or Apple can intercept HTTPS requests they currently cannot intercept.

### 4.10 Debugging and privacy

- Never log plaintext content, cookies, authorization headers, tokens, encryption keys, passphrases or keychain/Keystore secrets.
- Redact sensitive URLs and account identifiers from debug output and exported logs.
- Keep debug logging disabled by default, as it is now.
- Treat exported diagnostics as user-controlled files and warn users that they may contain device or operational metadata.

### 4.11 Implementation order

| Priority | Work | Acceptance criteria |
| --- | --- | --- |
| P0 | Agree on versioned cross-platform encrypted-store specification | Envelope, AAD, nonce rules, index format, account partitioning and migration behavior documented before platform implementation |
| P0 | Implement platform key providers | Keys are protected by the OS/keyring or explicit Linux passphrase fallback; no plaintext fallback |
| P0 | Encrypt offline payloads and index | AES-256-GCM authentication verified before serving; metadata is protected |
| P0 | Account-specific keys and isolation | Switching accounts cannot expose the previous account's offline content |
| P1 | Protect WebView profiles and sessions | Each engine audited; platform protections applied where supported; limitations documented honestly |
| P1 | Legacy cache migration | Restartable, verified migration; legacy data removed only after successful verification |
| P1 | Temporary files, previews, permissions and logs | No unintended plaintext artifacts; sensitive diagnostics redacted |
| P1 | Tests and CI | Cross-platform format tests, tamper tests, migration tests, key-loss tests and platform build/test suites pass |
| P2 | Performance validation and documentation | Benchmarks show acceptable impact; platform guides and architecture docs describe exact protection boundaries |

### 4.12 Required verification before marking complete

- Test valid encrypt/decrypt round trips and ensure a one-bit ciphertext, nonce, tag or AAD change is rejected.
- Test that a new nonce is generated for every encryption under the same key.
- Inspect stored payloads and metadata to confirm they do not reveal readable page content or URLs.
- Confirm HMAC identifiers are stable within one account but unlinkable across account partitions.
- Confirm no key or passphrase appears in application files, logs, crash reports or exports.
- Test locked/unavailable key stores, missing keys, key loss and permission failures.
- Test account switching and ensure old-account cache is never served to the new account.
- Test restartable migration with forced termination at each migration stage and verify no data loss or plaintext leftovers after success.
- Run store integrity, concurrency, eviction, large-file and offline-serving tests on every supported platform.
- Update `ARCHITECTURE.md`, platform guides and maintenance documentation with the actual guarantees and remaining WebView-profile limitations.

**Definition of done:** all app-managed offline payloads and their metadata are authenticated-encrypted at rest; keys are protected by platform facilities or an explicit Linux fallback; account partitions are isolated; migration is recoverable; WebView profile limitations are documented; and all five platforms pass their relevant tests. Do not describe the whole application as fully encrypted until the WebView session/profile storage has also been audited and its protection boundary is clearly documented.

## 5. Per-account cache expiry

Hard age limit per eLMS account; needs the account partitions in 4.7.

- Each account sets its own max cache age (e.g. 1 week = delete after 7 days; example, not a default).
- Separate from the 30-day eviction order and size quota: expired entries are deleted even with free space.
- Age counts from last successful fetch/validation. Success renews it; failure does not.
- Applies only to the owning account's partition; never touches another account's.
- Purge payloads, index records and temp/derived files: before serving on account unlock, at startup, during normal maintenance; use background work where supported.
- App closed or background blocked at the deadline: delete at next run. Never serve an entry once the app sees it expired.
- Applies offline too: the age limit beats offline fallback.
- Shortening the period deletes already over-age entries at the next cleanup. Show the period in that account's cache settings.

Tests:

- B set to 7 days: B's entries deleted after 7 days without quota pressure or manual clear.
- A's entries and setting unchanged; repeat with A/B reversed.
- Successful refresh renews age; failed refresh does not.
- Expired entries not served, including offline; cleanup runs at startup/unlock and recovers after interruption.
- Shortened period purges over-age entries; 30-day eviction order does not override it.
