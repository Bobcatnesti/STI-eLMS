# Open work

Items below are required fixes or source-confirmed defects, not completed fixes. Each item states its status explicitly. Do not mark an item implemented until code changes and relevant tests are verified.

## Status vocabulary

- **Confirmed issue** — current source demonstrates the behavior or gap.
- **Required fix** — required implementation work; not yet implemented.
- **Suggested policy** — optional policy recommendation, not an implemented change.
- **Implemented** — code change exists and has passed its stated verification. No item in this file currently has this status.

## P0 — Encrypt local data at rest

**Status: confirmed security gap; required fix, not implemented.** The current store uses compression and SHA-1 content filenames, not encryption or authenticated integrity.

### Scope and threat model

Protect the app-managed offline store. Audit the persistent WebView profile separately. This reduces exposure from copied cache files or access by another local user; it does not protect an unlocked app from malware or replace full-disk encryption.

Keep passwords in the STI / Microsoft sign-in flow. Do not copy credentials or session secrets into settings, logs, cache metadata or exports. Explicit downloads in the user's Downloads folder are outside the managed-cache encryption boundary.

### Data to protect

Encrypt and authenticate:
- Cached response payloads and downloads in the app-managed store.
- The index: URLs, MIME types, timestamps, account association, content identifiers and other cache metadata.
- Persistent temporary files, previews and migration artifacts; do not leave plaintext copies.

The WebView profile is a separate security boundary. Cookies, local storage and HTTP cache need a platform-by-platform audit and supported OS/engine protection. Do not claim the whole app is encrypted until this is assessed.

### Required store cryptography

- AES-256-GCM for payloads and metadata; compress before encryption.
- Generate keys with platform cryptographic APIs. Use a unique 96-bit nonce per encryption under a key; store nonce and tag in a versioned envelope.
- Authenticate the format version and record context as AAD. Reject invalid tags; never serve partially decrypted data.
- Use HMAC-SHA-256 with an account-scoped key for content identifiers. Current SHA-1 filenames only deduplicate stored bytes; they do not provide integrity.
- Keep plaintext in memory only as needed. Use atomic writes, restrictive permissions and cleanup of failed temporary files. Never log plaintext, keys, tokens or passphrases.

### Required key management

Generate independent, random keys for each eLMS account on first cache initialization:
- A data-encryption key (DEK) for AES-GCM.
- A separate HMAC key for account-scoped content identifiers.

Protect the keys with platform facilities; never store raw keys beside cache data. Do not derive keys from an eLMS password, email, username or numeric account ID, and do not hardcode keys.

| Platform | Required protection |
| --- | --- |
| Android | Android Keystore; non-exportable keys where supported |
| Windows | DPAPI, CurrentUser scope |
| Linux | Secret Service / desktop keyring; explicit Argon2id passphrase fallback for headless systems |
| iOS / macOS | Apple Keychain; device-appropriate accessibility and file protection |

No plaintext fallback. If secure key storage is unavailable, stop the affected cache operation and explain recovery. Key loss must not silently create a replacement key for existing ciphertext; that cache is unrecoverable without its original key.

### Required account lifecycle and isolation

- Associate each authenticated eLMS identity with its own encrypted partition and independent DEK/HMAC key pair. Avoid exposing raw account identifiers in plaintext metadata; use an authenticated, privacy-preserving lookup handle.
- On logout or account switch, lock the old partition; do not delete its key or cache.
- On a later login, resolve the authenticated identity to the same protected key and partition. Reuse that account's valid cached entries; fetch only missing or policy-expired entries. User A must not recache pages already present in A's partition merely because user B logged in in between.
- Never serve one account's entries to another. Do not deduplicate or share personalized payloads across account partitions, even when URLs match.
- Provide an explicit per-account clear action. Delete that account's data and destroy its key only after confirmation. This is crypto-erasure only if all copies/wrapped keys and recoverable backups are also addressed.
- Test account switching, relogin, simultaneous sessions and identity changes. A changed or unavailable identity must not fall back to another account's partition.

Current account switching demotes old entries to keep class -1; it does not isolate cache reads. This is a source-confirmed gap, not an implemented security control.

### Required quota and freshness behavior

The current cache quota is global (default 500 MB). Separate encryption partitions alone do not prevent B's writes from evicting A's entries.

Assign a quota per eLMS account so B's cache growth does not consume A's allocation. Define a separate device-wide safety cap and deterministic cross-account eviction policy if storage must remain bounded. Make quota scope and eviction behavior visible in settings; do not silently promise that A's cache is permanent.

The crawler currently skips URLs already in the store, so cached pages can remain stale until eviction or manual clearing. Define a freshness policy (age-based revalidation and/or HTTP validators such as ETag and Last-Modified where supported). Revalidate without discarding a usable offline copy on network failure. Keep account partitions independent during refresh.

### Required legacy migration

