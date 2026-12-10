<div align="center">

# Thor Tuner for the AYN Thor (ROOT)

**One Magisk module and one app to tune everything on the AYN Thor.**

![Version](https://img.shields.io/badge/version-4.3-34D399?style=flat-square)
![Root](https://img.shields.io/badge/root-Magisk-FF453A?style=flat-square)
![Device](https://img.shields.io/badge/device-AYN%20Thor-3A3A3A?style=flat-square)

<a href="https://ko-fi.com/camdendk"><img src="https://ko-fi.com/img/githubbutton_sm.svg" alt="Support me on Ko-fi"></a>

<img src="docs/screenshots/app-tour.gif" alt="Thor Tuner app tour: dashboard, games, screens and keys, sleep and battery, system and maintenance pages" width="900">

</div>

An all-in-one Magisk module plus a companion app for the **AYN Thor** dual-screen handheld. It replaces a pile of separate tweak modules and helper apps with one system that manages performance, heat, the fan, the bottom screen, sleep, audio, networking, storage and background apps, all controlled from a single app.

> **Root required.** Thor Tuner is a Magisk module and writes to kernel, sysfs and system settings. It is built and tested only on the AYN Thor. Do not install it on other devices.

Version: module `4.3` (versionCode 26), app `dev.claude.thortuner`.

---

## Screenshots

<div align="center">

**Standby screen**: clock on the top screen, current app on the bottom, drifting to prevent OLED burn-in (shown at 4x speed)

<img src="docs/screenshots/standby.gif" alt="Standby screen on both displays, slowly drifting" width="480">

**Dashboard**

<img src="docs/screenshots/dashboard.png" alt="Thor Tuner dashboard" width="900">

</div>

| Games | Screens & keys |
|:---:|:---:|
| <img src="docs/screenshots/games.png" alt="Games page" width="440"> | <img src="docs/screenshots/screens-and-keys.png" alt="Screens and keys page" width="440"> |
| **Sleep & battery** | **System** |
| <img src="docs/screenshots/sleep-and-battery.png" alt="Sleep and battery page" width="440"> | <img src="docs/screenshots/system.png" alt="System page" width="440"> |
| **Maintenance** | |
| <img src="docs/screenshots/maintenance.png" alt="Maintenance page" width="440"> | |

---

## What it does

### Game Governor (performance, heat and fan)
A background daemon (`ThorGov`, a dex run through `app_process`) that watches every game and tunes the hardware frame by frame instead of using fixed performance modes.

- **Frame-paced CPU/GPU clocks.** Reads real frame timing from SurfaceFlinger and holds each CPU cluster and the GPU at the lowest clock that still keeps the game at its target fps. Raises clocks immediately on lag or hitches, lowers them slowly and undoes any step that causes stutter.
- **Learns every game.** Remembers the clocks, light/heavy scene levels, CPU vs GPU bottleneck and heat behaviour per game and per refresh rate, so the next session starts tuned. Emulators are tracked per ROM (Dolphin, Eden, GameNative and DroidDeck titles each get their own profile).
- **Core parking.** Parks mid/prime cores when a cluster is idle at its lowest clock, and wakes them on the first late frame.
- **Memory bandwidth floor.** Raises the DDR floor only when a busy cluster can't go higher and fps is still short.
- **Adaptive 60/120 Hz.** Auto mode runs menus and low-fps scenes at 60 Hz and switches to 120 Hz when the game can actually hold it. Can also be locked to 60 or 120 per game.
- **Per-game settings:** refresh rate (Auto / 60 / 120), render resolution (Android game-mode downscaling, applied on next launch), and clock mode (Auto / Max / System, where System hands clocks back to the stock Odin profile).
- **Quiet fan curve.** Custom fan control with Quiet / Balanced / Cool profiles, slewed so it doesn't pulse.
- **Heat guard.** Near the temperature limit (default 85 C) it dims both screens and the stick LEDs, trims clock ceilings step by step and recovers gradually once cool. Heat never changes the refresh rate.
- **Game priority.** While a game runs, other foreground apps are moved to background CPU/IO groups so background bursts don't cause hitches. SurfaceFlinger is given a proper CPU set during sessions.
- **RAM tuning in game.** Lower swappiness, MGLRU, and an emergency background kill if memory pressure spikes.
- **Button layout per game.** Nintendo emulators get the Nintendo (A/B swapped) layout, other games get Xbox/PS layout, everything else keeps your own setting.
- **Do Not Disturb** stays on.

### Thor Manager (bottom screen)
A live dashboard drawn on the Thor's bottom screen while you play.

- Opens with a short press of the **AYN button**, or automatically for games that don't use the bottom screen.
- Shows the game name, battery, power draw, time, FPS / 1% low / latency, temperature with trend, RAM, a frame-time graph, per-cluster clocks and load, and a short log of what the governor is doing.
- Game settings tab for refresh rate, resolution and clock mode.
- **Bottom screen auto blank.** Blacks out the bottom screen for games that don't use it. This also stops the launcher's bottom-screen activity, which otherwise burns most of a CPU core. Double tap to bring it back.
- **AYN button closes the game.** A short press closes the current game (never the launcher or Thor Tuner) and dismisses the stock dashboard.
- **Thor Keys.** An optional on-screen keyboard that lives on the bottom screen, so typing never covers the game.

### Sleep and standby
- **Sleep saver.** With the lid closed or the screen off: radios, sensors and Battery Saver are handled, and two known wakelock sources are fixed (Qualcomm's dexopt-on-screen-off and a 60 s ConnectivityService wakelock, via the bundled `ThorConnOverlay` resource overlay). Measured around 35 mA average with the lid closed, with the game still resumed afterwards.
- **Lid guard.** Turns the screen off if it is on while the lid is closed.
- **Standby screen.** After 15 s with no input, both screens show a burn-in-safe clock / battery / current-game face, audio is muted, sensors go off and clocks drop to minimum. Any button or touch wakes it instantly.

### Ambient stick LEDs
The analog stick RGB rings follow the colour of the left and right halves of the top screen in real time (2 Hz capture, eased, under 1% of one core). Respects the system LED brightness and heat dimming, and restores your chosen colour when turned off.

### Audio
- Louder, cleaner speaker: a DynamicsProcessing DSP (`ThorDsp`), adjusted speaker routing and a revised volume curve (audio policy and volume table overlays).

### Network
- Wi-Fi low-latency mode during game sessions only (saves about 80 mA when not gaming).
- TCP buffer tuning, MTU probing and `fq_codel` queueing on `wlan0`. All original values are backed up and restored when turned off.

### Storage, compile and cleanup
- `mq-deadline` I/O scheduler, tuned read-ahead and f2fs iostat off.
- ART tuning: dex2oat on the little cores with speed-profile background dexopt.
- **Smart compile.** When apps change, the device is idle and the battery is fine, user apps are compiled to `speed`. Optional compile right after each install.
- **Monthly cleanup.** App caches (except launchers and emulator shader caches on the whitelist), tombstones, ANR and dropbox logs, thumbnails, and Android's idle maintenance.

### RAM boost for heavy games
Bundles **AynRamScript** (unchanged). While a listed heavy game or emulator is open it drops caches when free RAM is low and moves memory blocks to the zone the GPU can use, then moves them back afterwards. Matters when a game is near the RAM limit.

### Frosty battery suite
Bundles the **Frosty** battery saver (GMS service freezing, doze tweaks, log killing, kernel tweaks, RAM optimisation), with its settings exposed in the Thor Tuner app.

### Background apps
Per-app control of background running (battery) and background data, replacing a separate doze app. Core system apps such as Google Play Services are protected from being restricted, because doing so causes restart loops.

---

## The app

Thor Tuner (`dev.claude.thortuner`) is a lightweight WebView app that talks to the module through root (`su -c sh tt.sh ...`). It is installed and kept updated by the module itself.

Pages:
- **Search** across every setting
- **Dashboard:** live fps, temperature, power, fan, Hz and bottleneck tiles, 3-minute charts, clocks vs caps, running services, quick actions, and the per-game "learned" table
- **Games:** governor, per-game Hz, hands-off and excluded games
- **Screens & keys:** bottom screen, Thor Manager, AYN button, Thor Keys, stick LEDs
- **Sleep & battery:** sleep saver, lid guard, standby screen
- **System:** audio, network, storage, Frosty kernel settings, GMS
- **Maintenance:** compile and clean now
- **Apps:** background battery/data per app
- **Logs**

---

## Command line

Everything the app does goes through one script:

```sh
su -c sh /data/adb/modules/thor_tuner/tt.sh <command>
```

| Command | What it does |
|---|---|
| `status [full]` | Current settings and live state as JSON |
| `set <key> <value>` | Change a setting |
| `run clean \| dexopt \| trim \| relearn` | Run cleanup, compile, trim, or forget all learned game profiles |
| `list get\|set whitelist\|dexopt_exclude` | Read or replace the cache-clean whitelist / compile exclusions |
| `bg list` / `bg set <pkg> bat\|data 0\|1` | Background battery/data per app |
| `fset <KEY> <value>` | Change a Frosty setting |
| `learned` | Per-game learned profiles |
| `log` / `glog` / `flog` / `rlog` | Module / governor / Frosty / RAM boost logs |

Settings live in `/data/adb/thor_tuner/config.prop` (only changed keys; defaults are in the module's `config.default`). Governor data, learned profiles and per-game settings are kept in the same folder.

---

## Install

Everything ships in **one zip**: the module, the Thor Tuner app, the governor and DSP daemons, the resource overlay, Frosty and AynRamScript. You don't need to install anything else.

1. Download `thor_tuner-4.3.zip` from the [latest release](../../releases/latest).
2. In Magisk, open **Modules → Install from storage**, pick the zip and reboot.
3. About 10 seconds after boot finishes, the module sets itself up:
   - installs the **Thor Tuner app** and grants it root in Magisk automatically
   - creates its settings folder (`/data/adb/thor_tuner`) from the bundled defaults
   - starts the Game Governor, Thor Manager, speaker DSP, scheduler, Frosty and RAM boost
4. Open **Thor Tuner** from the app drawer. Every feature is on by default and can be switched off there.

Updating works the same way: flash the newer zip over the old one. Your settings and learned game profiles are kept, and the app is updated automatically when its APK changes.

To build the zip yourself from this repo, zip the **contents** of `magisk_modules/thor_tuner/` so `module.prop` sits at the root, using forward-slash paths.

Audio overlays and ART properties apply after a reboot; everything else applies live.

**Uninstalling** through Magisk runs `uninstall.sh`. It restores the stock performance mode, fan mode and refresh rate, resets per-game resolution overrides, undoes any sleep-saver changes still active, and runs Frosty's own full revert. Kernel, clock and network tweaks are runtime-only and go back to stock on the next reboot.

> It is designed to own clocks, refresh rate, fan and the bottom screen by itself. Remove other modules or apps that control the same things (performance tweakers, other doze/battery modules, separate Frosty or ClearBox installs) before installing.

---

## Repository layout

| Path | Contents |
|---|---|
| `magisk_modules/thor_tuner/` | The Magisk module: `tt.sh` (main script), `service.sh`, `post-fs-data.sh`, `uninstall.sh`, defaults, audio overlays, fonts, bundled Frosty and AynRamScript, prebuilt `thorgov.dex`, `thordsp.dex`, `ThorTuner.apk` and `ThorConnOverlay.apk` |
| `tuner-app/` | Source for the Thor Tuner app (Java + a single `assets/index.html` UI) |
| `tools/thorgov/` | Source for the Game Governor / Thor Manager / standby / LED daemon (`ThorGov.java`) |
| `tools/thordsp/` | Source for the speaker DSP daemon (`ThorDsp.java`) |
| `tools/connoverlay/` | Source for the ConnectivityService wakelock overlay |

## Building

The app builds without the Android SDK, using `aapt2`, `javac`, D8 (`r8.jar`) and `jarsigner`:

```powershell
.\tuner-app\build.ps1
```

It expects these in a `tools/` folder next to `tuner-app/`. They are **not** included in this repo:
- a JDK (`tools/jdk*`)
- `tools/aapt2/aapt2.exe`
- `tools/r8.jar`
- `tools/framework-res.apk`, pulled from the Thor

Signing uses `tuner-app/thor-tuner.keystore` with its password read from `tuner-app/keystore.pass`. Neither file is in the repo. If the keystore is missing, a new one is created with the password from `keystore.pass`. An APK signed with a different key can't update an installed copy, so uninstall the app first in that case.

The governor and DSP daemons build with `tools/thorgov/build.sh` and `tools/thordsp/build.sh`, against small Android API stubs included in each folder.

---

## Support

If Thor Tuner makes your Thor better, you can support development here:

<a href="https://ko-fi.com/camdendk"><img src="https://ko-fi.com/img/githubbutton_sm.svg" alt="Support me on Ko-fi"></a>

## Credits

Thor Tuner bundles these projects. Their files are included with their original licence and credits:

- **[Frosty](https://github.com/Drsexo/Frosty)** by Drsexo: the full battery-saver suite (GMS freezing, deep doze, log killing, kernel and RAM tweaks), embedded in `frosty/` and controlled from the Thor Tuner app. Licensed under **GPL-3.0** (`frosty/LICENSE`); the changes made for embedding are listed in `frosty/NOTICE`.
- **[AynRamScript](https://github.com/asa07-salihg/AynRamScript)** by asa07-salihg and AYNRAMSCRIPT contributors: the RAM boost for heavy games, bundled unchanged (v8.7) in `ramboost/` under the MIT licence (`ramboost/LICENSE`).
- **[Inter](https://github.com/rsms/inter)** by The Inter Project Authors and **[JetBrains Mono](https://github.com/JetBrains/JetBrainsMono)** by The JetBrains Mono Project Authors: the fonts used by the app, Thor Manager and the standby screen, under the SIL Open Font License 1.1 (`fonts/*-OFL.txt`).
- **[Magisk](https://github.com/topjohnwu/Magisk)** by topjohnwu: root, plus the standard module installer script in `META-INF/`.

Thor Tuner also replaces several tools, and parts of it were inspired by how they work. Their code is **not** included; the features were written from scratch for the Thor:

- **ClearBox** by FlyCome: scheduled cache and log cleaning
- **EnforceDoze**: per-app background battery and data restrictions
- **ClusterTune**: CPU/GPU clock tuning
- **DexForge**: background app compiling
- Network tweak modules: TCP and queueing tuning

Build tools: Android `aapt2`, D8/R8, and the OpenJDK `javac` / `jarsigner`.

## Disclaimer

Use at your own risk. This changes clocks, thermal behaviour, fan control and system settings on a rooted device. It includes a heat guard and restores stock values on uninstall, but you are responsible for your device.
