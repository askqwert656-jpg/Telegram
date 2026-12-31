# PotuzhnoGram — development plan

This file records the agreed product scope for the PotuzhnoGram Android client.
Implementation work must be done on `potuzhnogram-development`; keep `master` unchanged.

## Product identity and interface

- Keep the current approved PotuzhnoGram launcher icon exactly as it is. Do not replace, redraw, recolor, resize, or regenerate launcher icon assets without separate explicit approval. The custom splash artwork and wordmark are separate from the launcher icon.

- App name: PotuzhnoGram.
- Main screen: keep the familiar standard Telegram chat-list layout and normal chat rows; do not split chats into categories or tabs. Place the visible «Папка № 42» row immediately above Telegram's standard «Архив» row.
- PotuzhnoGram visual identity: dark gothic anime / science-fiction direction with red-purple tones and restrained neon accents. Avoid acid styling, portals, and crowns. Preserve normal Telegram UI behavior and light/dark theme support.
- Use the mixed-case wordmark «PotuzhnoGram», not an all-uppercase label. Keep the approved app icon unchanged.
- One combined chat feed; do not add separate All / Personal / Groups / Channels / Bots tabs.
- Each chat row keeps the standard avatar and shows name, last message, time, and unread count.
- Keep the standard Telegram search behavior and search coverage across chats, messages, people, groups, and channels. Fix the issue where the search field changes to blue in dark theme until the theme is toggled again.
- Keep existing new-chat and create-contact/group/channel flows functional; do not redesign unrelated controls without approval.
- Update only the first intro/splash screen artwork to the approved PotuzhnoGram concept; preserve subsequent intro/auth animations and screens. Do not change the launcher icon. Keep the initial splash visible for the agreed short duration rather than making it flash instantly.

## Keep working as in Telegram for now

- Authentication, account/session handling, MTProto networking, message sending and receiving.
- Chat view, message bubbles, composer, attachments, calls, contacts, profiles, notifications.
- Standard user and chat avatars, profile-photo/name editing, QR codes, contact management and sync.
- Side menu and settings remain standard for the first implementation.
- Ukrainian, Russian, and English interface localizations remain available.

## Remove or hide from the client interface

- Premium purchase/upsell entry points and paid-only UI that the user asked to remove. Retain ordinary free capabilities and all API-compatible features; do not bypass server-side Premium checks.
- Telegram Business interface/features.
- Telegram Wallet and bank-card/payment-card interface.
- Sponsored/ad placements in the client UI.

These changes must be scoped carefully. Do not break core messaging, account state, Stars, or Gifts. Do not attempt to cancel or alter a user's server-side subscription or account state.

## Explicitly preserve

- Telegram Gifts: browsing, sending, receiving, and displaying gifts.
- Telegram Stars: existing Stars balance and Stars-powered gift flows. Keep Stars and Gifts in Settings as a separate section, not in the profile; remove the unwanted «Buy Stars» / «Earn Stars» promotional actions while preserving permitted balance and gift flows.
- Existing standard messaging and account functionality.

## Implementation order

1. Finish and verify the active Folder 42 build; correct message-author attribution in full-history copies so unknown group/channel authors are never incorrectly assigned the current user's ID.
2. Test Folder 42 ingestion, edit/delete events, notification delivery, full-history copies, all media types, and exclusion/cleanup of standard-archived channels.
3. Correct PotuzhnoGram wordmark and first splash screen only; keep the launcher icon and other intro animations unchanged. Ensure the main chat list stays familiar and Folder 42 sits directly above Archive.
4. Implement offline voice/video-note transcription with one combined language ZIP, one-model-at-a-time loading, integrity checks, and Redmi 6 performance validation.
5. Audit Premium-like free alternatives against current Telegram API behavior; never bypass server restrictions.
6. Design and security-review Private Shield before implementation; preserve normal Telegram Secret Chats.
7. Re-test login, ordinary chats, search, contacts, calls, notifications, background delivery, Folder 42, Gifts, and Stars before preparing a release APK.

## Safety rule

Prefer removing navigation and UI entry points first. Delete implementation classes or dependencies only after confirming they are not used by retained features. Never claim a feature is fully removed until code inspection and app testing verify it.

