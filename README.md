<div align="center">
  <h1>Super-Artemis (Companion Suite Edition)</h1>
  <p><strong>Enhanced Android Moonlight/Apollo streaming client built on <a href="https://github.com/Arora-Sir/Super-Artemis">Arora-Sir/Super-Artemis</a> — with proportional built-in keyboard scaling, universal IME toolbar support, 2-way live clipboard (text + images + screenshots), unlimited file sharing, and persistent non-root USB/IP forwarding.</strong></p>

  <p>
    <a href="https://github.com/Bish-Mikh/Super-Artemis/releases/latest">
      <img src="https://img.shields.io/github/v/release/Bish-Mikh/Super-Artemis?label=Download%20Latest&color=7C4DFF&style=for-the-badge" alt="Download Latest Release" />
    </a>
    <a href="https://github.com/Bish-Mikh/ApolloVibe/releases/latest">
      <img src="https://img.shields.io/badge/Companion%20Host-ApolloVibe-2EA44F?style=for-the-badge" alt="ApolloVibe Host" />
    </a>
    <img src="https://img.shields.io/badge/Arch-arm64--v8a-5865F2?style=for-the-badge" alt="arm64-v8a" />
    <img src="https://img.shields.io/badge/License-GPL--3.0-blue?style=for-the-badge" alt="GPL-3.0" />
  </p>

  <p>
    <a href="https://github.com/Bish-Mikh/Super-Artemis/releases/latest"><strong>Download APK</strong></a> ·
    <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.mohitarora.superartemis%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2FBish-Mikh%2FSuper-Artemis%22%2C%22author%22%3A%22Bish-Mikh%22%2C%22name%22%3A%22Super-Artemis%22%2C%22additionalSettings%22%3A%22%7B%5C%22apkFilterRegEx%5C%22%3A%5C%22arm64-v8a%5C%22%2C%5C%22versionExtractionRegEx%5C%22%3A%5C%22v%28.%2B%29%5C%22%2C%5C%22matchGroupToUse%5C%22%3A%5C%22%241%5C%22%7D%22%7D"><strong>Get updates with Obtainium</strong></a> ·
    <a href="https://github.com/Bish-Mikh/Super-Artemis/issues/new"><strong>Report an issue</strong></a>
  </p>
</div>

---

## What's New in This Fork (`v1.4.0` → `v1.4.3`)

### ⌨️ Built-in On-Screen Keyboard Scaling (`v1.4.3`)
- **Proportional Key & Popup Text Scaling**: Key labels (`8sp`/`10sp`/`12sp` baseline) and key-press popups scale dynamically with the actual keyboard height, width, and row count—including when the extra **F13–F24** row is enabled. Resizing the built-in keyboard on foldables and tablets scales letters cleanly alongside the key boxes instead of locking text at `12sp`.

### 📱 Universal Soft Keyboard Toolbar & Clipboard Bar Fix (`v1.4.1`)
- **SwiftKey, Gboard & OEM IME Compatibility**: Exposes full `EditText`-compatible `EditorInfo` and incremental composing-text diff handling when **Enable commit-text input (swipe/voice)** is enabled, fixing hidden keyboard toolbars (clipboard, copy/paste, predictions) on Samsung, Pixel, and Chinese ROM devices (vivo/OriginOS, Xiaomi/HyperOS, Oppo/ColorOS, OnePlus, Honor).

### 📋 2-Way Live Clipboard Sync (`v1.4.0`)
- **Text + Images + Screenshots (Zero Python / Zero Helper Apps)**:
  - **PC → Android**: Syncs consecutive text copies and Windows `Win+Shift+S` screenshots directly into Android/Samsung Clipboard History in order (caching the last 15 image clips so thumbnails never vanish).
  - **Android → PC**: Syncs copied text and hardware screenshots (`Power+VolDown` / Palm Swipe) straight into Windows 11 `Win+V` clipboard history without old text overwriting fresh screenshots.
- **Optional Background Multi-Copy (Zero ADB)**: Upgraded built-in **`Super Artemis Physical keyboard`** Accessibility Service captures consecutive copies from background apps (browser, WhatsApp, Notes) in exact order with zero keyboard flicker—and fixes the upstream bug where physical keyboard shortcuts were intercepted while Super-Artemis was backgrounded.

### 📁 2-Way Unlimited-Size File Sharing (`v1.4.0`)
- **Android → PC**: Share any file via Android Share Sheet → **Super-Artemis** → saved directly to your PC Desktop.
- **PC → Android**: Right-click **Send to → Super-Artemis** on Windows → saved directly to Android `Downloads/`.

### 🔌 Persistent Non-Root Encrypted USB/IP Forwarding (`v1.4.0` / `v1.4.2`)
- Forwards USB devices attached to Android over an encrypted tunnel to **[ApolloVibe](https://github.com/Bish-Mikh/ApolloVibe)** with `TCP_NODELAY` and 512 KB socket buffers—and keeps forwarding alive across temporary stream disconnects until the session is explicitly quit.
- Enforces per-client `Clipboard Images`, `File Upload`, and `File Download` permissions configured in the Apollo Web UI.

---

## Quick Install

1. Install **[ApolloVibe](https://github.com/Bish-Mikh/ApolloVibe/releases/latest)** on your Windows host for full Companion Suite features (Live Clipboard, File Share, and USB/IP).
2. Download **`SuperArtemis-1.4.3-arm64-v8a-release.apk`** from [**Releases**](https://github.com/Bish-Mikh/Super-Artemis/releases/latest) (or track releases via **Obtainium** above).
3. Installs as `com.mohitarora.superartemis` side-by-side with stock Artemis/Moonlight. Signed with a persistent release key so updates install cleanly in-place without losing settings.
4. *(Optional)* Enable **Enable commit-text input (swipe/voice)** in Input/Keyboard settings for SwiftKey/Gboard toolbar support, and optionally enable **`Super Artemis Physical keyboard`** in Android Accessibility for background multi-copy.

---

## Upstream Base & Credits

Built on [**Arora-Sir/Super-Artemis**](https://github.com/Arora-Sir/Super-Artemis) (`v1.3.0`), which itself builds on [**Artemis**](https://github.com/ClassicOldSong/moonlight-android) and [**Moonlight Android**](https://github.com/moonlight-stream/moonlight-android). Everything from upstream Super-Artemis (recorded keys with 238 icons, phone hotkeys, gestures in all touch modes, custom virtual buttons, Apollo virtual display, HDR, etc.) is preserved in full.

Licensed under the **GNU General Public License v3.0 (GPL-3.0)**.