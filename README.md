<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/Thor%20Tuner.gif">
  <img src="docs/Thor%20Tuner%20Dark.gif" alt="Thor Tuner for the AYN Thor">
</picture>

# Thor Tuner

**The AYN Thor, tuned by itself.**<br>
One app that runs clocks, refresh rate, fan, both screens, sound, sleep and battery for every game you play.

![version](https://img.shields.io/badge/version-6.2.0-34D399?style=flat-square&labelColor=19191B)
![device](https://img.shields.io/badge/device-AYN%20Thor-F4F4F5?style=flat-square&labelColor=19191B)
![root](https://img.shields.io/badge/root-not%20needed-34D399?style=flat-square&labelColor=19191B)
![Magisk](https://img.shields.io/badge/Magisk-optional-F4F4F5?style=flat-square&labelColor=19191B)
[![Stars](https://img.shields.io/github/stars/CamdenDk/thor-tuner?style=flat-square&labelColor=19191B&color=F4F4F5&label=stars)](https://github.com/CamdenDk/thor-tuner/stargazers)

<a href="https://ko-fi.com/camdendk"><img src="https://ko-fi.com/img/githubbutton_sm.svg" alt="Support me on Ko-fi"></a> <a href="https://buymeacoffee.com/camdendk"><img src="https://cdn.buymeacoffee.com/buttons/v2/default-yellow.png" alt="Buy Me a Coffee" height="30"></a>

<a href="../../releases/latest"><img src="docs/design/btn-apk.png" alt="Download the app: stock Thor, no root, one APK" width="330"></a>&nbsp;&nbsp;<a href="../../releases/latest"><img src="docs/design/btn-magisk.png" alt="Download the Magisk module, for Thors that already use Magisk" width="330"></a>

[Overview](#overview) &nbsp;·&nbsp; [The app](#the-app) &nbsp;·&nbsp; [Thor Manager](#thor-manager) &nbsp;·&nbsp; [Apps and Guide](#apps-and-guide) &nbsp;·&nbsp; [Benchmarks](#benchmarks) &nbsp;·&nbsp; [Features](#features) &nbsp;·&nbsp; [Install](#install) &nbsp;·&nbsp; [Credits](#credits)

<img src="docs/design/hero.gif" alt="Both screens of the AYN Thor: the Thor Tuner app on the top screen moves through Home, Performance, Display, System theme, System, Storage and Controls while the remote on the bottom screen follows" width="1000">

<img src="docs/design/stats.png" alt="Measured results: 12 degrees cooler in games (Warframe, against max clocks), 8x less drain asleep (35 mA), 3 to 5x fewer hitches with busy background apps, and 2.9 GB free for the GPU in Dolphin instead of 136 MB" width="1000">

<sub>Measured on one AYN Thor in December 2026. See <a href="#benchmarks">Benchmarks</a> for how.</sub>

</div>

## Overview

Thor Tuner replaces the Thor's fixed performance and fan modes, and a pile of separate tweak apps, with **one system that tunes the whole device by itself**. It is on from the start, and every feature can be switched off.

- **Cooler and quieter games.** Every game runs on the lowest clocks that keep it smooth, learned per game.
- **Full speed while loading.** Clocks open up while a game, a level or an app loads, then go back to automatic by themselves.
- **The right refresh rate.** 60 or 120 Hz picked live and locked, so nothing flickers between the two.
- **A useful bottom screen.** Live stats, per-game settings, your apps, a guide for the game, a minimap from the top screen, or simply black.
- **Real sleep.** About 35 mA with the lid closed, and your game is still there when you open it.

| | **Thor Tuner** | **Thor Manager** |
|---|---|---|
| **Where** | The app on the top screen, with a remote on the bottom one | The dashboard on the bottom screen while you play (AYN button) |
| **What for** | Settings for the whole Thor, history, health, updates | Live stats and the settings of the game you are in |

> [!IMPORTANT]
> **AYN Thor only.** Thor Tuner writes to kernel, sysfs and system settings and is built and tested only on the AYN Thor. Do not install it on other devices.

<br>

## The app

Every setting for the whole Thor, in plain words, with a **Recommended** button that applies the developer's tested setup.

<div align="center">

<img src="docs/design/app-2.png" alt="Four app pages: Home with the temperature ring and gauges, Performance, System theme and System" width="1000">

</div>

- **History:** every session recorded by itself, with frame rate, 1% lows, temperature, power and a report with charts.
- **Health:** every part shown as working or not and why, with one-tap repair.
- **Gallery, Apps and search:** your captures, per-app background limits, and a search across every setting.
- **One-tap updates** from GitHub, inside the app.

<details>
<summary><b>More pages</b></summary>

<br>

<div align="center">

<img src="docs/design/app-more.png" alt="Six more app pages: Display, Controls, Battery, Network, Storage and Privacy" width="1000">

</div>

</details>

**[Everything in the app](docs/FEATURES.md#the-app)**

<br>

## Thor Manager

Press the **AYN button** in a game and the bottom screen shows how it runs and what the governor is doing. Every setting you change is saved for that game.

<div align="center">

<img src="docs/design/manager.gif" alt="Two bottom-screen views during Megabonk: Thor Manager moving from live stats through its Performance, Display, Lights, Controls, Audio, Power and Capture tabs, and Top screen views showing parts of the top screen live" width="1000">

</div>

- **Live stats:** frame rate with 1% low, temperature, RAM, frame times, clocks, and each change the governor makes.
- **Game settings:** frame rate, frame generation, resolution, brightness, 20 screen filters, stick lights, turbo, gyro aim, fan and power limit.
- **Top screen views:** put a minimap, health bar or inventory on the bottom screen, and touch it to play there.
- **Game tools:** pause any game, take screenshots of both screens, and save the last 20 to 40 seconds as a clip.

<details>
<summary><b>Every settings tab</b></summary>

<br>

<div align="center">

<img src="docs/design/manager-2.png" alt="Six Thor Manager pages: Monitor, Performance, Display, Lights, Controls and Power" width="1000">

</div>

</details>

**[Everything in Thor Manager](docs/FEATURES.md#screens-controls-and-lights)**

<br>

## Apps and Guide

Open a walkthrough, a video or any app **under your game**. The game keeps running and keeps the gamepad, also in DS and 3DS games.

<div align="center">

<img src="docs/design/apps.gif" alt="A game keeps running on the top screen while the bottom screen goes from Thor Manager to the Guide list, opens a Steam guide, scrolls through it, and then shows the Apps page" width="1000">

</div>

- **Guide:** finds the game you are playing and lists its best Steam guides, StrategyWiki and ready searches. Look up a boss, a level or an item.
- **The right app for every link:** videos open in your YouTube app, everything else in your own browser.
- **Apps:** all your apps with search and the ones you used last, one tap from the bottom screen.
- **The grip on the right edge:** switch between app, guide and Thor Manager, or hand the gamepad to the app.

<details>
<summary><b>Written guides and videos</b></summary>

<br>

<div align="center">

<img src="docs/design/guide.png" alt="The Guide page with written guides, the same page with videos, and a Steam guide opened from it on the bottom screen" width="1000">

</div>

</details>

**[Everything in Apps and Guide](docs/FEATURES.md#apps-and-guide)**

<br>

## Benchmarks

Measured on one AYN Thor (Max, 16 GB) during development in December 2026. Results depend on the game, the scene and the room temperature, so treat them as examples rather than guarantees.

**Auto** runs about **12 °C cooler** than AYN's max-clock mode with a similar hitch rate. **Max** matches the smoothness of max clocks while still running about **7 °C cooler**.

<div align="center">
<img src="docs/benchmarks/temperature.png" alt="Warframe login scene: stock max clocks 72 to 73 C with 3 to 4 hitches per minute; Thor Tuner Auto 60 to 61 C with 4 to 6; Thor Tuner Max 64 to 66 C with 2 to 3" width="1000">
</div>

With the lid closed the Thor actually goes to sleep: about **8x less drain**, and the game is still open when you lift the lid.

<div align="center">
<img src="docs/benchmarks/lid-closed.png" alt="Lid closed with a game open: about 300 mA without the sleep saver, 35 mA with it" width="1000">
</div>

Game priority keeps the game as smooth as with nothing in the background, even when other apps get busy.

<div align="center">
<img src="docs/benchmarks/background-load.png" alt="Hitches per minute with heavy background load: 67 and 31 with game priority off, 12 and 11 with it on; no-load baseline 12" width="1000">
</div>

<details>
<summary><b>More measurements</b></summary>

<br>

| Measurement | Without | With Thor Tuner |
|---|---|---|
| Free memory the GPU can use, Dolphin open (RAM boost) | 136 MB | 2.94 GB |
| Launcher rendering behind a single-screen game (bottom screen auto blank) | ~85% of a CPU core | stopped |
| Wi-Fi low-latency mode (on only during games) | always on: +80 mA | 0 mA outside games |
| Thor Tuner's own CPU use (measured 25 December 2026) | - | about 1.3% of one core with no game, 15 to 18% of one core in a game with Thor Manager open |

**Example sessions:**
- *Super Mario Odyssey* (Eden, 120 Hz with frame generation): steady 121-122 fps at 62-65 °C, 5.8-7.1 W.
- *Brawl Stars*: steady 60 fps at 45 °C with 2 mid and 1 big CPU core parked.

<sub>Hitch = a frame that takes over 1.5x the target frame time. Charts are drawn from the recorded values by `docs/benchmarks/make.py`.</sub>

</details>

<br>

## Features

| Area | What Thor Tuner manages |
|---|---|
| **CPU and GPU clocks** | Holds every CPU cluster and the GPU at the lowest clock that keeps the game smooth, learned per game. Parks unused cores, raises the memory clock only when needed. Replaces AYN's Normal / Performance / High modes. |
| **Smart loading** | Detects when a game or app starts loading, and loading screens inside a game. Lifts every clock limit until it has really loaded (storage quiet, frame rate steady at its usual level), then hands back to automatic. Eases off near the heat limit. |
| **Refresh rate (Hz)** | Adaptive 60/120 Hz, locked so Android and games can't override it: 60 for 60 and 30 fps games (including emulators whose frames land unevenly at 120 Hz, which 60 Hz shows evenly), 120 when the game can go faster, switching live as the game changes; follows a game's own rate setting. Lock 60 or 120 per game. |
| **Frame generation** | Per game, in any Vulkan or OpenGL ES game: 2x, 3x or 4x the frame rate at 120 Hz with the free built-in ZeroFG engine or your own Lossless Scaling DLL (Magisk with Zygisk). |
| **Fan and heat** | Its own quiet fan curve (Quiet / Balanced / Cool). Heat guard at 85 C dims the screens and trims clocks gradually instead of throttling hard. |
| **Speakers** | Louder, cleaner speaker: DSP compressor and limiter on every app, better routing and a smoother volume curve. Volume 0 is really silent. |
| **Bottom screen** | Thor Manager live dashboard while you play, or **Top screen views** (parts of the top screen, live and zoomed, such as a minimap), with per-game **Adaptive HDR** and screen filters (CRT, scanlines, LCD grid, Game Boy, Vivid and more) and brightness (top and bottom screen, joined or separate), volume and saturation sliders, or blanks the screen for games that don't use it (saves most of a CPU core). |
| **Apps and Guide** | Any app, or a walkthrough for the running game, on the bottom screen while you play. The game keeps the gamepad. Works in DS and 3DS games too. |
| **AYN button** | Short press opens Thor Manager (closing the game on AYN/Home is opt-in). |
| **Keyboard** | Thor Keys: an on-screen keyboard on the bottom screen, so typing never covers the game. |
| **Stick lights** | Ambient (each ring follows its half of the top screen), static, breath, rainbow, cycle or live temperature/battery/fps colours, plus a per-game colour and brightness. |
| **Notifications** | A small pill at the top of the top screen: settings applied for a game, a tip while it loads, and red warnings for low battery, low RAM and heat. |
| **Button layout** | Nintendo layout for Nintendo emulators, Xbox/PS layout for other games, your own setting everywhere else. |
| **Sleep and standby** | Deep sleep with the lid closed (about 35 mA), lid guard, and a burn-in-safe standby screen on both displays. |
| **Battery** | Bundled Frosty suite: GMS freezing, deep doze, log killing, kernel tweaks. Per-app background battery and data control. |
| **Game priority and RAM** | Background apps pushed off the fast cores during games. RAM boost frees memory the GPU can use for heavy games and emulators. |
| **Network** | Low-latency Wi-Fi during games, TCP tuning and anti-bufferbloat queueing. |
| **Storage** | Low-latency I/O scheduler, faster reads, apps compiled while idle, monthly cache and log cleanup. |

<div align="center">

<table>
<tr>
<td align="center" width="40%"><img src="docs/screenshots/standby.gif" alt="Standby on both displays: clock, date and battery on the top screen, the game icon in a soft glow on the bottom" width="260"><br><sub><b>Standby</b>: glides to protect the OLED, any button wakes it</sub></td>
<td align="center" width="60%"><img src="docs/screenshots/notifications.png" alt="Two notification pills: settings applied for a game, and a red low battery warning" width="440"><br><sub><b>Notifications</b>: a small pill that goes away by itself</sub><br><br><img src="docs/screenshots/app-framegen.png" alt="Frame generation card: how to turn it on, the state of Lossless.dll, and the Choose file and Find in Download buttons" width="440"><br><sub><b>Frame generation</b>: ZeroFG built in, or your own Lossless.dll</sub></td>
</tr>
</table>

</div>

**How each one works:** [Performance](docs/FEATURES.md#performance) &nbsp;·&nbsp; [Screens, controls and lights](docs/FEATURES.md#screens-controls-and-lights) &nbsp;·&nbsp; [Sleep and battery](docs/FEATURES.md#sleep-standby-and-battery) &nbsp;·&nbsp; [Audio, network and memory](docs/FEATURES.md#audio-network-and-memory) &nbsp;·&nbsp; [Storage](docs/FEATURES.md#storage-compiling-and-cleaning)

<br>

## Install

**You do not need root.** Pick one; both are in every [release](../../releases/latest).

| | **No Magisk** | **Magisk module** |
|---|---|---|
| **Needs** | A stock Thor, nothing else | Magisk already installed |
| **Download** | `ThorTuner-X.Y.Z-No-Magisk.apk` | `thor_tuner-X.Y.Z-Magisk.zip` |
| **Install** | 1. Install the APK<br>2. Open **Thor Tuner** | 1. Magisk → **Modules → Install from storage**<br>2. Reboot |
| **Features** | All except frame generation | All |
| **Starts** | A little later in boot | Earliest in boot, may work slightly better |

> [!WARNING]
> Thor Tuner takes over clocks, refresh rate, fan and the bottom screen by itself. **Remove other modules or apps that control the same things first:** performance tweakers, other doze or battery modules, and separate Frosty or ClearBox installs.

**Updating:** tap **Update now** in the app, or install the newer file over the old one. Your settings and learned games are kept.

<details>
<summary><b>Without Magisk: how it works, updating and uninstalling</b></summary>

<br>

Thor Tuner runs on a **completely stock AYN Thor**: no Magisk, no bootloader unlock, no PC. It uses
AYN's own root service, **`pservice`** (the one behind Thor settings → Advanced → **Run script as Root**),
which ships with the Thor firmware and runs as root the whole time the device is on. This is the same mechanism
[AynRamScript](https://github.com/asa07-salihg/AynRamScript) uses. Thor Tuner uses it two ways:

- **Root while running:** the app sends its commands to `pservice` instead of using `su`, so its buttons
  work with no root manager installed.
- **Root at boot:** `pservice` runs `/data/boot_start.sh` as root at every boot; the installer adds one line
  there to start Thor Tuner, so everything comes back after a reboot.

**Install:**

1. Download **`ThorTuner-X.Y.Z-No-Magisk.apk`** (labelled **(No Magisk)**) from the [latest release](../../releases/latest) and install it
   (enable "install unknown apps" for your browser or files app).
2. Open **Thor Tuner**. On first launch it unpacks the module to `/data/thor_tuner` through `pservice` and starts
   everything. It survives reboots, with no manual steps.

**Updating:** tap **Update now** in the app's update banner, or install the newer No Magisk APK yourself and open the app. It sees the newer module inside the APK, swaps it in
safely and keeps your settings and learned game profiles. Reboot once to finish.

**Uninstalling:** Thor settings → Advanced → **Run script as Root** → pick `thor_tuner_uninstall.sh` (in the
**(No Magisk) manual kit** zip, or from [`nomagisk/`](nomagisk/)). It removes the autostart line, stops everything,
restores the same stock values as the Magisk uninstall and deletes its files. Then uninstall the app and reboot.

If the app can't reach `pservice` on your firmware, use the **(No Magisk) manual kit** zip from the release
(copy its `thor_tuner` folder to internal storage, then Run script as Root → `thor_tuner_root.sh`).
Details are in [`nomagisk/README.md`](nomagisk/README.md).

**Why Magisk may work slightly better:** `pservice` starts Thor Tuner after Android has booted, while Magisk starts
it earlier. So without Magisk the speaker tuning applies after a quick audio restart at boot (a brief blip),
a few read-only Frosty system properties that need Magisk's `resetprop` are skipped, and the occasional
"cleanup done" notification may not show. **Frame generation needs Magisk with Zygisk** (it loads into the game
process at launch), so it is greyed out without Magisk. Everything else is identical.

</details>

<details>
<summary><b>With Magisk: setup, updating and uninstalling</b></summary>

<br>

Everything ships in **one zip**: the module, the Thor Tuner app, the governor and DSP daemons, the resource overlay, Frosty and AynRamScript. You don't need to install anything else.

1. Download `thor_tuner-X.Y.Z-Magisk.zip` (labelled **(Magisk)**) from the [latest release](../../releases/latest).
2. In Magisk, open **Modules → Install from storage**, pick the zip and reboot.
3. About 10 seconds after boot finishes, the module sets itself up:
   - installs the **Thor Tuner app** and grants it root in Magisk automatically
   - creates its settings folder (`/data/adb/thor_tuner`) from the bundled defaults
   - starts the Game Governor, Thor Manager, speaker DSP, scheduler, Frosty and RAM boost
4. Open **Thor Tuner** from the app drawer. Optional: tap **Recommended settings** at the top right (twice) to match the developer's setup.

**Updating:** tap **Update now** in the app's update banner, or flash the newer zip over the old one. Your settings and learned game profiles are kept, and the app updates itself when its APK changes.

**Reboot needed for:** speaker tuning and compile-on-little-cores. Everything else applies live.

**Uninstalling** through Magisk restores the stock performance mode, fan mode and refresh rate, resets per-game resolution overrides, undoes any sleep-saver changes still active, and runs Frosty's own full revert. Kernel, clock and network tweaks are runtime-only and go back to stock on the next reboot.

</details>

<br>

## For developers

The command line, the repository layout and how to build everything are in **[docs/DEVELOPERS.md](docs/DEVELOPERS.md)**.

<br>

## Support

If Thor Tuner makes your Thor better, the easiest way to help is to **star the repo** (the **Star** button at the top right of this page). It is free, takes one tap, and helps other Thor owners find Thor Tuner.

You can also support development here:

<a href="https://ko-fi.com/camdendk"><img src="https://ko-fi.com/img/githubbutton_sm.svg" alt="Support me on Ko-fi"></a> <a href="https://buymeacoffee.com/camdendk"><img src="https://cdn.buymeacoffee.com/buttons/v2/default-yellow.png" alt="Buy Me a Coffee" height="30"></a>

> **Latest version:** 6.2.0. See [what changed](https://github.com/CamdenDk/thor-tuner/releases/latest).
>
> **Found a bug?** [Open a bug report](https://github.com/CamdenDk/thor-tuner/issues/new/choose). **Questions, ideas or feedback?** [Join the Discussions](https://github.com/CamdenDk/thor-tuner/discussions).

## Credits

Thor Tuner bundles these projects. Their files are included with their original licence and credits:

- **[Frosty](https://github.com/Drsexo/Frosty)** by Drsexo: the full battery-saver suite (GMS freezing, deep doze, log killing, kernel and RAM tweaks), embedded in `frosty/` and controlled from the Thor Tuner app. Licensed under **GPL-3.0** (`frosty/LICENSE`); the changes made for embedding are listed in `frosty/NOTICE`.
- **[AynRamScript](https://github.com/asa07-salihg/AynRamScript)** by asa07-salihg and AYNRAMSCRIPT contributors: the RAM boost for heavy games, bundled unchanged (v9.5) in `ramboost/` under the MIT licence (`ramboost/LICENSE`).
- **[Inter](https://github.com/rsms/inter)** by The Inter Project Authors and **[JetBrains Mono](https://github.com/JetBrains/JetBrainsMono)** by The JetBrains Mono Project Authors: the fonts used by the app, Thor Manager and the standby screen, under the SIL Open Font License 1.1 (`fonts/*-OFL.txt`).
- **[Magisk](https://github.com/topjohnwu/Magisk)** by topjohnwu: root, plus the standard module installer script in `META-INF/`.
- **[lsfg-vk](https://github.com/PancakeTAS/lsfg-vk)** by PancakeTAS and contributors, in **[GameNative's Android port](https://github.com/GameNative/lsfg-vk-android)**: the Vulkan layer behind frame generation (`system/lib64/`), MIT (`licenses/lsfg-vk/LICENSE.md`). The Thor changes are in `tools/thorfg/lsfg-thor.patch`.
- **[ZeroFG](https://github.com/hy300leosquizz-ctrl/ZeroFG)** by hy300leosquizz and the ZeroFG contributors: the free frame generation engine, v1.3.0 unchanged, linked into the layer under Apache-2.0 (`licenses/zerofg/`).
- **Lossless Scaling** (Steam): its frame generation engine is used only from your own purchased `Lossless.dll`, which Thor Tuner never ships.

Screen filters:

- **Pokefan531**'s handheld LCD colour shaders (`gba-color`, `nds-color`, `psp-color`, built on **hunterk**'s Color Mangler, public domain) in **[libretro/glsl-shaders](https://github.com/libretro/glsl-shaders)**: the colour matrices and luminance behind the GBA, DS and PSP colour filters.
- **[libretro/shader-previews](https://github.com/libretro/shader-previews)** and the [RetroArch shader](https://www.retroarch.com/shaders.html) collection by the libretro team and the shader authors: the reference for the CRT looks (crt-aperture, dotmask, zfast-crt, ntsc-vcr) and handheld looks (dot, lcd-grid, gameboy, gameboy-pocket, gameboy-light). Thor Tuner's versions were written from scratch as colour matrices and screen overlays; no shader code is included.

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

Use at your own risk. This changes clocks, thermal behaviour, fan control and system settings with root access (Magisk or the Thor's built-in root service). It includes a heat guard and restores stock values on uninstall, but you are responsible for your device.
