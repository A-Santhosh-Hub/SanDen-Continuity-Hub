# SanDen — Security & Bug Fix Changelog (2026-12-07)

This changelog covers the fixes for the findings in [CODE_ANALYSIS_SECURITY_AND_BUGS.md](CODE_ANALYSIS_SECURITY_AND_BUGS.md). It contains **no new features**. The only visible additions are the screens needed to enter the now-mandatory pairing key.

- **Original sources (before the fixes):** `_backup_before_security_fixes_2026-12-07/`
- **Build status:**
  - Android: `assembleDebug`, `assembleRelease` (R8) and all 82 unit tests pass.
  - Windows: `dotnet build` succeeds with 0 warnings and 0 errors.
  - Python legacy app: compiles (`py_compile`).

---

## 1. ⚠️ Breaking change: pairing key (read first)

Before these fixes, any device on the Wi-Fi could read every chat, download every file, and push files and clipboard data. Now **every device must share the same pairing key**.

**How to pair**
1. **On the phone:** open **Settings → Security → Pairing key** and tap **Copy**. A random key is generated on first start.
2. **On the PC (WPF app):** open **Devices → Pairing key**, paste the key and click **Save**.
3. **On any other phone:** paste the same key under **Settings → Security** and tap **Use this key**.
4. **Browser companion** (`http://<phone-ip>:<port>/`): the page asks for the key once per tab.
5. **Legacy Python app:** it asks for the key on start. You can also set the `SANDEN_PASSKEY` environment variable.

**What to expect**
- **Mismatched keys:** devices simply don't connect. The PC shows a "pairing key mismatch" toast, and the phone shows it when you add a peer manually.
- **Old versions:** they can no longer talk to new versions. Update all devices together.
- **Key storage:**
  - Android: encrypted with an Android Keystore AES-GCM key.
  - Windows: DPAPI (`%LOCALAPPDATA%\SanDen\pairing_key.dat`). The old `passkey.txt` is migrated, then deleted.

### Protocol "SanDen Auth v1" (Android and Windows must stay byte-identical)

**Device-to-device requests**
```
X-SanDen-Auth: v1:{unixMs}:{nonceHex}:{hex(HMAC-SHA256(key, "SANDEN-AUTH-1\n"+METHOD+"\n"+path+"\n"+unixMs+"\n"+nonce))}
```
- `key` is the normalised key (A–Z, 0–9).
- `path` is the request path without the query string.
- The raw key is never sent between devices.
- Requests are rejected if the clock differs by more than ±10 minutes, or if a nonce is reused within 20 minutes (replay).

**Peer proof**
- `GET /api/info?challenge=<hex>` returns `proof = hex(HMAC(key, "SANDEN-PROOF-1\n"+challenge+"\n"+deviceId))`.
- A peer only receives signed requests (and our data) after a valid proof.

**Browser and legacy clients (Android server only)**
- Send the raw key in the `X-SanDen-Key` header, never in the URL.
- Or call `POST /api/auth/session` to get a 12-hour token. Send it as `X-SanDen-Token`, or as `?token=` on links, images and the WebSocket.

**Test vectors** (key `ABCDEFGHJKLMNPQR`)
| Input | Result |
|---|---|
| Auth: `GET /api/sync/pull`, ts `1700000000000`, nonce `00112233445566778899aabbccddeeff` | `c25291939081244984f772979aa3915d52ad766b0cc45912e1d927b2de410a4e` |
| Proof: challenge `0123456789abcdef0123456789abcdef`, deviceId `android_1a2b3c4d` | `7732724d931e250a8a51a40b690619cfba3b7a1936e7e5342de1a84808df3700` |

Both are checked in `PairingAuthTest.kt`. They were also verified against the C# `PairingAuth.cs`.

---

## 2. Fix status per finding

Legend:
- ✅ fixed in code
- 🟨 partly fixed or mitigated (see note)
- 📋 action outside the code (see §4)