## Agreed follow-up requirements (2026-12-02)

### Folder 42 corrections
- Automatic Folder 42 capture must never save the current user's own outgoing messages or their edit/delete events.
- Manual full-conversation copies must include both incoming and outgoing messages, including the current user's own messages, with correct sender attribution and left/right alignment. Keep automatic event capture and manual full-copy behavior separate; self-message cleanup must not remove manual full-copy rows.
- Completely exclude all dialogs (private chats, groups, and broadcast channels) located in Telegram's standard Archive (dialog folder_id = 1) from Folder 42 ingestion, deletion-event handling, and manual history-copy selection.
- Remove existing Folder 42 records and media belonging to every dialog currently in the standard Archive. Never modify or delete the original Telegram Archive entries.
- Preserve normal Telegram Archive behavior and continue to archive eligible non-archived conversations according to existing Folder 42 rules.

### Wordmark and voice transcription
- Display the PotuzhnoGram wordmark in mixed case ("PotuzhnoGram"), not all uppercase; develop a distinctive branded wordmark without changing the approved launcher icon.
- Add offline voice-message and video-note transcription into readable, copyable text. Initial languages: Russian and Ukrainian.
- Provide one combined ZIP model package containing the Russian and Ukrainian models. The user downloads this single package from inside PotuzhnoGram; it is not an APK and is not installed as a separate app.
- After the package is activated, prompt the user to test transcription on at least one voice message or video note. Once the models are installed, transcription should work offline without server-side usage quotas.
- Candidate Vosk models for device testing: Russian small model (about 45 MB) and Ukrainian nano model (about 73 MB). The Ukrainian model's published accuracy is currently marked TBD, so do not claim quality until tested on real recordings.
- Load only one language model at a time to reduce RAM use. Measure processing speed, memory, battery use, and storage on the Redmi 6 before calling the feature ready.
- Download and extraction must show progress, verify the package checksum, handle interrupted downloads safely, and install into the app's private storage. Never leave a partially extracted model marked as ready.
- Support long recordings and both voice notes and round video notes by extracting/decoding their audio into the PCM format required by the recognizer. Keep original media unchanged.

### Premium-like client features
- Use the full standard reaction set and other ordinary free client features where Telegram makes them available.
- For custom/Premium reactions, follow server-provided availability and per-account/per-chat limits. Allow only cases the Telegram API itself accepts, including reacting with a custom reaction already present on a message when Telegram permits it.
- Do not spoof subscription state, remove server checks, circumvent paid API restrictions, or send unsupported reaction requests.
- Keep paid Star reactions and other payment-backed features subject to their existing payment and server rules.

### Private Shield
- Build a separate end-to-end encrypted mode exclusively between PotuzhnoGram users; preserve Telegram Secret Chats unchanged.
- Do not invent a cryptographic protocol. Select and review a maintained, independently audited protocol implementation that is compatible with this Android project and its toolchain before integration.
- Require authenticated identity-key verification (for example, fingerprint or QR comparison), per-device keys, signed prekeys/session establishment, forward secrecy, and a ratcheting message-key lifecycle.
- Encrypt text and attachments on the sending device. The relay/server may handle ciphertext and delivery metadata but must not receive message plaintext or attachment keys.
- Include message expiry, trusted-device listing and revocation, and secure local key storage.
- Keep Private Shield completely isolated from Folder 42: never archive protected text, media, edits, deletions, notifications, or history copies.
- Apply Android screenshot/copy/export restrictions where technically supported, but treat them as best-effort only. Never promise absolute prevention of capture on a recipient-controlled, rooted, modified, or externally recorded device.
- Keep Private Shield as a separately scoped project until protocol choice, key directory/prekey delivery, multi-device behavior, backup/recovery, and security review are documented and tested. Do not claim production-grade E2EE before independent review.


## Storage accounting and cleanup (2026-12-31)

