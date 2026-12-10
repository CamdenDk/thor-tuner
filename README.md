<div align="center">

# Thor Tuner for the AYN Thor

**Full control of the AYN Thor from one app - a Magisk module, or no root at all (alpha).**<br>
CPU and GPU clocks, refresh rate, fan, speakers, both screens, the AYN button, stick lights, sleep, battery, network and storage, all managed for you.

![Version](https://img.shields.io/badge/version-4.4.5-34D399?style=flat-square)
![Root](https://img.shields.io/badge/root-Magisk%20or%20none%20(alpha)-FF453A?style=flat-square)
![Device](https://img.shields.io/badge/device-AYN%20Thor-3A3A3A?style=flat-square)
![Install](https://img.shields.io/badge/install-one%20zip-0A84FF?style=flat-square)

<a href="https://ko-fi.com/camdendk"><img src="https://ko-fi.com/img/githubbutton_sm.svg" alt="Support me on Ko-fi"></a>

[**Download**](../../releases/latest) · [What it controls](#what-it-controls) · [Benchmarks](#benchmarks) · [Features](#features) · [Install](#install) · [Credits](#credits)

<img src="docs/screenshots/app-tour.gif" alt="Thor Tuner app tour: dashboard, games, screens and keys, sleep and battery, system and maintenance pages" width="900">

<sub>The Thor Tuner app on the top screen</sub>

<br>

<img src="docs/screenshots/thor-manager.gif" alt="Thor Manager on the bottom screen during a game, showing fps, temperature, RAM, frame time, clocks and governor actions live" width="620">

<sub>Thor Manager on the bottom screen while a game runs</sub>

</div>

---

## Overview

Thor Tuner replaces the Thor's fixed performance modes, fan modes and a pile of separate tweak modules and helper apps with **one system that tunes the whole device automatically**. It watches every game frame by frame, sets clocks, refresh rate and fan to match, takes over the bottom screen, and handles sleep, battery, audio, networking and storage in the background.

Everything is on by default and every feature can be switched off in the app.

> [!IMPORTANT]
> **AYN Thor only.** Thor Tuner writes to kernel, sysfs and system settings and is built and tested only on the AYN Thor. Do not install it on other devices. It runs **with Magisk** (stable), or **with no root at all** using the Thor's built-in root service (alpha, see [Install](#install)).

---

## What it controls

| Area | What Thor Tuner manages |
|---|---|
| **CPU and GPU clocks** | Holds every CPU cluster and the GPU at the lowest clock that keeps the game smooth, learned per game. Parks unused cores, raises the memory clock only when needed. Replaces AYN's Normal / Performance / High modes. |
| **Refresh rate (Hz)** | Adaptive 60/120 Hz: 60 in menus and low-fps scenes, 120 when the game can hold it. Lock 60 or 120 per game. |
| **Fan and heat** | Its own quiet fan curve (Quiet / Balanced / Cool). Heat guard at 85 C dims the screens and trims clocks gradually instead of throttling hard. |
| **Speakers** | Louder, cleaner speaker: DSP compressor and limiter on every app, better routing and a smoother volume curve. |
| **Bottom screen** | Thor Manager live dashboard while you play, with brightness and volume sliders, or blanks the screen for games that don't use it (saves most of a CPU core). |
| **AYN button** | Short press opens Thor Manager (closing the game on AYN/Home is opt-in). |
| **Keyboard** | Thor Keys: an on-screen keyboard on the bottom screen, so typing never covers the game. |
| **Stick lights** | Ambient mode: each stick ring follows the colour of its half of the top screen. |
| **Button layout** | Nintendo layout for Nintendo emulators, Xbox/PS layout for other games, your own setting everywhere else. |
| **Sleep and standby** | Deep sleep with the lid closed (about 35 mA), lid guard, and a burn-in-safe standby screen on both displays. |
| **Battery** | Bundled Frosty suite: GMS freezing, deep doze, log killing, kernel tweaks. Per-app background battery and data control. |
| **Game priority and RAM** | Background apps pushed off the fast cores during games. RAM boost frees memory the GPU can use for heavy games and emulators. |
| **Network** | Low-latency Wi-Fi during games, TCP tuning and anti-bufferbloat queueing. |
| **Storage** | Low-latency I/O scheduler, faster reads, apps compiled while idle, monthly cache and log cleanup. |

---

## Benchmarks

Measured on one AYN Thor (Max, 16 GB) during development in December 2026. Results depend on the game, the scene and the room temperature, so treat them as examples rather than guarantees.

<div align="center">
<img src="docs/benchmarks/warframe.png" alt="Warframe login scene: stock max clocks 72 to 73 C with 3 to 4 hitches per minute; Thor Tuner Auto 60 to 61 C with 4 to 6; Thor Tuner Max 64 to 66 C with 2 to 3" width="760">
</div>

**Auto** runs about **12 °C cooler** than AYN's max-clock mode with a similar hitch rate. **Max** mode matches the smoothness of max clocks while still running about **7 °C cooler**.

<div align="center">
<img src="docs/benchmarks/sleep.png" alt="Lid closed with a game open: about 300 mA without the sleep saver, 35 mA with it" width="760">
</div>

With the lid closed the Thor actually goes to sleep: about **8x less drain**, and the game is still open when you lift the lid.

<div align="center">
<img src="docs/benchmarks/background.png" alt="Hitches per minute with heavy background load: 67 and 31 with game priority off, 12 and 11 with it on; no-load baseline 12" width="760">
</div>

Game priority keeps the game at its no-load smoothness even when background apps get busy (updates, launcher activity).

| Measurement | Without | With Thor Tuner |
|---|---|---|
| Free memory the GPU can use, Dolphin open (RAM boost) | 136 MB | 2.94 GB |
| Launcher rendering behind a single-screen game (bottom screen auto blank) | ~85% of a CPU core | stopped |
| Wi-Fi low-latency mode (on only during games) | always on: +80 mA | 0 mA outside games |
| Thor Tuner's own CPU use | - | 0.7% of one core idle, ~3% in game, ~5% with Thor Manager lit |

**Example sessions:**
- *Super Mario Odyssey* (Eden, 120 Hz with frame generation): steady 121-122 fps at 62-65 °C, 5.8-7.1 W.
- *Brawl Stars*: steady 60 fps at 45 °C with 2 mid and 1 big CPU core parked (see the Thor Manager clip above).

<sub>Hitch = a frame that takes over 1.5x the target frame time. Charts are drawn from the recorded values by `docs/benchmarks/make.py`.</sub>

---

## Features

### Performance: clocks, refresh rate, fan and heat

<div align="center">
<img src="docs/screenshots/games.png" alt="Games page: governor, refresh rate, fan and heat settings" width="820">
</div>

The **Game Governor** is a background daemon that reads real frame timing from SurfaceFlinger and tunes the hardware frame by frame, instead of pinning clocks with a fixed performance mode.

- **Frame-paced CPU/GPU clocks.** Each CPU cluster and the GPU sit at the lowest clock that still hits the game's target fps. Clocks rise immediately on lag or hitches, fall slowly, and any step that causes stutter is undone.
- **Learns every game.** Clocks, light and heavy scene levels, CPU vs GPU bottleneck and heat behaviour are saved per game and per refresh rate, so the next session starts already tuned. Emulators are tracked per ROM (Dolphin, Eden, GameNative, GameHub and DroidDeck titles each get their own profile).
- **Adaptive 60/120 Hz.** Auto runs menus and low-fps scenes at 60 Hz and switches to 120 Hz only when the game can hold it. A game that draws no more than 60 fps at 120 Hz is remembered and gets just one 120 Hz check per session (at launch, or when it resumes after it stopped drawing, e.g. after changing emulator settings) instead of repeated tries, so the screens don't blink from needless switching while you play.
- **Per-game settings** from Thor Manager: refresh rate (Auto / 60 / 120), render resolution (applied on next launch) and clock mode (Auto / Max / System, where System hands clocks back to AYN's stock profile).
- **Core parking and memory clock.** Spare mid and prime cores are parked while the frame rate holds and woken on the first late frame. The DDR floor is raised only when a busy cluster can't go any higher.
- **Quiet fan.** A custom, slewed fan curve that doesn't pulse.
- **Heat guard.** Near the limit (default 85 C) it dims both screens and the stick lights, trims clock ceilings step by step and recovers gradually once cool. Heat never changes the refresh rate.
- **Game priority.** Other apps move to the little cores at low priority while a game runs, so background bursts don't cause hitches.
- **Memory tuning.** Lower swappiness and MGLRU in game, plus an emergency background kill if memory pressure spikes.
- **Do Not Disturb** stays on.

### Screens, AYN button, keyboard and stick lights

<div align="center">
<img src="docs/screenshots/thor-manager.png" alt="Thor Manager during Brawl Stars: 61 of 60 fps, 45 C, 5.4 of 16 GB RAM, steady frame time, clocks lowered with cores parked" width="620">
<br><sub>Thor Manager mid-game: steady 60 fps at 60 Hz (auto), little/mid/big CPU and GPU clocks lowered, 3 cores parked, and the governor explaining each change</sub>
<br><br>
<img src="docs/screenshots/screens-and-keys.png" alt="Screens and keys page: bottom screen, AYN button, keyboard and stick light settings" width="820">
</div>

- **Thor Manager.** A live dashboard on the bottom screen while you play: game name, battery, power draw, FPS with 1% low and latency, temperature trend, RAM, frame-time graph, per-cluster clocks and load, and a log of what the governor is doing. Includes the per-game settings tab, plus **brightness and volume sliders** (top screen brightness and media volume) that work with or without a game.
- **Bottom screen auto blank.** Blacks out the bottom screen for games that don't use it, which also stops the launcher's bottom-screen activity (otherwise most of a CPU core). Double tap to bring it back.
- **Pause launcher behind dual-screen games.** DS/3DS games that draw on the bottom screen keep it, with the launcher paused underneath.
- **AYN button.** A short press shows or hides Thor Manager. Optional **Close the game** (off by default): an AYN press with Thor Manager off, or Home, force-stops the game you leave (never the launcher or Thor Tuner).
- **Thor Keys.** An on-screen keyboard on the bottom screen, so typing never covers the game.
- **Ambient stick lights.** Each stick ring takes the colour of its half of the top screen in real time, using under 1% of one core. Follows the system LED brightness and heat dimming, and restores your chosen colour when turned off.
- **Button layout per game.** Nintendo emulators get the Nintendo (A/B swapped) layout, other games Xbox/PS, everything else keeps your own setting.

### Sleep, standby and battery

<div align="center">
<img src="docs/screenshots/standby.gif" alt="Standby screen on both displays, slowly drifting" width="480">
<br><sub>Standby screen on both displays, drifting to protect the OLED (shown at 4x speed)</sub>
<br><br>
<img src="docs/screenshots/sleep-and-battery.png" alt="Sleep and battery page: sleep saver, lid guard and doze settings" width="820">
</div>

- **Sleep saver.** With the screen off or the lid closed: lowest clocks, parked cores, radios and sensors handled, and two known wakelock sources fixed (Qualcomm's dexopt on every screen off, and a 60 s ConnectivityService wakelock). Measured about **35 mA average with the lid closed**, with the game resumed afterwards.
- **Freeze the game when closed.** Optionally pauses the game until the lid opens.
- **Lid guard.** Goes straight back to sleep if woken with the lid closed.
- **Standby screen.** After 15 s with no input, both screens show a clock, battery and current-app face that drifts to prevent burn-in. Audio is muted, sensors go off and clocks drop to minimum. Any button or touch wakes it instantly.
- **Frosty battery suite** (bundled): deep doze, GMS service freezing, log killing, kernel and RAM tweaks, screen-off optimisation. All its settings are in the app.
- **Background apps.** Per-app control of background running and background data. Core system apps such as Google Play Services are protected, because restricting them causes restart loops.

### Audio, network, kernel and memory

<div align="center">
<img src="docs/screenshots/system.png" alt="System page: audio, network, storage, kernel and Google services settings" width="820">
</div>

- **Speaker tuning.** A DynamicsProcessing DSP (EQ, compressor and limiter) on every app, speaker routing through the primary output, and louder low-volume steps via audio policy and volume table overlays.
- **Wi-Fi low latency.** Radio power save off only while a game runs (saves about 80 mA the rest of the time).
- **TCP tuning.** Larger windows, Fast Open and MTU probing.
- **Anti-bufferbloat.** `fq_codel` queueing on Wi-Fi for low ping and jitter even while something downloads.
- **Kernel tweaks and RAM optimiser** from Frosty, plus Google tracking and telemetry blocking.
- **RAM boost for heavy games.** Bundled AynRamScript: while a listed heavy game or emulator is open it drops caches when free RAM runs low and moves memory to the zone the GPU can use, then moves it back afterwards.

All original values are backed up and restored when a feature is turned off.

### Storage, compiling and cleanup

<div align="center">
<img src="docs/screenshots/maintenance.png" alt="Maintenance page: compiling and cleaning settings" width="820">
</div>

- **Low-latency I/O.** `mq-deadline` scheduler instead of bfq, 128 KB read-ahead for faster game and ROM loading, f2fs iostat accounting off.
- **Compile when idle.** New or updated apps are compiled to `speed` while the Thor is idle and charging or above 30% battery. Optional compile right after each install.
- **Compile on little cores.** dex2oat runs on the little cores only, so compiling never heats the big ones.
- **Scheduled cleaning.** Every 30 days while the Thor sleeps: app caches (except launchers and emulator shader caches on the whitelist), crash logs, ANR traces, dropbox, thumbnails and Android's idle maintenance. A notification says what was freed.

### The app

<div align="center">
<img src="docs/screenshots/dashboard.png" alt="Thor Tuner dashboard with live temperature, power, fan, refresh rate and memory tiles" width="820">
</div>

Thor Tuner (`dev.claude.thortuner`) is a lightweight app that talks to the module through root. The module installs it, grants it root and keeps it updated.

- **Search** across every setting
- **Recommended settings:** one button (top-right of every page, tap twice) applies the developer's own tested setup for every Thor Tuner and Frosty setting. Per-game settings are never touched, and only settings that differ are changed.
- **Dashboard:** live FPS, temperature, power, fan, refresh rate, bottleneck, RAM and memory clock, 3-minute charts, clocks vs caps, running services, quick actions and the per-game learned table
- **Games · Screens & keys · Sleep & battery · System · Maintenance:** every setting, grouped by area
- **Apps:** background battery and data per app
- **Logs:** module, governor, Frosty and RAM boost logs

---

## Install

### Without Magisk - no root (alpha)

> [!WARNING]
> This path is **alpha and may not work on your unit yet** - it's built and checked but not hardware-verified.
> If it misbehaves, use the Magisk install below. Grab the APK from the
> [**4.4.6-alpha pre-release**](../../releases/tag/v4.4.6-alpha).

Thor Tuner can run on a **completely stock AYN Thor** - no Magisk, no bootloader unlock, no PC. It uses
AYN's own root service, **`pservice`** - the one behind Thor settings → Advanced → **Run script as Root**,
which runs as root the whole time the device is on. This is the same mechanism
[AynRamScript](https://github.com/asa07-salihg/AynRamScript) uses. Thor Tuner uses it two ways:

- **Root while running:** the app sends its commands to `pservice` instead of using `su`, so its buttons
  work with no root manager installed.
- **Root at boot:** `pservice` runs `/data/boot_start.sh` as root at every boot; the installer adds one line
  there to start Thor Tuner, so everything comes back after a reboot.

**Install:**

1. Download **ThorTuner.apk** from the [4.4.6-alpha pre-release](../../releases/tag/v4.4.6-alpha) and install it
   (enable "install unknown apps").
2. Open **Thor Tuner**. On first launch it unpacks the module to `/data/thor_tuner` through `pservice`, starts
   everything, and survives reboots, no manual steps.

If the app can't reach `pservice` on your firmware, use the fallback kit in
[`nomagisk/`](nomagisk/) (copy the module folder to `/sdcard/thor_tuner`, then Run script as Root →
`thor_tuner_root.sh`). Full details and the two small differences from the Magisk build are in
[`nomagisk/README.md`](nomagisk/README.md).

### With Magisk

Everything ships in **one zip**: the module, the Thor Tuner app, the governor and DSP daemons, the resource overlay, Frosty and AynRamScript. You don't need to install anything else.

1. Download `thor_tuner-4.4.5.zip` from the [latest release](../../releases/latest).
2. In Magisk, open **Modules → Install from storage**, pick the zip and reboot.
3. About 10 seconds after boot finishes, the module sets itself up:
   - installs the **Thor Tuner app** and grants it root in Magisk automatically
   - creates its settings folder (`/data/adb/thor_tuner`) from the bundled defaults
   - starts the Game Governor, Thor Manager, speaker DSP, scheduler, Frosty and RAM boost
4. Open **Thor Tuner** from the app drawer. Optional: tap **Recommended settings** at the top right (twice) to match the developer's setup.

> [!WARNING]
> Thor Tuner takes over clocks, refresh rate, fan and the bottom screen by itself. **Remove other modules or apps that control the same things first:** performance tweakers, other doze or battery modules, and separate Frosty or ClearBox installs.

**Updating:** flash the newer zip over the old one. Your settings and learned game profiles are kept, and the app updates itself when its APK changes.

**Reboot needed for:** speaker tuning and compile-on-little-cores. Everything else applies live.

**Uninstalling** through Magisk restores the stock performance mode, fan mode and refresh rate, resets per-game resolution overrides, undoes any sleep-saver changes still active, and runs Frosty's own full revert. Kernel, clock and network tweaks are runtime-only and go back to stock on the next reboot.

---

## For developers

<details>
<summary><b>Command line</b></summary>

<br>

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
| `recommended` | Apply the bundled recommended settings (`recommended.prop`, `recommended_frosty.prop`) |
| `log` / `glog` / `flog` / `rlog` | Module / governor / Frosty / RAM boost logs |

Settings live in `/data/adb/thor_tuner/config.prop` (only changed keys; defaults are in the module's `config.default`). Governor data, learned profiles and per-game settings are kept in the same folder.

</details>

<details>
<summary><b>Repository layout</b></summary>

<br>

| Path | Contents |
|---|---|
| `magisk_modules/thor_tuner/` | The Magisk module: `tt.sh` (main script), `service.sh`, `post-fs-data.sh`, `uninstall.sh`, defaults, audio overlays, fonts, bundled Frosty and AynRamScript, prebuilt `thorgov.dex`, `thordsp.dex`, `ThorTuner.apk` and `ThorConnOverlay.apk` |
| `tuner-app/` | Source for the Thor Tuner app (Java + a single `assets/index.html` UI) |
| `tools/thorgov/` | Source for the Game Governor / Thor Manager / standby / LED daemon (`ThorGov.java`) |
| `tools/thordsp/` | Source for the speaker DSP daemon (`ThorDsp.java`) |
| `tools/connoverlay/` | Source for the ConnectivityService wakelock overlay |

</details>

<details>
<summary><b>Building</b></summary>

<br>

To build the module zip, zip the **contents** of `magisk_modules/thor_tuner/` so `module.prop` sits at the root, using forward-slash paths.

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

</details>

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
- **Wayfinder** (`app.wayfinder`): the original all-in-one Thor companion app. Thor Tuner replaces its per-app performance, fan and refresh-rate profiles (Game Governor), bottom-screen blanking (Thor Manager), keyboard (Thor Keys) and speaker EQ (speaker DSP). The speaker correction curve in `tools/thordsp/ThorDsp.java` uses the same 19 EQ points as Wayfinder's speaker tuning; the DSP code itself is new. While Wayfinder is installed, Thor Tuner only turns its speaker EQ off (so the two don't stack) and gives it back on uninstall.
- **[ThorTune](https://github.com/androosio/thortune)** by androosio and the **JamesDSP** preset "Joey's Retro Handhelds": the same speaker EQ curve, used as a reference when tuning the speaker DSP.
- **SleepManager** and the **Automate** (LlamaLab) flow "AYN Thor Standby Battery Saver": lid-closed battery saving, replaced by the sleep saver

Build tools: Android `aapt2`, D8/R8, and the OpenJDK `javac` / `jarsigner`.

## Disclaimer

Thor Tuner is an independent community project. It is not affiliated with, endorsed by or supported by AYN. AYN, Thor and Odin are trademarks of their owners and are used here only to say which device this is for. All other app and project names belong to their authors. If you made one of the projects above and want the credit changed or removed, open an issue.

Use at your own risk. This changes clocks, thermal behaviour, fan control and system settings on a rooted device. It includes a heat guard and restores stock values on uninstall, but you are responsible for your device.
