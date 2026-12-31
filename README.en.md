<p align="right">
  <a href="README.md">中文</a> | <strong>English</strong>
</p>

<p align="center">
  <img src="android-app/res/mipmap-xxxhdpi/ic_launcher.png" width="96" alt="AiMe app icon">
</p>

<h1 align="center">AiMe</h1>

<p align="center"><strong>Give your AI agent a real phone — one it can unlock and use WeChat on.</strong><br>One APK. No PC. No root.</p>

<p align="center">
  <a href="https://github.com/mousekane/AiMe/releases"><img src="https://img.shields.io/github/v/release/mousekane/AiMe?sort=semver" alt="Release"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="License: MIT"></a>
  <img src="https://img.shields.io/badge/Android-arm64-3DDC84" alt="Android arm64">
  <img src="https://img.shields.io/badge/MCP-Streamable%20HTTP%20%2B%20OAuth%202.0-8A2BE2" alt="MCP Streamable HTTP + OAuth 2.0">
  <a href="https://github.com/HyunSeob/droidpod"><img src="https://img.shields.io/badge/based%20on-DroidPod%20v1.3.1-orange" alt="Based on DroidPod v1.3.1"></a>
</p>

> ## Attribution (please read this first)
>
> **AiMe is not an original project and not an official release. It is a modified version of the open-source project [DroidPod](https://github.com/HyunSeob/droidpod) by [HyunSeob](https://github.com/HyunSeob).**
>
> - Upstream repository: https://github.com/HyunSeob/droidpod
> - Upstream version: v1.3.1 (commit `d351fb6`, Android versionCode 39)
> - License: MIT License, `Copyright (c) 2026 HyunSeob`. The original copyright notice and full license text are preserved unmodified in this repository's [LICENSE](LICENSE) file.
> - This repository is a personal fork. It is not affiliated with the upstream author or DroidPod and does not represent them; the upstream features, managed browser, and MCP server are the original author's work. Thanks to the author for open-sourcing it.
> - For the original, download from the upstream repository — do not treat this repository as an official release channel.

<p align="center">
  <img src="docs/assets/aime-hero.en.svg" width="880" alt="An AI agent controlling a phone: unlocking the lock screen, sending a WeChat message, full ADB shell control">
</p>

Turn an Android phone into a remote MCP server your AI agent can call. Accessibility control, the managed browser, and notifications come from upstream DroidPod; AiMe adds an ADB fallback channel for the places accessibility cannot reach — lock-screen unlock and sensitive apps such as WeChat.

<p align="center">
  <a href="https://github.com/mousekane/AiMe/releases/latest"><strong>Download the APK</strong></a> ·
  <a href="#quick-start">Quick start</a> ·
  <a href="#documentation">Documentation</a> ·
  <a href="https://github.com/HyunSeob/droidpod">Upstream DroidPod</a>
</p>

## ⭐ What AiMe changes: three core capabilities

Upstream DroidPod drives the phone through accessibility, which stops at sensitive apps (zero UI nodes, input refused) and at the lock-screen PIN. AiMe adds an ADB channel on top of upstream. All three capabilities below are verified on real hardware (a real Android phone):

| | Capability | Details |
| --- | --- | --- |
| 🖥️ | **1. Full ADB control of the phone (complete shell)** | Once ADB debugging is enabled, the agent controls the phone over the ADB channel: the app connects to its own `127.0.0.1:5555` and gets a shell identity (uid=2000). `adb.shell` runs complete ADB shell commands, not just unlock — system status, starting/stopping apps, changing settings, coordinate tap/swipe/key (`adb.tap` / `adb.swipe` / `adb.key`), and text input (`adb.type` / `adb.imeType`) all ride the same channel. The ADB protocol is hand-written in pure Java with zero new dependencies. No PC, no root, no Shizuku — the phone alone is the full remote-control endpoint. |
| 📱 | **2. Control WeChat** | When accessibility cannot see WeChat's UI, AiMe falls back to ADB coordinate taps plus its built-in keyboard to inject text: open WeChat, search for a contact, enter the chat, type Chinese, and send. Dual-app setups can pick the main or cloned account by coordinates. App lock (fingerprint/face) still cannot be bypassed; the owner must unlock it first. |
| 🔓 | **3. Unlock the lock-screen PIN** | One `adb.unlock()` call chains wake → swipe up → enter the lock PIN → verify, so the owner does not need to be next to the phone. The PIN is entered by the owner in Settings and stored encrypted with Android Keystore; it is entered exactly once, with a cooldown of at least 10 seconds, and failures throw instead of auto-retrying, so the phone cannot be locked out by repeated guesses. |

All three require the owner to switch the ADB channel on and authorize it on the phone (see "ADB setup guidance" and "Security" below). With ADB off, AiMe is upstream's accessibility + managed-browser control.

**Division of labor**: everyday control goes through accessibility (fast); ADB is only the fallback for what accessibility cannot open, such as unlocking the phone or chatting in WeChat and other sensitive apps.

## What can it do?

Once paired, you can ask your agent things like these (results depend on the apps and accounts on the phone):

| Ask your agent | What happens on Android |
| --- | --- |
| “Unlock my phone.” | One `adb.unlock()` call wakes, swipes, enters the PIN, and verifies. |
| “Open WeChat and say hello to a friend.” | ADB taps into WeChat, searches the contact, injects Chinese text via the built-in keyboard, and sends. |
| “Check the phone's current state.” | `adb.shell` queries system, processes, and network with full shell commands. |
| “What did I miss while I was away?” | Reads recent notifications and summarizes them (upstream capability). |
| “Open 163.com and read the news.” | Opens the page in the managed browser and reads it back (upstream capability). |
| “Scroll through a few short videos.” | Swipes through videos via accessibility (upstream capability). |

## Why AiMe?

Upstream DroidPod already does “the phone runs its own MCP server” very well, except for two hard walls: **it cannot enter a lock PIN**, and **sensitive apps like WeChat expose zero accessibility nodes**. AiMe does not rewrite upstream; it adds one ADB fallback channel to cover exactly those two gaps and keeps everything else. The phone still hosts its own server — no PC left on, no root. Public access goes through Tailscale Public Funnel; private access through Tailnet Only.

## Quick start

You need an **arm64 Android phone**, a [Tailscale](https://tailscale.com) account, and a client that supports remote MCP over Streamable HTTP with OAuth. The APK is about 200 MB; use Wi-Fi and keep at least 500 MB free.

> Read [Security](#security) before pairing. The ADB channel is complete shell access — only pair agents you trust.

1. **Install the APK.** Download `AiMe-1.1.0.apk` from [Releases](https://github.com/mousekane/AiMe/releases/latest) and install it (internal versionName follows upstream 1.3.1 / versionCode 39; package `com.dabai.aime`).
2. **Complete the in-app checks.** Allow notifications, Accessibility, and notification access, and exempt AiMe from battery optimization / allow it in startup management. On Android 13+ you may first need **App info → ⋮ → Allow restricted settings**.
3. **Sign in to Tailscale.** Enable MagicDNS and HTTPS certificates. For a cloud client, also enable **Public Funnel** in your tailnet policy; if the client runs inside your tailnet, choose **Tailnet Only**. Wait for **Live**.
4. **Pair your agent.** Add the phone's **MCP URL** to your client as a remote connector, review the access, and enter the six-digit pairing code only on the AiMe consent page at the same HTTPS host as the MCP URL. **Never paste the pairing code into chat.**
5. **(Optional, strongly recommended) Enable the ADB fallback.** Turn on wireless ADB debugging on the phone (port 5555 is opened by you; the app detects it and guides you per brand — HarmonyOS needs a Dirty2Adb-style method), then in AiMe Settings switch ADB on, connect/authorize and tick “always allow” in the prompt, set the lock PIN, and enable AiMe's built-in keyboard in the setup wizard. The three core capabilities need this; skipping it does not affect accessibility or the managed browser.
6. **Check the connection.** Ask the agent to call `status` and `adb.status()`, then try:

> Unlock my phone, then open WeChat.

For detailed pairing, Tailscale policy examples, and troubleshooting, see the upstream docs: [docs/setup.md](docs/setup.md) and [docs/troubleshooting.md](docs/troubleshooting.md) (upstream documentation; read “AiMe” where it says DroidPod).

## Full list of changes

| Change | Details |
| --- | --- |
| **Renamed, new package** | App name AiMe, `applicationId` changed to `com.dabai.aime` (Java namespace stays upstream's `me.hyunseob.droidpod`), AiMe icon, UI strings renamed in four languages, default hostname `aime`. |
| **Single icon** | One launcher entry that opens straight into the main UI (upstream has two: main + browser); the browser opens from inside the main UI. |
| **Self-update disabled** | Disabled at the check layer — install permission and UpdateReceiver removed, the Updater master switch off, the Settings update card hidden — so the upstream official package can never overwrite this build. |
| **ADB fallback channel (core addition)** | Hand-written ADB protocol in pure Java, zero new dependencies; the app connects to its own `127.0.0.1:5555` for a shell identity. New script methods: `adb.shell` / `adb.unlock` / `adb.input` / `adb.type` / `adb.key` / `adb.tap` / `adb.swipe` / `adb.status` / `adb.imeType`. `adb.unlock()` chains wake → swipe up → PIN → verify, enters the PIN once, cooldown ≥10 s, failures throw without auto-retry. The ADB RSA private key and lock PIN are encrypted with Android Keystore AES-GCM on the phone — never logged, never in this repo. Authorization can only be started by the owner in Settings; an MCP call can never trigger the “allow debugging” prompt, and `adb.status` only probes the port. |
| **Built-in keyboard** | AiMe ships its own input method service. `adb.imeType(text)` temporarily switches to it to commit Chinese (or other non-ASCII) text, then switches back and verifies — no third-party ADB keyboard needed. Enable it once in the setup wizard; leaving it off affects nothing else. |
| **ADB setup guidance** | The app only ships the APK; wireless ADB debugging (5555) is opened by the user, with in-app port detection and per-brand guidance (HarmonyOS needs a Dirty2Adb-style method). Without 5555, accessibility and the managed browser still work; only unlock/sensitive-app fallback is unavailable. |
| **Agent prompt & guides updated** | The connection prompt and help guides now document the ADB fallback (`guide:adb`) and drop upstream's “cannot enter a PIN, ask the owner to unlock locally” wording. |
| **Keep-alive foreground service type** | BridgeService's foreground service type is now `specialUse\|connectedDevice`, explicitly registered on API 30+ (upstream only passed the type on API 34+, which registered nothing on older versions). Measured improvement, not a cure — see Known limitations. |
| **Managed browser kept** | Upstream's managed browser (`browser.open`, etc.) is kept in full and complements the ADB channel; neither replaces the other. |

## Security

- **The ADB channel is complete shell access.** Once enabled, any paired MCP client can run commands as shell, enter the PIN to unlock, and bypass sensitive-app protection. Only pair agents you trust, never leak tokens, and switch ADB off in Settings when you do not need it.
- The PIN and ADB private key live only in the phone's Keystore-encrypted storage; this repository contains no tokens, PINs, keys, or signing material. The build debug keystore is excluded by `.gitignore`; in-place upgrades must keep using the same signing key, so keep it safe.
- Upstream's Android Developer Verification file `adi-registration.properties` is excluded from this repository and not distributed with the source.
- Public Funnel exposes the endpoint to the internet (both modes require OAuth). Prefer a spare phone and think about what an agent can see before pairing; see upstream [docs/security.md](docs/security.md).

## Build

Requirements: JDK 25+, Android SDK `platforms;android-36` + `build-tools;36.0.0`, and Go (version in `tsfunnel/go.mod`). No NDK needed for arm64. There is no debug variant, only release builds. Details in the upstream [docs/development.md](docs/development.md).

```bash
# 1. Cross-compile the embedded server (arm64-v8a)
cd tsfunnel
CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -ldflags="-s -w" -o libtsfunnel.so .

# 2. Build and sign the APK → android-app/build/droidpod.apk
cd ../android-app
./build.sh

# 3. Install (in-place upgrade keeps settings; ADB authorization may need re-confirming, see Known limitations)
adb install -r build/droidpod.apk
```

Verify the APK with `python3 scripts/check-apk.py android-app/build/droidpod.apk arm64-v8a`.
`armeabi-v7a` / `x86_64` need NDK clang cross-compilation; see docs/development.md.

## Known limitations

- **Reachability while the screen is off (the main limitation)**: on Wi-Fi with the screen off, the connection is intermittent and slow, and knocking (retrying the connection) usually takes several tries — measured at one retry every 3 seconds, typically connecting on the 3rd–10th knock, occasionally more than a dozen, and in the extreme it may never wake. **On mobile data it basically connects on the first knock** (measured ~1.6 s), and it is noticeably faster with a proxy/VPN tunnel up. The root cause appears to be Wi-Fi sleeping with the screen off, not the app being killed: the process stays alive and this persists with battery-whitelist and startup exemptions in place. Agents should retry with a short timeout (about every 3 s) instead of one long wait; expect it to connect eventually, not instantly.
  - Already tried and ineffective / rolled back — do not retry: a Wi-Fi lock (`WIFI_MODE_FULL_LOW_LATENCY`, measured ineffective on HarmonyOS); binding the channel to mobile data while the screen is off (HarmonyOS silently drops background apps' cellular network requests after screen-off; that code has been fully removed).
- **ADB authorization may be lost on in-place upgrade**: `adb_unauthorized` has been seen after installing a new build over the old one; tap “allow debugging” again on the phone (tick “always allow”) to restore it. PIN and keyboard settings are unaffected.
- **Port 5555 must be opened by the user**: the app cannot open wireless debugging itself; after a phone reboot it must be re-enabled (e.g. re-run Dirty2Adb on HarmonyOS) or the ADB fallback is unavailable.
- **Sensitive apps like WeChat expose zero accessibility nodes**: only ADB coordinate taps plus the built-in keyboard work. To send a message, search for the contact first and then enter the chat in one continuous sequence instead of hunting through the chat list. App lock (fingerprint/face) cannot be bypassed.
- **The managed browser runs one task at a time**: `release` the old task (with its task_id) before opening a new page, or it returns busy; release it when done.
- `adb.type` is ASCII-only; non-ASCII must go through `adb.imeType`, and the input field must be focused first.
- Large file transfer (ADB sync protocol) is not implemented; small files can go as base64, APK installs use other routes.
- Internal upstream leftovers remain: log TAGs, the photo album directory name, etc. still say DroidPod. Known and not yet cleaned up.

## Documentation

| I want to… | Guide |
| --- | --- |
| Install, pair, or update | [docs/setup.md](docs/setup.md) (upstream) |
| Fix pairing, connection, or device issues | [docs/troubleshooting.md](docs/troubleshooting.md) (upstream) |
| Take over the phone or managed browser | [docs/take-control.md](docs/take-control.md) (upstream) |
| Control what agents can see and do | [docs/security.md](docs/security.md) (upstream) |
| Look up tools, selectors, and results | [docs/tools.md](docs/tools.md) (upstream) |
| Chain several steps in one call | [docs/scripts.md](docs/scripts.md) (upstream) |
| Build, test, or document | [docs/development.md](docs/development.md) (upstream) |
| ADB fallback usage | In-app `guide:adb` (help guide) |

## License

MIT License. Original copyright `Copyright (c) 2026 HyunSeob`; full text in [LICENSE](LICENSE). AiMe's modifications are also released under MIT.

The managed browser uses Cefrium (LGPL-3.0-or-later), which includes CEF and Chromium; see [third-party notices](android-app/assets/THIRD_PARTY_NOTICES.md). It embeds [Tailscale](https://github.com/tailscale/tailscale) (BSD-3-Clause). This project is not affiliated with Tailscale Inc., WeChat/Tencent, or others; product names mentioned here belong to their respective owners.
