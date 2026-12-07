# RustClipSync Mobile

English | [简体中文](README-ZH.md)

Standalone Android clipboard sync with a Kotlin / Jetpack Compose UI and a shared
Rust/UniFFI engine over [rustclipsync-core](https://github.com/Infinifar/rustclipsync-core).
The Swift/SwiftUI iPhone/iPad client is in development; this release contains Android only.

[Download Android 0.2.2](https://github.com/Infinifar/rustclipsync-mobile/releases/tag/v0.2.2)
· [Release notes](releases/0.2.2.md)
· [RustClipSync Server](https://github.com/Infinifar/rustclipsync-server)
· [Desktop client](https://github.com/Infinifar/rustclipsync-desktop)
· [Omaclipsync](https://github.com/Infinifar/omaclipsync)

## Features

- Two-way, send-only and receive-only directions, reported to the server before data access.
- **Pause / Resume** on the Sync page: stops both directions, invalidates in-flight clipboard operations, preserves pairing and the encrypted inbox, and stays paused after reopening. Failed pause reports still block local access; resume waits for confirmation.
- Encrypted saved connection credentials protected by an independent Android Keystore key.
- Optional background operation, including automatic receiving while the app is open. New background copies require **Porter 0.7.0-rc0+ or Shizuku 13+ in wireless debugging / ADB shell mode**. Porter takes priority when both are installed and works directly without its compatibility companion. Receiving works without this access.
- Three exclusive policies for marked sensitive content: skip, encrypted inbox, or explicitly enabled clipboard auto-write. Inbox notifications are masked by default, with unlocked Show/Hide and Copy actions.
- Shared core regex filters, safe recovery of stale uploads, English/Chinese and system/light/dark themes. Launcher uses the Omaclipsync S icon and white/black backgrounds.

## Connect and sync

The signed APK supports Android **12+** on **ARM64 and x86_64**. It uses core **0.4.1** and requires **Server 3.0.0 or later with protocol 3**. Enter the HTTPS deployment base URL without appending `/api` or `/v1`, then select **Save and connect**. Initial pairing does not replay old messages.

Choose direction and sensitive policy in Settings. Enable Run in background to receive automatically while the app is open or its service is running. Ordinary messages write the system clipboard, and marked sensitive messages follow the selected policy. Use Send for a new foreground copy. An already-saved upload can continue while the app has focus even with background operation off. Pause blocks automatic and manual transfers and lets you explicitly copy from the existing inbox. It discards unsent local candidates through core. Committed requests cannot be recalled.

After Save and connect succeeds and saves your credentials, returning to the app can restore the connection after process death, force-stop, reboot or a service timeout. Disconnect turns off automatic reconnection, and Pause stays in effect when you reopen the app. For credentials saved by an earlier release, select Save and connect once to enable this behavior. Removing the recent task retains the background preference and attempts to keep the live service within Android and device limits.

While the app has focus or the Android sync service is running, temporary connection failures retry automatically. The app retries sooner when Android reports that the network is back.

Run one sync client per Android clipboard. If using the standalone app, disable the separate RustClipSync module in the Fcitx5 keyboard to avoid competing writers.

## Precautions: other clipboard sync tools

**Use one clipboard synchronization system for the same group of devices.** Disable overlapping clipboard sharing in other tools, such as Lenovo Smart Connect / Super Connect, Windows cloud clipboard, phone-link utilities, KDE Connect or remote-desktop clipboard redirection. Their other features can remain enabled. Using one RustClipSync client on each of several devices is supported; avoid running multiple sync clients on the same device.

Another tool may strip or replace RustClipSync's clipboard origin marker when forwarding text. A client can then treat the returned text as a new local copy, assign a new message ID and upload it again, creating a feedback loop with repeated receiving, sending and notifications. Message-ID and cursor deduplication cannot stop copies that have been assigned new IDs; cross-tool loop prevention is not guaranteed.

If a loop occurs, pause synchronization on the affected clients, disable the overlapping clipboard-sharing channel, then resume the clients one at a time and verify with a single non-sensitive test copy. Use the sync pause/disable control; closing a window may leave the background client running.

## Privacy and signing

Unmarked text cannot reliably be classified as sensitive. In particular, the [checked Bitwarden browser clipboard implementation](https://github.com/bitwarden/clients/blob/main/apps/browser/src/platform/services/browser-clipboard.service.ts) copies ordinary text without native sensitivity flags; password-shaped text is not used as a substitute for source metadata. A hidden Android clipboard preview is not proof that an encrypted inbox received the item.

Connection credentials and core RCS1 state are stored encrypted in separate no-backup files. HTTPS protects transport; this is not end-to-end encryption. Do not publish credentials, pairing tokens, state keys or clipboard bodies.

Version 0.2.2 uses the existing release certificate and supports in-place upgrades from 0.2.1. For earlier temporary debug APKs with the same package name, see the [migration instructions](releases/0.1.5.md). The certificate and CI process are documented in [SIGNING.md](SIGNING.md).

## Development and validation

[Build](docs/BUILD.md) · [Architecture](docs/ARCHITECTURE.md) · [Bindings](docs/BINDINGS.md) · [Background behavior](docs/BACKGROUND.md) · [Validation](docs/VALIDATION.md) · [Device checklist](docs/ANDROID-REVIEW.md)

GitHub Actions validates shared Rust/FFI code, protocol fixtures, Android compilation/lint and signed release artifacts. User device validation covers the existing background model; the new pause control has synthetic regression coverage, with device behavior to be verified separately. iOS compilation/runtime validation remains pending.

License: [MIT](LICENSE).