1. Add a versioned encrypted format and read-only support for existing raw, legacy-compressed and zstd entries.
2. Obtain the protected account key before migration; leave the old cache intact if unavailable.
3. Migrate payloads individually: decode, encrypt to a temporary file, read back and authenticate, then atomically publish the new record.
4. Publish the encrypted index only after referenced payloads are verified. Make migration restartable after a crash.
5. Retain legacy data until the new index and payloads pass integrity checks; then remove plaintext payloads, indexes and temporary files.
6. On failure, retain a usable legacy cache. Never expose a partially migrated store.

### Acceptance tests

- Round-trip valid entries; reject tampered ciphertext, nonce, tag and AAD.
- Prove nonce uniqueness under each key and that account-scoped identifiers cannot correlate entries across accounts.
- Verify no plaintext URLs/content or secrets remain in store files, temp files, previews, logs or exports.
- Verify A→B→A switching restores A's partition without recaching valid A entries; B cannot read A's data.
- Verify per-account quota isolation, device-wide cap behavior, eviction and offline-safe revalidation.
- Test key-store lock/unavailability, key loss, permissions, account changes and per-account deletion.
- Interrupt migration at each stage; verify restartability, no data loss and cleanup after success.
- Run compatibility, corruption, concurrency, eviction, large-file and offline tests on all five ports.
- Benchmark crawl throughput, reads, launch time, memory and disk use. Preserve store limits and compression-before-encryption.

**Definition of done:** app-managed payloads and metadata are authenticated-encrypted; keys are protected by OS facilities or the explicit Linux fallback; account partitions are isolated and reusable across logout/login; quota and freshness semantics are defined; legacy migration is recoverable; WebView-profile guarantees and limitations are documented; all ports pass relevant tests.

## P1 — Cache correctness

| Status | Confirmed behavior / evidence | Required result |
| --- | --- | --- |
| Confirmed issue | Android queue pruning in `android/app/src/main/java/ph/sti/elmscache/SiteCrawler.java` uses `guessMime()` before fetching. | Do not discard extensionless pages based on guessed Documents MIME; filter after response classification. |
| Confirmed issue | Windows `windows/STIeLMSCache.Win/MainForm.cs`, `CacheKeyFor()`, lacks correct Finished and Large-file mappings. | Make usage, Delete/Keep and pruning map entries consistently to all 16 menu toggles. |
| Confirmed issue | Account switching in the current store demotes old entries but does not prevent reads. | Implement authenticated account partitions as specified in P0; do not treat keepClass as isolation. |
| Confirmed behavior | Crawler skips URLs already stored. | Add age/validator revalidation; preserve usable offline data on network failure and avoid unnecessary requests. |
| Confirmed behavior | The current 30-day age value affects eviction ordering; it is not a hard expiry and does not automatically delete entries after 30 days. | Add a separate, configurable per-account retention deadline that actively expires and deletes entries. |

### Required per-account retention and expiry

- Give each eLMS account its own configurable maximum cache-retention age. For example, if user B chooses **1 week**, B's cached entries must expire after 7 days; this is an example duration, not a mandated default.
- Treat retention as a hard expiry, separate from the existing age-based eviction preference and storage quota. Expired entries must be deleted even when storage is available; they must not remain indefinitely or merely wait for quota pressure.
- Calculate each entry's expiry from its last successful fetch or validation timestamp. A successful refresh/revalidation may renew that timestamp; failed requests must not extend retention.
- Enforce the policy only within the owning account's partition. Expiring B's entries must never delete or alter A's entries, and vice versa.
- Purge expired payloads, index records and associated temporary/derived cache files. Run cleanup before serving cache data when an account is unlocked, and during startup and normal cache maintenance; use supported background maintenance where available.
- If the app is closed or the OS prevents background execution at the exact deadline, physically remove expired files the next time the app can run. Once an entry is past its deadline, never serve it again after the app observes that expiry.
- Apply the retention limit even while offline. Do not preserve an expired entry indefinitely as an offline fallback; the configured maximum age takes precedence.
- When the user shortens an account's retention period, immediately mark already-over-age entries for deletion during the next cleanup pass. Show the configured retention period clearly in that account's cache settings.

**Retention acceptance tests:**
- Set B's retention to 7 days and verify B's entries expire and are deleted after 7 days, without requiring quota pressure or a manual clear.
- Verify A's entries and retention setting are unchanged when B's entries expire; repeat with accounts switched in both directions.
- Verify a successful refresh renews the entry's retention age, while failed refreshes do not.
- Verify expired entries are not served after expiry is observed, including while offline; verify cleanup runs on startup/account unlock and recovers after interrupted cleanup.
- Verify shortening a retention setting purges entries already beyond the new limit and that the existing 30-day eviction preference does not override the configured retention deadline.

These are source-confirmed behavior gaps, not claims of device reproduction. Re-test after implementation before closing.

## P2 — Uninstall cleanup

**Status: suggested policy; not implemented.**

User data currently outlives removal of some desktop app packages. Define per-platform uninstall behavior for the offline store and WebView profile. Preserve settings only where intentional; never run destructive cleanup during an upgrade. Flatpak data deletion is a user-selected uninstall option; raw binaries and ZIP installs have no uninstaller.
