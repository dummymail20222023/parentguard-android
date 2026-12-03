# ParentGuard — Consent-First Android Parental Monitoring System

ParentGuard is a dual-application Android parental monitoring platform engineered around verifiable child consent, architectural transparency, edge privacy minimization, and zero-knowledge end-to-end encryption (E2EE).

## Dual-App Architecture
1. **Device Agent (`com.parentguard.agent` — `:agent:app-agent`)**: Installed on the child's smartphone.
   - Displays an unhideable launcher icon, a persistent ongoing status notification (`TransparencyNotificationManager`), and a 7-day local **Child Transparency Audit Ledger** (`TransparencyAuditDatabase`) showing every payload sent to the parent.
   - Enforces modular, child-granted Android permissions with graceful degradation when any permission is refused or revoked.
   - Performs on-device edge scrubbing and interval aggregation before encrypting payloads using **Google Tink HPKE** (`X25519-HKDF-SHA256-AES256GCM`) and signing with a hardware-backed Android Keystore key (`Ed25519` / `ECDSA P-256`).
2. **Monitor App (`com.parentguard.monitor` — `:monitor:app-monitor`)**: Installed on the parent's smartphone.
   - Requests **zero** collection permissions.
   - Initiates the physical QR pairing ceremony with mutual 6-digit Short Authentication String (`SAS`) verification.
   - Pulls E2EE envelopes from the stateless store-and-forward relay upon receiving FCM wake-up pushes, verifies the child's cryptographic signature, decrypts into a local 30-day rolling SQLCipher database (`allowBackup="false"`), and immediately purges the relay copy via `DELETE /v1/envelopes/{id}`.

## Unified Direct-Install Build (Private Family Sideloading — No Play Store Restrictions)
- Because ParentGuard is distributed privately via direct APK installation rather than Google Play, all four capabilities—(1) Device Status & Battery, (2) App Usage Summaries (`PACKAGE_USAGE_STATS`), (3) Opt-In Notification Metadata (`BIND_NOTIFICATION_LISTENER_SERVICE`), and (4) Opt-In SMS & Call Metadata (`READ_CALL_LOG`, `READ_SMS`, `READ_CONTACTS`)—are compiled directly into the main `:agent:app-agent` build without needing separate `playStore` vs. `directFamily` product flavors.
- Includes an Android 13+ (API 33+) **Restricted Settings Unlock Helper** (`RestrictedSettingsHelper.kt`) that detects sideloaded installation and guides the child and parent through unlocking Special App Access (`Allow restricted settings` in App Info) while preserving every consent and on-device privacy guardrail.