- The standard Cache Control screen scans Telegram FileLoader media folders and logs. It does not include Folder 42's private attachment copies under `files/folder42_media/`, so this content can increase Android's app-data figure without appearing in the ordinary cache total.
- Add a Folder 42 storage view showing saved attachment-copy size and Folder 42 database size.
- Add a targeted cleanup action that waits for in-flight media-copy jobs, removes only Folder 42 attachment copies, and marks their database references as not downloaded. Keep message text, chat entries, edit history, and delete history.
- Do not silently delete the archive database or perform an app-wide data reset. The Android system's Clear storage / Clear data action is controlled by Android, not by the app.
- Status: implementation is being added; verify the new APK and actual freed bytes on-device before marking this issue complete.

## Verification status snapshot (2026-12-31)

- Latest successful release APK found in the repository: workflow #171 (commit `6e0bcb0a`). It is a previous intermediate build, not a final release.
- Native Telegram-style voice transcription button/API path exists in source and has the free-trial quota handling. Build #171 contains a visibility fix, but the behavior still needs verification on the target phone and with ordinary/free accounts.
- Offline Russian/Ukrainian voice and round-video transcription with a combined model ZIP, checksum validation, one-model-at-a-time loading, and Redmi 6 performance testing is not implemented/verified.
- Folder 42 has local database persistence, media-copy logic, retention settings, notification controls, manual full-history save, and ordinary-Archive channel checks in source. End-to-end tests for incoming/outgoing attribution, deleted/edited updates, all attachment types, interrupted media copies, cleanup, and long histories are still required.
- The custom main-screen artwork/header exists in source. Final sharpness, layout on different resolutions, splash duration, and light/dark visual checks still require device verification.
- Stars/Gifts preservation, removal of unwanted paid/Business/Wallet/ad UI, core messaging regressions, search, contacts, calls, background delivery, and localization require a final regression audit.
- Private Shield remains a separately scoped future project: protocol selection, threat model, independent security review, key lifecycle, multi-device design, and implementation are not complete.


## AyuGram-inspired quality backlog (2026-12-31)

Use AyuGram as a feature benchmark, not as code to copy blindly. Prioritize user-controlled, local and reversible improvements:

- Search Folder 42's saved deleted/edited messages and full-history copies, with results that open the exact archived record.
- Per-chat exceptions for automatic Folder 42 capture, with a clear distinction between stopping future capture and deleting already saved history.
- Surface saved deleted photos, videos and files from the chat profile without changing the original chat.
- Add optional local tags/filters for Folder 42 to help organize large histories.
- Improve database import/export, storage visibility and recovery messaging through real-device tests.

Do not spoof Premium, bypass Telegram server checks, or silently change account/session behavior. Treat ghost mode and other behavior that suppresses Telegram protocol updates as a separate security and compatibility review because AyuGram's own documentation identifies some of these features as developer-ToS-breaking. Do not add third-party plugin execution until a sandbox, permission model and update trust chain are designed and reviewed.


## Automatic expiring-media capture in Folder 42 (2026-12-31)

- Automatic saving is the default for eligible content in chats tracked by Folder 42. Do not require a separate opt-in, manual button, or confirmation for ordinary media that the client can access through its normal message/media pipeline.
- Automatically copy ordinary photos, videos, voice messages, video notes, GIFs, documents, and other supported attachments into the existing Folder 42 media store.
- Automatically copy cloud-chat media with self-destruct timers and view-once media only when the Telegram client normally receives the actual media bytes and can preserve a local copy without bypassing or defeating Telegram's privacy/security controls. Do not alter the original message, read/delivery state, timer, expiry behavior, or sender-visible protocol behavior.
- Keep all Telegram notifications and warnings enabled. Folder 42 must not suppress, spoof, or hide notifications or protocol-visible notices.
- Do not create a separate user-facing archive, folder, or vault. All eligible copies belong directly in Folder 42. Any additional encryption is an internal storage/security implementation detail within Folder 42.
- Telegram Secret Chats remain end-to-end encrypted and device-specific. Do not silently intercept or bypass their protections; automatic Secret Chat capture is not approved for implementation until a separate privacy/security review establishes a supported, transparent approach.
- Do not include sensitive saved content in cloud sync or unencrypted ZIP exports; backup behavior must be reviewed and clearly disclosed.
- Status: automatic behavior is approved; implementation coverage for TTL/view-once media and security/backup behavior remains pending. Test actual media lifecycle, local copy integrity, deletion, notification behavior, and Redmi 6 performance before release.
