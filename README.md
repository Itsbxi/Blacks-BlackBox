# LainBox Virtual - [▣] ᚠᛟᚱᚲ

Android app virtualization fork (formerly Blacks BlackBox) focused on modern Android compatibility and practical validation workflows.

**In short**: Android 14+ support, Android 16 network/compat hardening, TikTok/Toki support, device/SIM/network spoofing, optional Tor/proxy routing, QoL improvements, and slight privacy hardening!


## Why this fork? + Scope

I made this fork to make the apps I actually care about usable in a virtualized setup.

- Priority targets: LainBox Virtual working in Work Profile + Instagram and TikTok support

- Not everything works yet (and it might never fully do). This fork is deliberately focused on apps I use.

- I *might* take requests if an app is genuinely needed.
- No game support for now (it’s a whole different level of work).


## Changes vs BlackBox & NewBlackbox

- Work profiles now work 100% in my validation path

- Work-profile-aware smoke tooling available (see smoke_install_launch.sh) that targets the correct Android user/profile and produces logs + screenshots.
- This was necessary because the old workflow was painful: install host → install target inside → debug one issue → repeat... (Super Annoying)

- Android 14+/16 compatibility hardening via additional/updated system-service hooks (e.g. Credential Manager, IME/InputMethodManager, telephony registry)

- Per-profile device and SIM spoofing, including country presets, carrier details, and virtualized telephony identifiers

- Built-in Modern LSPosed module manager with validated background imports, per-user/per-app scope, restart actions, searchable logs, and JSON settings backup/restore. Imported module APKs are not included in settings backups.

- Per-app Virtual Root (`su`) compatibility control that routes shell commands inside the sandbox without requiring host-device root. Virtual apps share the host UID: `id` continues to report that UID, and a grant is not privilege escalation or UID isolation.

- GitHub Actions signed release APK builds with downloadable artifacts

- Privacy-first behavior tightened in PackageManager surfaces, with an explicit opt-in compatibility fallback toggle (`host_signing_fallback`)

- TikTok cloned from installed apps no longer gets stuck loading; LSPosed/virtual-root hooks are gated to opted-in apps to avoid TikTok regressions

- Built-in Toki features for TikTok (no separate module to clone/import/scope): feed filters, auto-scroll, background audio, clean layout, author region, comment translation, and region hiding with SIM/language/timezone/GPS presets. Enable them in Toki settings, then restart TikTok inside LainBox Virtual. Toki discovers its patch points in the installed TikTok build itself (strict + relaxed signature/string/call fingerprints and structural model profiles, cached per TikTok build), so TikTok updates rescan automatically; a feature that cannot be identified safely stays off and logs why instead of guessing.

- Legacy Xposed module support alongside modern LSPosed modules, with auto-registration of cloned/imported modules (default disabled) and per-app module loading fixes

- Per-app Virtual Shizuku simulator (opt-in; restart the app after toggling)

- Network identity controls: fake local IP/gateway/DNS, proxy routing, timezone/locale spoofing, and optional built-in Tor routing. Proxy/Tor routing is fail-closed where configured, but applies to HTTP/HTTPS and Java sockets — native code, UDP, and QUIC/HTTP3 may bypass it. Tor is slow and some apps (including TikTok) may block Tor exits.

- Material You / Material 3 UI refresh with Auto/Light/Dark theme (system default), dynamic color, motion, and M3 loading screens

## Changelog
### 19.12.26 - Renamed to LainBox Virtual

The app is now called **LainBox Virtual**, with a new launcher/splash icon. The package name is unchanged, so this installs as an update over Blacks BlackBox and keeps existing data. Upstream BlackBox/NewBlackbox credits and internal code names are unchanged.

### 16.12.26 - TikTok fix, built-in Toki, Tor/proxy routing, and Material You

Merged `fix/tiktok-stuck-loading` into `main`. TikTok cloned from installed apps should no longer get stuck loading, and LSPosed/virtual-root hooks are now gated to opted-in apps.

Added built-in Toki features for TikTok, so there is no separate module to clone, import, or scope: turn on the master switch in Toki settings, pick features, then restart TikTok inside LainBox Virtual. Includes feed filters, auto-scroll, background audio, clean layout, author region, comment translation, and region hiding.

Also added legacy Xposed module support, auto-registration of cloned/imported modules, a per-app Virtual Shizuku simulator, fake local IP/proxy/timezone/locale controls, optional built-in Tor routing, and a Material You / Material 3 UI refresh.

Network caveat: proxy/Tor routing covers HTTP/HTTPS and Java sockets; native code, UDP, and QUIC/HTTP3 may bypass it. Fake local IP alone does not hide your public IP or country from servers.

### 08.12.26 - SIM/carrier spoofing and APK builds