## CI Privacy & Manifest Verification Gate
Run `./gradlew verifyPrivacyAndManifestInvariants` to assert that no prohibited stalkerware permissions (`ACCESS_FINE_LOCATION`, `BIND_ACCESSIBILITY_SERVICE`, `BIND_DEVICE_ADMIN`, `RECORD_AUDIO`, `QUERY_ALL_PACKAGES`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`) or icon-hiding APIs exist anywhere in the project.

## Collection Scope (Phase 0 decisions)
The agent deliberately does **not** collect: location or geofence data, SMS message bodies, call recordings, deleted-message history, or audio files, and it does not request `MANAGE_EXTERNAL_STORAGE`. Call and SMS data is metadata only (number, contact name if known, direction, time, duration). Messaging-app notifications carry the sender/contact name and event type only — never the message text.

Remote camera requests from the parent never run silently. The child first switches the camera module on (standing consent); after that a request is taken without a per-photo tap, but every photo raises a visible notification on the child's phone and is written to the transparency log. With the camera module off, a request is refused and logged. There is no hidden or background-only capture.

`verifyPrivacyAndManifestInvariants` enforces this by failing the build if a forbidden permission appears in any manifest or if removed APIs (location, SMS body, `MediaStore.Audio`, icon hiding) reappear in main source sets.

## Pairing (Phase 1)
1. The parent taps **Start pairing** in Monitor. It creates a random family id, a 32-byte family salt, and a 128-bit session nonce, and shows them with its public keys as a QR code (valid 10 minutes). These travel only over the QR, never through the relay.
2. The child scans the QR in Agent. Agent generates its own keys (ECDSA signing key in the Android Keystore, ECDH key sealed by a Keystore AES key) and uploads only its public keys to the relay.
3. Both phones compute a 6-digit **SAS** over all four public keys, keyed with the QR-only nonce. Each person confirms the numbers match; only then are the peer's keys, the family id and the salt persisted. A mismatch cancels the pairing and wipes the relay data.
4. Either side can unpair at any time. It clears local keys and pairing state and posts an `unpair_notice` that the other side picks up and cleans up after.

The hardcoded `family_001` id and the editable "Family Pairing ID" fields are gone. Telemetry is not yet encrypted with the paired keys; that is Phase 2.

## Encrypted telemetry (Phase 2)
- The agent now seals every sync with `ParentGuardCryptoEngine.sealAndSignEnvelope` (ephemeral ECDH + HKDF + AES-256-GCM, header bound as AAD) to the paired parent's key and signs it with its Keystore key. The relay only holds `families/{id}/latest_envelope`; the plaintext `latest_telemetry` node no longer exists, and the CI gate fails the build if it reappears.
- The monitor accepts an envelope only if it is from the paired child, addressed to this parent, has a higher sequence number than any accepted before (persisted), verifies, decrypts, and its payload agrees with its authenticated header. Anything else is discarded. After a good envelope is stored (sealed with a Keystore key), the relay copy is deleted with a conditional delete so a newer unread upload is never lost.
- Parent commands are signed by the parent's Keystore key and bound to one family and one child device. The child drops unsigned, forged, stale (older than 10 minutes), misaddressed or repeated commands. A camera command is honoured only while the child has the camera module switched on, and every photo is shown and logged on the child's phone.
- Call/SMS numbers are sent to the paired parent in the clear, inside the end-to-end-encrypted envelope, so the parent can see who called or texted; message bodies are never collected. Telecom is sent only once paired (a family salt exists), like every other module. (Earlier builds hashed the number into a salted pseudonym; that made unknown numbers unreadable, so the consented Calls/SMS module now shows the real number.)
- The monitor keeps only the latest decrypted snapshot; the rolling 30-day SQLCipher store is still to do.

## Relay setup and access control (Phase 3)

The relay is a Firebase Realtime Database. It never sees plaintext (see Phase 2), and it now also refuses
strangers: every request carries a Firebase Auth ID token and the rules in `database.rules.json` decide access.

**One-time Firebase setup**
1. In the Firebase console, enable **Authentication → Sign-in method → Anonymous**.
2. In **Realtime Database → Rules**, publish the contents of `database.rules.json` (or `firebase deploy --only database`).
3. Restrict the project's Web API key to the Identity Toolkit and Token Service APIs, and consider enabling App Check.
4. Provide the build settings (they are not stored in the repository):
   - GitHub Actions: repository secrets `PARENTGUARD_FIREBASE_DB_URL` and `PARENTGUARD_FIREBASE_API_KEY`.
   - Local builds: Gradle properties `parentguard.firebaseDbUrl` / `parentguard.firebaseApiKey`, or the same environment variables.

A build without these settings still compiles, but both apps show "no relay configured" and will not pair.

**What the rules enforce**
- Each phone is an anonymous Firebase account; its account id stays the same for as long as a pairing lasts and is discarded when it ends.
- The parent creates the family (claims `owner`) before showing the QR code. Only the owner can read or delete the family's data.
- A child's account can answer an offer once, only as itself. After the parent confirms the matching number, the parent admits that account.
- Only an admitted child account can upload encrypted telemetry, read the signed command and delete it after handling it, and see or write the unpair notice, so a stranger can no longer forge an unpair.
- Nothing outside these nodes can be stored. The committed project URL and the empty "database secret" were removed from the source; CI fails if they come back.

**Limits worth knowing**
- The old project URL is still in git history. Publish these rules before relying on that project, and assume anything stored there before Phase 2 was readable by anyone.
- If the parent unpairs first, the small family record (owner, member id, unpair notice; no telemetry) stays on the relay.
- The child's relay account id is not part of the matching-number check; the QR-only `familyId` is what keeps strangers from answering an offer.

## Consent and child transparency (Phase 4)

- **Off until the child says yes.** Every module starts as NOT_CONFIGURED. The child switches each one on in the
  Modules tab, which then asks Android for whatever access it needs. Collection requires both the child's switch and
  Android's own permission, and with nothing switched on the agent collects and uploads nothing. Choices are saved and
  survive restarts; the notification service reads the same saved choice and keeps nothing while its module is off.
- **Disclosed scope only.** Notification data is the app, the sender/contact name, the kind of event and the time —
  never the message text (the body is read only to classify the event, then dropped). Call and SMS entries are who
  (number and contact name) and when, never message text. The location module was removed.
- **Transparency log.** Before every upload, the exact content is written to a ledger on the child's phone (sealed with
  a Keystore key, kept for 7 days) and marked delivered or not afterwards. The Transparency log tab shows it; tapping an
  upload shows what was sent (the 10 most recent uploads keep full detail, older ones keep a summary).
- **Camera.** The child opts in to the camera module once; after that a parent's request is taken without a per-photo
  tap, but every photo raises a visible notification and a log entry. A request with the module off is refused and
  logged. Nothing is ever captured silently or background-only without the child being shown.
- **Still true:** Android requires the notification listener service to be exported, protected by the system's bind
  permission; the child still has to turn on notification access and usage access in Android settings.

## Continuous checks (Phase 5)

Every push, pull request and manual run of the workflow does the following, in order, and stops at the first failure
(except where noted):

1. **Invariants gate** (`gradle verifyPrivacyAndManifestInvariants`): forbidden permissions and source patterns,
   manifest hardening (backups off, no cleartext traffic, a network security config, exported services/receivers must
   carry a permission, the agent declares itself a monitoring tool), network security configs without cleartext or
   user-installed certificates, relay rules present and never public, and the guarding unit tests still existing.
2. **Unit tests:** crypto and pairing (`core-crypto`), the protocol, consent defaults and persistence (`agent-domain`),
   and the transparency ledger (`agent-data`). Reports are uploaded as `unit-test-reports`.
3. **Android Lint** for both apps. General findings are reported in the `lint-reports` artifact and do not fail the
   build yet (there is no baseline); a fixed list of security checks (exports, backup, debug flags, trust managers,
   cleartext, world-readable files) does fail it.
4. **Assemble** the two debug APKs.

Run the gates locally with `gradle verifyPrivacyAndManifestInvariants`, then the test and lint commands from
`.github/workflows/build-apks.yml`.

Not covered yet: instrumented (on-device) tests, a lint baseline to make all lint findings fatal, release signing, and
an integration test of the relay rules (the Firebase emulator could do this).

## Tests and local history (Phase 6)

- **Relay client tests** (`core-network`, MockWebServer): the auth token is sent on every request, writes and deletes go
  to the right family nodes, rejected writes and malformed bodies fail cleanly, the conditional delete carries the ETag,
  family ids are sanitised, a malformed child account id is never sent, and only real `https` Firebase hosts are
  accepted. The anonymous-sign-in session is tested the same way, including that a failed refresh never quietly creates
  a different account.
- **Parent history** (`monitor-domain`, `SnapshotHistory`): the Monitor keeps a rolling 30 days of decrypted snapshots,
  one per 15-minute slot, each sealed with the Keystore key and stored only on the parent's phone. Retention is counted
  from when the parent's phone received a snapshot, so a child with a wrong clock cannot make data live longer. The
  Monitor's settings show how many are stored and can delete them; unpairing deletes them too.
- This is a sealed-file store rather than SQLCipher: it needs no extra native library and is unit-testable on the JVM.
  If you need queries over history, replace `SnapshotHistory` behind the same interface.
- **Not done:** moving screen state into ViewModels. The pairing and dashboard screens still hold their logic in
  composables. I held off because the refactor is large, touches every screen, and cannot be checked without a
  compiler; it is better done once the build is green.

## Background sync (Phase 7)

- **Keeps working with the screen off.** `AgentSyncService` (a foreground service) shares an update every 5 minutes,
  checks every 10 seconds for the parent's requests and for an unpair notice, and restarts after a reboot or app update.
- **Only while it should.** It runs only when the phone is paired and at least one module is switched on and allowed
  by Android, and it stops by itself otherwise. It always shows the persistent "what is being shared" notification,
  so the child can see it (Android 13+ needs the notification permission, which the app asks for when the first
  module is switched on).
- **One engine.** Collection, the transparency log, encryption and upload now live in `AgentSyncEngine`, used by both
  the service and the screen, so they cannot disagree and there is one ledger instance.
- **Camera: one opt-in, then no per-photo tap, but always shown.** Once the child has switched the camera module on,
  a parent's request is taken straight away and shared, with a visible notification and a transparency-log entry each
  time — no allow/decline dialog. Android only allows camera use while the app is on screen, so if a request arrives
  while the app is in the background it is held and taken automatically the next time the app is open. A request with
  the module off is refused and logged. There is no silent or background-only capture.

Known limits: some phone makers stop background apps aggressively (the child may need to exempt the app from battery
optimisation; the app does not ask for that permission), Doze can delay updates when the phone is idle, and polling
every 10 seconds uses more battery than push notifications would (Firebase Cloud Messaging is the natural next step).