### Android
| ID | Status | What changed (main files) |
|---|---|---|
| A-C1 | ✅ | Authentication is mandatory on every endpoint except the page shell, the minimal `/api/info` and the login. Uses `PairingAuth.kt`, `PairingKeyStore.kt` and `LanTransferHub.authenticate()`. |
| A-C2 | ✅ | The share intent accepts only `content://` URIs that are not SanDen's own provider. Refused items show a toast (`MainActivity.isAcceptableSharedUri`). |
| A-C3 | ✅ | `sanitizeFileName`, `resolveDestDirInside` and a canonical inside-vault check for import, rename, new folder, upload and blob download (`SafeFileOperations`, `PrivateImportStorage`, `DropFolderStorage`). |
| A-C4 | ✅ | Background mode is off by default, and boot start happens only if the user enabled it. "Pause" stops the server. In foreground-only mode the server stops in `onStop`. |
| A-H1 | ✅ | Peers must be private IPv4 literals. Beacon, announce and gossip URLs are checked against the real sender IP. Redirects are not followed. |
| A-H2 | ✅ | A peer is trusted only after the challenge/proof. Signed requests go only to verified `host:port`. |
| A-H3 | 🟨 | Every requester must now hold the pairing key, so only your own devices can query. Paired devices still trust each other's `requesterId` (shared-key model). |
| A-H4 | ✅ | Clipboard is applied only from authenticated peers. |
| A-H5 | ✅ | Content-Length is required and capped at 64 GB. Uploads write to `.part`, are verified for length and SHA-256, then renamed; partial files are deleted. The same applies to peer blob downloads. |
| A-H6 | ✅ | MIME types are sanitized on input and output (`PairingAuth.sanitizeMimeType`). |
| A-H7 | 📋 | Rotate the keystore. |
| A-M1 | ✅ | The `Host` header must be an IP literal or `localhost` (DNS-rebinding guard). |
| A-M2 | ✅ | 8 KB header lines, 32 KB headers in total, 15 s socket timeout, 48 concurrent clients on a bounded dispatcher, and a limit of 8 WebSocket clients. |
| A-M3 | ✅ | No lazy hashing inside request handlers. Unhashed files are hashed by a background job in small batches. |
| A-M4 | 🟨 | Commands are authenticated (HMAC), but content is still plain HTTP on the LAN. `usesCleartextTraffic` must stay on because peers are raw LAN IPs. TLS is future work. The UI now says this honestly. |
| A-M5 | ✅ | The SHA-256 is cleared when a file's size or modification time changes. Rename and move keep the hash. |
| A-M6 | ✅ | Notifications use `VISIBILITY_PRIVATE` with a neutral public version. Clipboard text is never shown. |
| A-M7 | 📋 | Remove the debug APK from `SanDen-Release`. |
| A-M8 | ✅ | R8 strips `Log.v/d/i` in release builds (`proguard-rules.pro`). |
| A-M9 | 🟨 | Misleading wording was fixed (Settings, onboarding). Encryption at rest is not implemented (it would be a feature). |
| A-L1 | ✅ | `device-transfer` now excludes `sanden_prefs.xml`. |
| A-L2 | ✅ | Migration 5→6 added. The destructive fallback is now limited to v1/v2 and to downgrades. |
| A-L3 | ✅ | Unauthenticated `/api/info` returns only id, name, type and proof. |
| A-L4 | 🟨 | `requestLegacyExternalStorage` removed. `MANAGE_EXTERNAL_STORAGE` is kept because the app needs it; it needs a Play-policy declaration. |
| A-L5 | ✅ | No key in URLs. The browser uses a short-lived session token. |
| A-L6 | ✅ | The NSD name is random and the UDP beacon no longer contains the device name. |
| A-B1 | ✅ | One `FileObserver` per directory, including folders created or moved in later (`FileObserverManager`). |
| A-B2 | ✅ | No boot start on Android 15+. `onTimeout()` stops the service cleanly. |
| A-B3 | ✅ | "Pause" calls `lanTransferHub.stop()`. |
| A-B4 | ✅ | `.part` files and delete-on-failure for URI imports, uploads and downloads. |
| A-B5 | ✅ | `companion.html` logs in, then uses the token for fetch, WebSocket and download links. `escapeHtml` also escapes quotes. |
| A-B6 | ✅ | A share is handled only when `savedInstanceState == null`, and the intent is consumed. |
| A-B7 | ✅ | Thread-safe observer collections, and an `AtomicBoolean` in the peer pruner. |
| A-B8 | ✅ | `!!` removed in `FolderBrowserScreen`, `AudioPlayerScreen` and `VideoPlayerScreen`. |
| A-B9 | ✅ | The thumbnail cache is capped at 64 MB (oldest files deleted first). |
| A-B10 | ✅ | Sample size is based on `max(width, height)`. |
| A-P1 | ✅ | Per-peer `since` cursor with paging, plus a full pull every 20th round. **This also fixes a bug:** the old `since=0` + `LIMIT 500 ASC` query never returned anything after the first 500 messages. |
| A-P2 | ✅ | ARP check about every 20 s; the 254-host sweep runs only at start, on network change and about every 10 min. |
| A-P3 | ✅ | `COUNT/SUM` query (`VaultFileDao.getVaultStats`). |
| A-P4 | ✅ | Watcher events are debounced (1.5 s) and coalesced into one rescan. `MODIFY` is replaced by `CLOSE_WRITE`. |
| A-P5 | ✅ | Rescan on `onResume` at most every 2 minutes. |
| A-P6 | ✅ | Indexes on `vault_files.sha256`, `sync_messages.fileHash`, `timestamp` and `channel` (migration 5→6). |
| A-P7 | ✅ | A `LIKE`-prefix query replaces `getAll()` in delete and folder rename. |
| A-P8 | ✅ | WebSocket broadcast runs off the request thread on a single ordered lane. |

