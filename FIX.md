# Open work

Items below are not implemented unless stated otherwise. Source paths identify the current behavior; confirm the code again before starting a fix.

## P0 — Encrypt local data at rest

**Status: planned. No application-level encryption is implemented.**

### Scope and threat model

Protect the app-managed offline store and assess the persistent WebView profile independently. This reduces exposure if app files are copied or read by another local user; it does not protect an unlocked app from malware or replace full-disk encryption.

Passwords must remain in the STI / Microsoft sign-in flow. Do not copy credentials or session secrets into settings, logs, cache metadata or exports. Explicit downloads in the user's Downloads folder remain user-owned files and are outside the managed-cache encryption boundary.

### Data to protect

Encrypt and authenticate:
- Cached response payloads and downloads in the app-managed store.
- The index: URLs, MIME types, timestamps, account association, content identifiers and other cache metadata.
- Temporary files, previews and migration artifacts must not leave persistent plaintext copies.

The WebView profile is separate: cookies, local storage and HTTP cache require a platform-by-platform audit and supported OS/engine protection. Do not claim the whole app is encrypted until this profile is assessed.

### Store cryptography

- Use AES-256-GCM for payloads and metadata. Compress before encryption.
- Generate random keys with platform cryptographic APIs. Use a unique 96-bit nonce per encryption under a key; store the nonce and tag with a versioned envelope.
- Authenticate the format version and record context as AAD. Reject ciphertext with an invalid tag; never serve partially decrypted data.
- Use HMAC-SHA-256 with an account-scoped key for new content identifiers. Current SHA-1 filenames only deduplicate stored bytes; they are not integrity protection.
- Keep plaintext in memory only as needed. Use atomic writes, restrictive permissions and cleanup of failed temporary files. Never log plaintext, keys, nonces with secrets, tokens or passphrases.

### Key management

| Platform | Key protection |
| --- | --- |
| Android | Android Keystore; non-exportable keys where supported |
| Windows | DPAPI, CurrentUser scope |
| Linux | Secret Service / desktop keyring; explicit Argon2id passphrase fallback for headless systems |
| iOS / macOS | Apple Keychain; device-appropriate accessibility and file protection |

No plaintext fallback is allowed. If a secure key is unavailable, stop the affected cache operation and explain the recovery path. Key loss must not silently create a new key for existing data.

### Account isolation

Current account switching demotes old entries to keep class -1; it does not isolate cache reads. Implement account-specific encryption and identifier keys, bind account identity through authenticated metadata, and prevent the active account from reading another account's entries. Provide per-account cache removal and key destruction. Document that losing a key makes its cache unrecoverable.

### Legacy migration

1. Add a versioned encrypted format and read-only support for existing raw, legacy-compressed and zstd entries.
2. Obtain the protected key before migration; leave the old cache intact if unavailable.
3. Migrate payloads individually: decode, encrypt to a temporary file, read back and authenticate, then atomically publish the new record.
4. Publish the encrypted index only after referenced payloads are verified. Make migration restartable after a crash.
5. Retain legacy data until the new index and payloads pass integrity checks; then remove plaintext payloads, indexes and temporary files.
6. On failure, retain a usable legacy cache. Never expose a partially migrated store.

### Acceptance tests

- Round-trip valid entries; reject tampered ciphertext, nonce, tag and AAD.
- Prove nonce uniqueness under each key and HMAC unlinkability across accounts.
- Verify no plaintext URLs/content or secrets remain in store files, temp files, previews, logs or exports.
- Test key-store lock/unavailability, key loss, permissions, account changes and per-account deletion.
- Interrupt migration at each stage; verify restartability, no data loss and cleanup after success.
- Run compatibility, corruption, concurrency, eviction, large-file and offline tests on all five ports.
- Benchmark crawl throughput, reads, launch time, memory and disk use. Preserve store limits and compression-before-encryption.

**Definition of done:** app-managed payloads and metadata are authenticated-encrypted; keys are protected by OS facilities or the explicit Linux fallback; account partitions are isolated; legacy migration is recoverable; WebView-profile guarantees and limitations are documented; all ports pass their relevant tests.

## P1 — Cache correctness

| Issue | Evidence in current code | Required result |
| --- | --- | --- |
| Android queue pruning classifies URLs before fetching MIME | android/app/src/main/java/ph/sti/elmscache/SiteCrawler.java, pruneQueue() uses guessMime() | Do not discard extensionless pages based on a guessed Documents MIME; filter after response classification. |
| Windows category accounting lacks Finished and Large-file mappings | windows/STIeLMSCache.Win/MainForm.cs, CacheKeyFor() | Usage, Delete/Keep and pruning must map stored entries consistently with the 16 menu toggles. |
| Account switch leaves prior content readable | Android, Windows, Linux and Apple store demote paths | Bind reads to the active account or clear old-account content before serving. |
| Cached URLs are not refreshed | Crawler skips network fetch for existing store entries | Add an age/validator policy; preserve priority traversal and avoid unnecessary requests. |

These are source-confirmed behavior gaps, not claims of device reproduction. Re-test them before closing.

## P2 — Uninstall cleanup

User data currently outlives removal of some desktop app packages. Define a per-platform uninstall policy for the offline store and WebView profile, preserve user settings only where intentional, and never run cleanup during an upgrade. Flatpak's data deletion is a user-selected uninstall option; raw binaries and ZIP installs have no uninstaller.
