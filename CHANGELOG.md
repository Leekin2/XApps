# Changelog

## Unreleased

- Delegate Qualcomm "Hey Google" audio files to the root manager or its mount module. XApps no longer creates private audio mounts or watches for audio service restarts. It checks the files visible after boot before reporting the patch as active.
- Refresh changed audio files after ROM updates and keep backups outside the mounted tree. Turning DSP off still leaves the patch ready for reactivation.
- Share file and device checks across Google, Live Caption, Android Auto and opt-in Qualcomm game lists. Uninstall now checks ownership before removing roles or HotwordEnrollment updates.

## 1.0.10

### XApps & Module
- **Build 156:** Fixed "Hey Google" going silent with the screen off on Android 17 phones such as the Xiaomi 17 Pro Max. Builds 154 and 155 took away an audio file that the phone needs again whenever its audio service restarts.
- **Build 155:** Full screen AOD stays off on phones it could put into a boot loop before HyperOS 4 (#9). The store chooser opens the store you pick and leaves Xiaomi's own parts alone. Chat bubbles for all apps work again on Android 14 and later, for apps whose small window is pinned to the screen edge.
- **Build 154, new:** Screen recorder: 120 FPS, pause/resume, drawing, hidden status bar and notifications. Lock screen and AOD kits can be resized and moved, with a separate layout per clock style. Google Live Caption. A window that explains FreePPS before turning it on.
- **Build 154, fixed:** Battery use and heat, the mounts behind Chrome/Edge crashes with some mount modules, the audio file mount that Duck Detector reported as a mount leak on Android 17, the daily mobile data limit, Circle to Search vibration, notification buttons, Google Photos crashes, and several compatibility issues from HyperOS 2 to 4.1.
- **Build 152:** Fixed known bugs and a battery drain/heating issue.
- **Build 151 Hotfixes (Tablet UI & Chrome/Edge/WebView #6):** Fixed the stretched empty card height in the 2-column tablet home layout so all four XApps sections fit cleanly on screen, enabled scrolling from tablet side margins, fixed Lock Screen Kits overlapping the top status bar when scrolled, aligned top-bar back buttons across all screens, and made all root-module Qualcomm graphics/frame-interpolation properties and game-list overlays strictly opt-in (active only when Game Turbo Super Resolution is enabled on devices with native stock support, automatically cleaning leftover overlays and excluding browsers/non-game apps such as GitHub).
- **Built-in FreePPS Fast Charging:** Integrated FreePPS directly into XApps with a quick on/off toggle right next to the XApps title on the home screen (off by default). Unlocks full third-party PPS charging speeds on supported Qualcomm and MediaTek devices, reacts immediately to charger plug/unplug events with zero background polling, safely takes over any standalone FreePPS module, and preserves native Xiaomi charger handshakes.
- **Automatic Tablet Adaptation:** Automatically detects Xiaomi, Redmi, and POCO tablets during installation and inside the app so features without matching tablet hardware (such as mobile network options, NFC Wallet, or OLED Always-on Display) are cleanly tucked under a collapsible "Unsupported on this device" section instead of showing broken options. Phones continue to receive the full XApps feature set with zero filtering. Also adds a responsive 2-column tablet layout and brings Lock Screen Kits and lock screen blur unlocks to LCD tablets.
- **HyperOS 4.1 (Android 17) & Global/EEA Compatibility:** Expanded compatibility for HyperOS 4.0 and 4.1, Xiaomi 18 Pro Max (CN and EEA Global), and Xiaomi Pad 9 Pro Max, including dedicated hardware protection for Xiaomi XRING and MediaTek devices. Includes official Google/EEA permissions and configurations (such as Find My Device Network and OEM Google Lens support), prevents duplicate system apps on Global ROMs, waits safely for device unlock before migrating old app settings, and bundles full license and attribution notices inside the release ZIP.
- **App Experience & Backup:** Added direct GitHub and Telegram links on the home screen, improved light/dark theme contrast, made settings backup and restore cleanly skip unsupported options on tablets, and ensured cross-section features (such as HyperOS Settings entries and Always-on Display step permissions) keep working even if another XApps section is switched off.

### XGoogle
- **Google Text-to-Speech (TTS):** Added a new toggle to route system text-to-speech through Google Speech Services instead of Xiaomi's built-in engine, while respecting any third-party TTS engine you explicitly select.
- **Hey Google & Bluetooth Call Stability:** Added call and Bluetooth audio protection so screen-off hardware "Hey Google" cleanly pauses during phone calls and Bluetooth headset use instead of dropping calls or getting stuck offline. Also improved audio patching safety and hardware voice-detection status reporting on Android 17.
- **Google Wallet, Lens, Assistant & Quick Share:** Fixed opening Google Wallet from the lock screen with a double press of the power button, fixed Lock Screen Google Lens Talk sessions, allowed Camera Lens and Lock Screen Lens shortcuts to work independently of the main Lens toggle, improved Circle to Search and Assistant reliability (including POCO Launcher and Second Space), fixed Quick Share Downloads chooser handling, and improved Google Passkey support on Global ROMs, Dual Apps, and Work Profiles.
- **Google Photos:** Fixed critical issues in the unified Google Photos module affecting Video Boost routing, cache cleanup, Storage Reclaim scanning and auto-exclusions, Safe Mode protection, and cloud photo metadata loading.

### XSecurity & XAod
- **Network Acceleration for All Apps + Search:** New toggle unlocking every installed app inside Settings -> Network acceleration with smooth scrolling and a built-in search bar.
- **Xiaomi Backup Search:** New optional toggle adding a live search bar to Xiaomi Backup & Restore app lists without affecting app selections or backup totals.
- **Google Search from Home Screen:** New optional toggle redirecting the HyperOS Home screen search gesture to Google Search, including on HyperOS 4's native launcher.
- **Night Eye Protection:** New optional toggle unlocking HyperOS's ambient-light Night Eye Protection feature.
- **Game Turbo & Frame Rate Stability:** Separated Super Resolution / Frame Interpolation from GPU Tuner settings, stopped Smart Frame Rate from auto-enabling or halving frame rates at 60 Hz, prevented background service restarts and active game-list resets during gameplay, cleared per-game enhancement state when games are uninstalled, and safely quarantined unsupported XRING and MediaTek hardware.
- **5G SA VoNR, Calls & Messages:** Fixed **VoNR** status bar icons showing as **HD+** or VoLTE on 5G SA networks (including Global/EEA ROMs and HyperOS 4.1 stacked dual-SIM icons), fixed dual-SIM Backup Calling slot detection, tightened OTP auto-copy matching, fixed Messages Yellow Pages compatibility on HyperOS 4.0 and 4.1, and blocked EU/EEA sound-dose volume reductions when high-volume warning removal is enabled.
- **Keyboard, Flagship Mode, Themes & Privacy:** Fixed Xiaomi's enhanced bottom keyboard toolbar loading on Global/EEA ROMs and tablets, restored Flagship mode compatibility on Android 17 while keeping your real device frame in Screenshot, added EEA Global Theme verification support, fixed Anti-Peep face enrollment and tablet preview orientation, improved Find Device Google Map tile loading and idle battery usage, fixed 2-column Sidebar padding, and isolated individual features so one error cannot disable others.
- **Always-on Display & Step Counter:** Bridged HyperOS's built-in AOD step counter directly to the phone's hardware step sensor so it works reliably with the Google Play (Global) version of Mi Fitness without CN Mi Health, preserved daily steps across reboots and midnight rollovers, improved standalone XAod permission handling on Android 17, fixed AOD edge-glow timing and darkness-sensor battery drain, and fixed scrambled Lock Screen PIN layouts on tablets and landscape screens.

### XNotify
- **Music Island Live Audio Sync Overhaul:** Rebuilt real-time music spectrum sync to follow the active music player directly, stay idle instead of falling back to a generic wave animation when volume is 0 or muted, recover cleanly after silent intros, buffering, or Bluetooth/USB/speaker output switches without freezing, and refresh album-art bar colors in real time.
- **Charging Island, Cross-Device & Settings:** Reduced UI stutter during live charging animations and fixed remaining-time display glitches, fixed a HyperOS Settings crash when using third-party keyboards, expanded Distributed Files and tablet remote-control support across HyperOS 4.0 and 4.1, fixed Turkish character search in the tablet app picker, and improved local-network icon transfer reliability.

## 1.0.9

### XGoogle
- Unified Google Photos unlimited backup & device spoofing with per-feature toggles, folder backup support, Android 15–17 compatibility, and translations in 11 languages.
- Added a dedicated "Hey Google" hardware DSP toggle with more reliable boot-time DSP detection and foreground-safe refresh so active Google, Gemini, or file picker sessions are never interrupted.
- Fixed Gemini non-image file uploads (such as `.txt` and documents) on CN HyperOS: Google, Gemini, and the system file picker are now kept exempt from background-start blocks, Doze restrictions, and HyperOS background freezing, and open the standard document picker instead of redirecting to File Manager.
- Fixed Google Wallet lock-screen unlock behavior, improved multi-user support, and added support for opening the LSPosed 2.x parasitic manager.
- Resolved Google Passkey compatibility (#3) and power-key double-press triggering Smart Cards instead of Google Wallet on CN HyperOS 3 (#2).

### XSecurity & XAod
- Added **Backup Calling** (Cross-SIM Wi-Fi Calling) support with HyperOS Mobile Network toggle unlock and modem/IMS sync (off by default).
- Added **Anti-Peep** privacy protection, **Live Network Speed** indicator, **Bubbles for all apps**, a **2-column plain sidebar** with 2×2 quick tools, **3D home screen cube** effect, and live **Video toolbox** heads-up mode switching.
- Improved reliability and security across Lock Screen Kits, Core Patch installation/signature toggles, Daily Data Limit reset handling, Anti-Peep camera orientation/lifecycle, and Always-on Display darkness timeout preservation.

### XNotify
- Applied the extra action-button spacing only to floating pop-up notifications instead of every notification in the shade, added padding to the inline reply box, and removed empty collapsed thumbnail strips (#1).
- Secured local-network icon transfers with authenticated tokens and package filtering, and fixed stability issues in the live charging island, music spectrum island, particle clear animation, inline replies, and HyperOS Settings entries.

### XApps & Module
- Removed all runtime bind-mounts from live game whitelist syncing (clean atomic overlay with safe locking and zero leftover mounts).
- Hardened internal module settings access checks and APK signature verification before root scope updates.
- Improved settings backup/restore handling, per-switch rollback tracking, and optional custom release signing support.

## 1.0.8

- XGoogle: real screen-off hardware DSP "Hey Google" (`trusted_hotword_dsp`) on Qualcomm HyperOS CN ROMs across all languages, with automatic ADSP TFLM op detection (`SignalFramer` vs native `Framer`), SukiSU/KernelSU unmount-proof hotword enrollment and shared library staging, and HyperOS PAL `resourcemanager*.xml` patching.
- XGoogle: graceful process restart for Google App, Phone, Updater, and PowerKeeper so Assistant, power button, and Hey Google stay connected; full Google privileged permission allowlist and clean uninstall restoration (lock screen device controls, Android Auto role, and wallet shortcut).
- XSecurity: live Qualcomm GPP hardware Super Resolution & G-FRC+ Frame Interpolation game whitelist sync (with strict sender UID validation, game-only filtering, atomic foreground exit guard, and OTA stock list refresh) verified on both phones and HyperOS tablets.
- XApps: backup/restore now preserves device-local state (`companion_ready`) and syncs HyperOS root key settings; improved Flagship mode scope and Android 17 compatibility, deferred Security Center heads-up & daily data limit startup, and safer lock screen kit launching.
- XGoogle: a separate switch controls whether XApps mounts its Google app copy as a system app. It takes effect after reboot and keeps the saved APK and splits available for re-enabling.

- XGoogle: with the Google Wallet switch on, a double press of the power key also opens Google Wallet when HyperOS would open Smart Cards (com.miui.tsmclient), as on HyperOS 3 (issue #2).
- XNotify: new "Particle clear animation" switch (off by default). Clear all dissolves the notification cards into drifting particles, then the shade closes as before.
- XNotify: adds "Notification extras" inside HyperOS Settings → Notifications & Control center, adds "Always-on display extras (XAod)" and "Lock screen kits" inside HyperOS Settings → Always-on display & Lock screen, and groups XNotify settings into Notification shade, Super Island, and Other Xiaomi devices.
- XNotify: new "Live charging power on the island" switch (off by default). The charging island shows the power going into the battery right now, updated every second, and a wired island stays up for 10 seconds.
- XNotify: new "Music island follows the song" switch (off by default). The music island bars move with the song playing, in the album art colours.
- XNotify: settings texts translated into Russian, Spanish and Chinese.
- XSecurity: "Keep maximum refresh rate" now also stops PowerKeeper lowering the rate when you switch apps, not only for games.
- XSecurity: new switches, all off by default: no refresh rate drop when the phone is hot (a 60 Hz cap stored earlier is ignored too), no Joyose frame rate cap in games, no CPU cap in Battery Saver, key task boost (devices with SchedAssi), and the PowerKeeper *#*#76937#*#* menu on stable builds.
- XSecurity: closes a PowerKeeper test hook that let any app point PowerKeeper's cloud settings at another server. Always on while PowerKeeper is in the scope.
- XSecurity: new Security Center switches, all off by default:
  - Keep the security score at 100.
  - Charge limit: battery protection and smart charging stop at a level you choose (60-100%) instead of 80%.
  - No heads-up notifications over a full-screen video while the video toolbox is on.
  - Game toolbox: a Block shade button, playback controls for the song playing, and a summary after each game (play time, battery used, peak temperature).
  - App info: install and update dates, split APKs, signature, granted permissions, activities (tap to open) and an APK backup to /sdcard/Security.
  - App manager: batch force stop, clear cache, disable or enable.
  - App info always offers the MIUI permission editor.
  - Battery protection page: live current, voltage, power and time to full, and a daily health history.
  - Security settings: crash logs (user apps, system apps, system and boot), readable and copyable.
  - Sidebar: clipboard history (last 50 texts, pin and delete; sensitive copies are never kept) and a two-column sidebar with screenshot, screen recording, clipboard and Circle to Search on top. Each tool closes the sidebar first, so it is never in the screenshot, recording or Circle to Search; the clipboard list opens above it with one short line per entry; the panel is always wide enough for two columns, also after the Security app restarts.
  - Hidden Security Center features organized in six groups: Game Turbo tools, video toolbox, call toolbox, battery and performance modes, system features, and suggestions and ads off.
  - Game & video toolbox frosted glass blur and per-app daily mobile data limit (MB quota with notify / restrict until midnight) plus enhanced daily data calculation.
- XSecurity: new "Enhanced keyboard toolbar" switch (off by default) in Permissions & system. Unlocks Xiaomi's bottom keyboard bar (clipboard, phrases, keyboard switcher) for Gboard and other third-party keyboards with the Android 15+ bottom-inset fix, and natively unlocks HyperOS's own full-screen keyboard & theme options inside HyperOS Settings → Languages & input.
- XSecurity: the FPS switches are together in the Games section.
- XSecurity: two new optional Core Patch switches (off by default, System Framework scope + reboot): "Remove APK protection (ApkProtectionRemove)" (skips full `verifySignaturesInternal` and scheme/compat restrictions) and "Disable APK signature verification (HyperOS)" (adds HyperOS `PackageManagerServiceImpl.verifyIsolationViolation` / `canBeUpdate` bypass and install-flow signature verification bypass).
- XAod: new separate Always-on display panel on the XApps home screen (com.miui.aod / System UI plugin), all off by default: grayscale AOD, lunar date in every language, all lock screen editor templates, full screen AOD, flagship effects, auto off timer, battery cutoff, off in darkness or a pocket, burn-in shift interval, notification edge glow with a colour, charging info with its position, now playing, screen state while the AOD shows, smart AOD with the light and proximity sensors, and extra AOD features (step counter, AOD wallpaper, video depth wallpapers and more).
- XAod: lock screen kits: glass gauges under the lock screen clock (date, temperature, alarm, battery, sunrise and sunset, UV, air quality, steps, and wide device battery and earbuds kits). Long-press the lock screen and open Customize: the kits show in the editor preview; (−) removes a kit, a tap opens the "Add kit" sheet, a long press then a drag up or down places them and a drag sideways reorders them. They can also be edited from Settings → Lock screen → Lock screen kits. Notifications move below the kits, the kits hide on the PIN screen and when the phone is unlocked, and they can also show on the AOD. They replace the old text row at the bottom of the AOD and lock screen.

## 1.0.6

- XSecurity: optional Video toolbox music recognition shortcut for compatible Mi Music builds.
- XSecurity: optional display refresh rate lock.
- XSecurity: optional Game Center promotion and booster offer removal.
- XSecurity: theatre mode, Dolby, MEMC, super resolution, contour enhancement and video temperature control have separate switches. Existing video settings still apply until individually changed.
- XSecurity: screen-off video sound is controlled by its own switch. Game Turbo extras no longer override its device flag.
- XNotify: the notification receive screen finds the device manager on MiLink 18.2.4 as well as older builds.
- XGoogle: the scope status explains why Google Play services and Google Services Framework are optional Timeline scopes.
- XSecurity: optional one-time approval for Xiaomi app-to-app launch prompts, off by default. File-sharing and other permission prompts are excluded.
- New XSecurity section: Privacy, four switches, all off by default: stop carrier data collection, stop China Telecom device registration, stop MiSight uploads, and give the ad service no app usage data. Each needs its app approved in the LSPosed scope.
- XGoogle: the Talk and Create entries in Google Lens are back on newer Google app versions (17.70 to 17.73).
- New XSecurity switch (experimental, off by default): Call noise reduction. Shows the Noise reduction button in the call toolbox; it only has an effect on devices whose audio hardware supports it.
- New XSecurity fix, on by default: floating windows work while Google's motion cues are on. Their bar (move, close, menu) ignored every touch because HyperOS counted the motion cues overlay as a full-screen touch-blocking area.

## 1.0.5

- New XSecurity switch: Video sound with screen off. Shows this video toolbox shortcut on Global ROMs and on devices where Xiaomi hid it, when the system supports it. Off by default.
- Extend Unlock: the lock screen now takes the trusted state straight from Android instead of working it out itself. Before, a short moment after the lock screen appeared could count as unlocked.
- Clock seconds: the time no longer shows a wrong minute for a moment when the minute changes, a clock that also shows the date gets the seconds after the time, and the clock is not refreshed while the screen is off.
- Google map: when the Google layer can't be added, Baidu's map comes back with its logo and the chosen map type instead of an empty map.
- Moving from the old XGoogle, XSecurity or XNotify apps: an old app that is kept because its settings could not be copied is now switched off in LSPosed, so it doesn't run next to XApps.
- Removing the module now also resets the power key double press when Google Wallet was chosen from the power key screen.
- A clearer message when the Extend Unlock page can't open.

## 1.0.4

- New XSecurity switch: seconds on the status bar clock (HH:MM:SS). Off by default.
- New XSecurity switch: Extend Unlock (Smart Lock). Brings back Google's feature that keeps the phone unlocked with a device or place you trust. Off by default.
- Moving from the old XGoogle, XSecurity or XNotify apps: an old app is no longer uninstalled when its settings could not be copied, so they are not lost. XApps tells you to remove it by hand.
- Removing the XApps module now puts the double press of the power key back if it opened Google Wallet.
- Google Wallet is no longer added to the LSPosed scope automatically. You are asked when you turn its switch on. If it is already ticked and you don't use it, untick it in LSPosed.
- Find Device: refreshing one device no longer delays refreshing another, and a failed refresh can be retried right away.
- Find Device: Route now opens Google Maps directly. Without Google Maps, it asks which map app to open.
- New XSecurity switch (experimental): Google map. The map inside Find Device shows Google's map, without Baidu's labels and logo. Off by default.

## 1.0.3

- Find Device fix: now really on by default. In 1.0.2 it stayed off until you turned it on in XSecurity. If you turned it off in 1.0.2, turn it off once more.
- Find Device: the refresh button now asks the other device for its location directly, so it updates without playing the alarm.

## 1.0.2

- **Find Device fix (XSecurity, on by default):** your device's street address reaches Xiaomi's server, so [i.mi.com/find](https://i.mi.com/find) and your other Xiaomi devices show it, usually in 5-10 seconds, even while the app is closed. Works worldwide. Also gives the right location on devices without GPS, keeps device icons in the right place on the map, makes the remote alarm work in every system language, and lets Route pick a map app.
- Camera: the Google Lens button is now found by scanning the app, so it survives camera updates.
- XApps can hide its home screen icon.
- XSecurity: optional switches to remove the high volume warning and to shorten the default notification vibration (both off by default).

## 1.0.1

- Fixed: if the module's `module.prop` was cut short (for example by a crash while it was being updated), the mount module skipped XApps, so Google stopped being a system app, Hey Google stopped working and Google kept asking for the microphone. `module.prop` is now always rebuilt from a clean copy.
- Version code raised to 141, so LSPosed shows XApps as an update to XGoogle, XSecurity and XNotify.

## 1.0

First release: XGoogle 1.4.0, XSecurity 1.8 and XNotify 4.0 in one app and one root module.

- One LSPosed module, `io.github.leekin2.xapps`. Each part (XGoogle, XSecurity, XNotify) has its own switch on the home screen; a part that is off is never loaded and hooks nothing. Switching takes effect after a reboot.
- Each part keeps its own settings screen, opened from the home screen.
- One root module, `xapps` (KernelSU, Magisk, APatch). Flashing it:
  - installs the XApps app,
  - enables XApps in LSPosed and ticks its scope (only the apps that are installed),
  - copies the settings of the separate XGoogle, XSecurity and XNotify modules, then uninstalls them (and XReply),
  - puts XGoogle's system parts in place (Google as a system app, Hey Google components, Android Auto, calendar sync, Google permissions). This replaces the separate `xgoogle_companion` module, which is removed on the next reboot; your power key and navigation handle choices are kept.
- Without the Google app the root module still installs; only the Google parts are skipped.
- Removing the root module removes the app and puts the power key and navigation handle choices back.
- Home screen in Turkish, English, Spanish, Russian and Chinese.