**Additional Android bug fixed:** a quick `stop()` followed by `start()` could let the old server loop mark the new server as stopped (generation guard in `LanTransferHub.start/stop`).

### Windows
| ID | Status | What changed |
|---|---|---|
| W-C1 | ✅ | Every request except `GET /api/info` must carry a valid HMAC signature. A random key is created on first run (`PairingAuth.cs`). |
| W-C2 | ✅ | Only allow-listed file types open directly; everything else is revealed in Explorer. Mark-of-the-Web (`Zone.Identifier`, ZoneId=3) is added to received files. |
| W-H1 | ✅ | Private-IPv4 peer allow-list, sender-IP checks for UDP and announce, and no redirects. |
| W-H2 | 🟨 | Challenge/proof before trust. The PC id stays `pc_{MachineName}` so existing chat threads are not orphaned, but it can no longer be impersonated without the key. |
| W-H3 | 🟨 | Same as A-H3. |
| W-H4 | ✅ | Clipboard is applied only from authenticated peers. |
| W-H5 | 📋 | Code-sign the EXEs. |
| W-M1 | ✅ | 411/413/507 responses, `.part` file, truncation rejected, 422 on hash mismatch. |
| W-M2 | ✅ | 15 s header deadline, then a 60 s idle watchdog, and at most 48 connections. |
| W-M3 | ✅ | The hash index re-validates path, size and modification time before use, and prunes stale entries. |
| W-M4 | 🟨 | The key is protected with DPAPI. `mesh_store.json` and `hash_index.json` are still plain JSON in the user profile (encryption would be a feature). |
| W-M5 | ✅ | `ArgumentList`, absolute `adb`/`arp` paths, validated ADB serials, stderr drained, process tree killed on timeout. |
| W-M6 | ✅ | Host-header guard. |
| W-M7 | ✅ | 2 MB WebSocket message cap. |
| W-P1 | ✅ | 2 s supervisor with reduced polling while the WebSocket is open. ADB every 4th cycle, subnet sweep every 15th, announces every 5 s. Incremental sync cursor. |
| W-P2 | ✅ | Debounced persistence (1.5 s), written outside the lock. `_byUid` index. |
| W-P3 | ✅ | The UI thread uses `ResolveIndexedFile` (index only, never hashes). Scans need a size filter. |
| W-P4 | ✅ | Buffered, peek-based header reader. |
| W-P5 | ✅ | `/api/info` uses `KnownHashCount`. |
| W-P6 | — | No change needed: the thumbnail extraction already runs off the UI thread. |
| W-B1 | ✅ | `_localSentPaths` is keyed by name + size. |
| W-B2 | ✅ | Key changes apply immediately (`KeyChanged` clears verified peers and resyncs). |
| W-B3 | ✅ | `Kill(entireProcessTree: true)`. |
| (extra) | ✅ | Crash log is appended and rotated at 1 MB; `UnobservedTaskException` is handled. |