Extended Device Spoofing with optional SIM and carrier values: country presets, SIM/network country ISO, MCC+MNC, carrier name, SIM state, IMSI, ICCID, and phone number. Virtualized telephony and active subscription info calls return the configured values when SIM spoofing is enabled.

Added a GitHub Actions workflow that builds the debug APK on pushes to `main` and uploads it as the `Blacks-BlackBox-debug-apk` artifact.

### 09.12.26 - Virtual su and module-manager hardening

The native `execve` hook checks the su executable before consulting a cached atomic virtual-root flag; it never attaches to the VM or calls Java from the exec hook. Root-setting changes are broadcast to running virtual-app processes. The `su` shim supports command mode, optional user selection, version flags, and `--mount-master` compatibility, but always executes with the virtual app's own UID. `id` therefore reports the app process UID, not UID 0; a disabled virtual-root setting blocks `su` instead of falling through to a host binary.

Module APK imports now require module metadata and an entry list, reject malformed scope package names, and report actionable import errors. Repeated module-load failures are isolated and disable that module after three failures, with the last failure reason visible in the module list. Module imports and manager list queries run off the UI thread.

Virtual su now supports per-user/app timed grants, approval prompts, capped audit logs, optional notifications, and a manager with search, filters, request history, and revoke controls. The module manager adds per-user/per-app scope controls, app restart, filtered/copyable/exportable logs, and versioned JSON settings backup/restore. Backups restore settings for modules already imported; APKs remain separate. The manual Android workflow produces signed release APKs.

### 10.05.26 - 4.71 Update: .apks support and gallery reworked and updated slightly

#### Gallery . ݁₊ ⊹ . ݁˖ . ݁
Gallery preview now exposes a ```Share to app``` sheet inside Black's B-Box. Images and videos are shared as URIs, and the selected app is started with temporary read permission when it supports the content type.

#### APKS / Split APK install
Added support for installing `.apks` bundles inside Black's B-Box.

If you have a split APK bundle, rename it to `.apks` and install it from inside Black's B-Box through the normal import flow.
### 30.03.26 - 4.6 Update: Freezing, Device Spoofing, and Media Sharing

#### Gallery . ݁₊ ⊹ . ݁˖ . ݁
Added a ```Send to BlackBox Gallery``` share target that lets users send photos and videos from the phone’s gallery into the virtualized B-Box.

Also includes a barebones gallery app inside Black's B-Box. It even plays videos!
Barebones, but it works!

#### Freeze ₊˚｡⋆❆⋆｡˚₊

Added a freezer button that lets you instantly freeze and kill a running app.

Ending Instagram doomscrolling with a single click. It is satisfying to do to be honest.
>Settings -> ```Freeze App instantly```

Also added an auto-freeze feature that can automatically freeze apps when you leave BlackBox.
>Main view -> Snowflake button

Lastly you can choose per app whether it should be excluded from auto-freeze, so selected apps stay running while everything else is frozen automatically. A bit janky, but it works.

>Enable auto-freeze -> Long-press app in Black’s B-Box -> ```Freeze Options```

#### 𝔻𝕖𝕧𝕚𝕔𝕖 𝕊𝕡𝕠𝕠𝕗𝕚𝕟𝕘

Added device spoofing, so apps inside BlackBox can see a custom device model, manufacturer, and Android ID.
>Main view -> More options menu -> ```Device Spoofing```
---
#### 
### 27.03.26
Brave Browser now runs inside Black’s B-Box on Android 16 (launches successfully and reaches the home/new-tab screen).

## Current status

- Builds successfully with `:app:assembleDebug`
- Targets physical ARM64 devices as the primary test path
- Smoke install+launch flow validated for main + work profiles
- VPN mode intentionally disabled on Android 14+ until full forwarding is implemented, it was simply not working
- TikTok/Toki, Tor/proxy routing, Virtual Shizuku, and legacy Xposed support are newer and still need broader device validation


## Project goals (maybe)

- Improve Android 14+/16 app compatibility (system-service enforcement + crash fixes)
- Keep validation practical: smoke install/launch runs that produce logs + screenshots
- Support both main profile and work profiles (multi-user aware)
- Prefer privacy-first defaults, with explicit opt-in compatibility fallbacks when needed


## Quick start

```bash
./gradlew :app:assembleDebug

bash tools/smoke_install_launch.sh \
  --serial YOUR_DEVICE_SERIAL \
  --android-user-id 0 \
  --user-id 0 \
  --package-name com.instagram.android \
  --minutes 1 \
  /path/to/APK.apk
```

## Credits

- Itsbxi - Fork maintainer; Android compatibility work, device/SIM spoofing, and APK build workflow
- Black00Z - Blacks BlackBox
- ALEX5402 - NewBlackbox
- asLody - VirtualApp
- didi - VirtualAPK
- jmpews - Dobby
- hexhacking - xDL
- CodingGay - BlackReflection
- tiann - FreeReflection

Made with (a lot of) Legacy Code and AI.