### Python legacy app (`SanDen-PC/sanden_pc.py`)
| ID | Status | What changed |
|---|---|---|
| P-C1 | ✅ | Extension allow-list; everything else is shown in Explorer. Mark-of-the-Web added. |
| P-H1 | ✅ | Incoming clipboard text is no longer written to the Windows clipboard automatically. |
| P-M1 | ✅ | Downloads use `.part` files, collision-free names and a cache by message id (not by file name). |
| (compat) | 🟨 | Sends the key in `X-SanDen-Key`, only to private LAN IPs, with no redirects. This is still a clear-text key on the LAN, so **the WPF app should replace this app** (see §4). |

---

## 3. Notes for the reviewer and builder

- **Build commands:**
  - Android: `gradlew assembleRelease` (JDK 21). Tests: `gradlew testDebugUnitTest`.
  - Windows: `dotnet build SanDen.Desktop -c Release`, or your usual publish profile.
- **Database:** the Android schema goes from v5 to v6 (indexes only). The migration is included, so existing data is kept.
- **Clocks:** device clocks must be within ±10 minutes of each other. Phones and PCs with automatic time are fine.
- **Default behaviour changes:**
  - Background mode is **off** by default (`background_hub_enabled=false`). Users who want always-on sync must enable it in Settings.
  - On Android 15+ the hub no longer starts at boot (OS restriction). It starts when the app is opened.
- **Main new or changed files:**
  - Android: `data/transfer/PairingAuth.kt`, `data/transfer/PairingKeyStore.kt`, `ui/settings/PairingKeyCard.kt`, `test/.../PairingAuthTest.kt`, `test/.../PathSafetyTest.kt`, plus the files named in §2.
  - Windows: `Services/PairingAuth.cs`, plus a "Pairing key" card in `MainWindow.xaml`.

## 4. Actions outside the code (not done by these changes)

1. **Rotate the Android signing key.** `local.properties` holds the signing password in plain text. Create a new keystore, keep the secrets in environment variables or CI secrets, and don't ship the old key.
2. **Code-sign** `SanDen.exe` and the installer (W-H5).
3. **Delete the debug APK** from `SanDen-Release/` (A-M7).
4. **Remove `SanDen-PC.exe`** (the legacy Python app) from `SanDen-Release/` and point users to the WPF app.
5. **Sync the snapshot folders** `Github/` and `GitHub-2026/` (and the zips) with these sources. They still contain the old, vulnerable code.
6. **Play Store:** declare `MANAGE_EXTERNAL_STORAGE` usage (A-L4).

## 5. Known remaining risks (by design, documented)

- **No transport encryption (A-M4):** file and chat content can be read by someone sniffing the same Wi-Fi, but they cannot inject, impersonate or download without the key. Use trusted networks.
- **Shared-key trust model (A-H3/W-H3):** every device holding the key is fully trusted. Anyone given the key can read all shared chats. Create a new key (Settings → Security → New key) if a device is lost.
- **No encryption at rest (A-M9/W-M4):** the vault and stores rely on OS sandboxing and user-profile permissions.
