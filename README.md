<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/Thor%20Tuner.gif">
  <img src="docs/Thor%20Tuner%20Dark.gif" alt="Thor Tuner for the AYN Thor">
</picture>

# Thor Tuner

**The AYN Thor, tuned by itself.**<br>
One app that runs clocks, refresh rate, fan, both screens, sound, sleep and battery for every game you play.<br>
No root needed: install one APK. Magisk is optional.

![version](https://img.shields.io/badge/version-6.0.0-34D399?style=flat-square&labelColor=19191B)
![device](https://img.shields.io/badge/device-AYN%20Thor-F4F4F5?style=flat-square&labelColor=19191B)
![root](https://img.shields.io/badge/root-not%20needed-34D399?style=flat-square&labelColor=19191B)
![Magisk](https://img.shields.io/badge/Magisk-optional-F4F4F5?style=flat-square&labelColor=19191B)
[![Stars](https://img.shields.io/github/stars/CamdenDk/thor-tuner?style=flat-square&labelColor=19191B&color=F4F4F5&label=stars)](https://github.com/CamdenDk/thor-tuner/stargazers)

[**Download**](../../releases/latest) &nbsp;·&nbsp; [Overview](#overview) &nbsp;·&nbsp; [The app](#the-app) &nbsp;·&nbsp; [Thor Manager](#thor-manager) &nbsp;·&nbsp; [Benchmarks](#benchmarks) &nbsp;·&nbsp; [Features](#features) &nbsp;·&nbsp; [Install](#install) &nbsp;·&nbsp; [Credits](#credits)

<br>

<img src="docs/screenshots/app-tour.gif" alt="Thor Tuner app tour on the top screen: Home, Performance, Display, Controls, Audio, Storage, System theme and System" width="900">

</div>

---

## Overview

Thor Tuner replaces the Thor's fixed performance and fan modes, and a pile of separate tweak apps, with **one system that tunes the whole device by itself**. It has two parts that work as one:

| | **Thor Tuner** | **Thor Manager** |
|---|---|---|
| **Where** | The app, on the top screen (the bottom screen becomes its remote) | The dashboard on the bottom screen while you play (AYN button) |
| **What for** | Settings for the whole Thor, history, health, updates | Live stats and the settings of the game you are in |

**What you notice**

- **Cooler and quieter games.** Every game runs on the lowest clocks that keep it smooth, learned per game.
- **The right refresh rate.** 60 or 120 Hz picked live and locked, so nothing flickers between the two.
- **A useful bottom screen.** Live stats, per-game settings, a minimap from the top screen, or simply black.
- **Real sleep.** About 35 mA with the lid closed, and your game is still there when you open it.

The automatic tuning is on from the start, and every feature can be switched off in the app.

> [!IMPORTANT]
> **AYN Thor only.** Thor Tuner writes to kernel, sysfs and system settings and is built and tested only on the AYN Thor. Do not install it on other devices. **You do not need root or Magisk:** the app runs everything through the Thor's own built-in root service. Magisk users can install it as a Magisk module instead, which may work slightly better (see [Install](#install)).

---

## The app

<div align="center">

<img src="docs/screenshots/app-home.png" alt="Thor Tuner Home page: the bolt inside a temperature ring, the Autopilot state, gauges for frame rate, power and fan, then live values" width="860">

</div>

<br>

<div align="center">

<table>
<tr>
<td align="center" width="50%"><img src="docs/screenshots/app-bottom-remote.png" alt="The app on the bottom screen: live gauges, every page as a tile, and switches for Autopilot, Auto fan, Standby and Speaker" width="410"><br><sub><b>Bottom screen</b>: the remote, always in sync</sub></td>
<td align="center" width="50%"><img src="docs/screenshots/app-performance.png" alt="Performance page: Autopilot, fast app launches, memory tuning, fan profile and temperature limit" width="410"><br><sub><b>Performance</b>: Autopilot, refresh rate, fan and heat</sub></td>
</tr>
<tr>
<td align="center" width="50%"><img src="docs/screenshots/app-theme.png" alt="System theme page: OLED, Blue, Cyan, Green, Purple, Pink, Red, Orange, Gold and Material You" width="410"><br><sub><b>System theme</b>: colours for the whole Thor</sub></td>
<td align="center" width="50%"><img src="docs/screenshots/app-system.png" alt="System page: screen timeout, text size, dark mode, battery percentage, touch sounds, status bar and notifications" width="410"><br><sub><b>System</b>: everyday Android settings in one place</sub></td>
</tr>
</table>

</div>

<details>
<summary><b>Everything in the app</b></summary>

<br>

Thor Tuner (`dev.claude.thortuner`) is a lightweight app that talks to the module through root: the Thor's built-in root service without Magisk, or Magisk's `su` with it. Without Magisk the app installs and updates the module itself; with Magisk the module installs the app, grants it root and keeps it updated.

- **One-tap updates:** when GitHub has a newer release, a banner appears at the top of the app. **Update now** downloads the right file and installs it: Magisk users reboot once to finish, and the No Magisk app restarts by itself and updates its module.
- **Search** across every setting, with the matching words highlighted; every setting has an **i** with what it does in plain words, its current and recommended value and its impact
- **Recommended settings:** one button (**Recommended**, top right of every page, tap twice) applies the developer's own tested setup for every Thor Tuner and Frosty setting. Per-game settings are never touched, and only settings that differ are changed.
- **Both screens:** with the bottom screen present the top drops its sidebar and the bottom becomes the remote: live gauges, every page as a tile, and quick toggles for Autopilot, Auto fan, Standby and Speaker. Both stay in sync.
- **Home:** what Autopilot is doing right now, with the temperature as a ring around the bolt and gauges for frame rate, power and fan, then refresh rate, what limits the game, RAM and memory clock, 3-minute charts, clocks and their limits, and running services
- **Performance · Display · Controls · Audio · Battery · Network · Storage · Privacy · System:** every setting, grouped by area, tagged Recommended or Optional
- **System theme:** OLED, Blue, Cyan, Green, Purple, Pink, Red, Orange, Gold or Material You colours for the whole Thor, plus animation speed presets
- **Gallery:** every Thor Tuner screenshot and clip, to view, share or delete. In Thor Manager, a picture on the top screen gets Share, Open in Gallery, Set as and Delete on the bottom
- **History:** every game session recorded by itself (frame rate, 1% and 0.1% lows, temperature, power, battery), per-game averages and a report with charts for each session
- **Health:** every part of Thor Tuner as Working / Check / Not working / Off / Not supported with the reason, checks of system values, the settings file, conflicting modules and storage, **one-tap repair**, and **Report a problem** (a zip with personal info taken out and a prefilled GitHub issue)
- **Battery:** battery health and charge cycles, live charging or usage, gaming time left from your own games, apps draining in the background, and battery used in every sleep; a banner warns when an app drains the battery
- **Look and feel:** the accent follows the System theme, with short page transitions, spring switches and a first-run tour. Nothing animates while nothing changes, so an open page costs next to nothing
- **Apps:** background battery and data per app
- **Logs:** module, governor, Frosty and RAM boost logs

</details>

---

## Thor Manager

<div align="center">

<img src="docs/screenshots/thor-manager.gif" alt="Thor Manager on the bottom screen during Megabonk: frame rate, temperature, RAM, frame time, clocks and the governor's actions, live" width="620"><br>
<sub>Live on the bottom screen while a game runs. Press the AYN button to show or hide it.</sub>

</div>

<br>

<div align="center">

<table>
<tr>
<td align="center" width="50%"><img src="docs/screenshots/manager-monitor.png" alt="Thor Manager monitor during Megabonk: 60 of 60 fps, temperature, RAM, a flat frame-time line, clocks below their maximum and the governor's last actions" width="410"><br><sub><b>Monitor</b>: live stats and what the governor is doing</sub></td>
<td align="center" width="50%"><img src="docs/screenshots/manager-performance.png" alt="Game settings, Performance: frame rate, frame generation with quality and engine, CPU, GPU and render resolution" width="410"><br><sub><b>Performance</b>: frame rate, frame generation, clocks, resolution</sub></td>
</tr>
<tr>
<td align="center" width="50%"><img src="docs/screenshots/manager-display.png" alt="Game settings, Display: top and bottom screen brightness, colour, Adaptive HDR and twenty screen filters" width="410"><br><sub><b>Display</b>: brightness, colour, Adaptive HDR, 20 filters</sub></td>
<td align="center" width="50%"><img src="docs/screenshots/manager-lights.png" alt="Game settings, Lights: Default, Auto, Colour or Off, ten colours and brightness" width="410"><br><sub><b>Lights</b>: stick lights for this game</sub></td>
</tr>
<tr>
<td align="center" width="50%"><img src="docs/screenshots/manager-controls.png" alt="Game settings, Controls: button layout, turbo, gyro aim and crosshair" width="410"><br><sub><b>Controls</b>: button layout, turbo, gyro aim, crosshair</sub></td>
<td align="center" width="50%"><img src="docs/screenshots/manager-audio.png" alt="Game settings, Audio: volume and speaker sound" width="410"><br><sub><b>Audio</b>: volume and speaker sound</sub></td>
</tr>
<tr>
<td align="center" width="50%"><img src="docs/screenshots/manager-power.png" alt="Game settings, Power: fan, power limit, cores and memory" width="410"><br><sub><b>Power</b>: fan, power limit, cores, memory</sub></td>
<td align="center" width="50%"><img src="docs/screenshots/manager-capture.png" alt="Game settings, Capture: instant replay, what a screenshot takes, Screenshot and Save clip" width="410"><br><sub><b>Capture</b>: instant replay, screenshots, clips</sub></td>
</tr>
</table>

</div>

<div align="center">

<img src="docs/screenshots/thor-manager-views.gif" alt="Thor Manager's Game settings tabs one after the other, then Top screen views: parts of the top screen shown live on the bottom screen" width="620"><br>
<sub>Every Game settings tab, then <b>Top screen views</b>: parts of the top screen, live on the bottom one</sub>

</div>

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
| Thor Tuner's own CPU use (measured 25 December 2026) | - | about 1.3% of one core with no game, 15 to 18% of one core in a game with Thor Manager open |

**Example sessions:**
- *Super Mario Odyssey* (Eden, 120 Hz with frame generation): steady 121-122 fps at 62-65 °C, 5.8-7.1 W.
- *Brawl Stars*: steady 60 fps at 45 °C with 2 mid and 1 big CPU core parked.

<sub>Hitch = a frame that takes over 1.5x the target frame time. Charts are drawn from the recorded values by `docs/benchmarks/make.py`.</sub>

---

## Features

### What it controls

| Area | What Thor Tuner manages |
|---|---|
| **CPU and GPU clocks** | Holds every CPU cluster and the GPU at the lowest clock that keeps the game smooth, learned per game. Parks unused cores, raises the memory clock only when needed. Replaces AYN's Normal / Performance / High modes. |
| **Refresh rate (Hz)** | Adaptive 60/120 Hz, locked so Android and games can't override it: 60 for 60 and 30 fps games (including emulators whose frames land unevenly at 120 Hz, which 60 Hz shows evenly), 120 when the game can go faster, switching live as the game changes; follows a game's own rate setting. Lock 60 or 120 per game. |
| **Frame generation** | Per game, in any Vulkan or OpenGL ES game: 2x, 3x or 4x the frame rate at 120 Hz with the free built-in ZeroFG engine or your own Lossless Scaling DLL (Magisk with Zygisk). |
| **Fan and heat** | Its own quiet fan curve (Quiet / Balanced / Cool). Heat guard at 85 C dims the screens and trims clocks gradually instead of throttling hard. |
| **Speakers** | Louder, cleaner speaker: DSP compressor and limiter on every app, better routing and a smoother volume curve. |
| **Bottom screen** | Thor Manager live dashboard while you play, or **Top screen views** (parts of the top screen, live and zoomed, such as a minimap), with per-game **Adaptive HDR** and screen filters (CRT, scanlines, LCD grid, Game Boy, Vivid and more) and brightness (top and bottom screen, joined or separate), volume and saturation sliders, or blanks the screen for games that don't use it (saves most of a CPU core). |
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

### Performance: clocks, refresh rate, fan and heat

A background governor reads the real timing of every frame and sets the hardware to match, instead of pinning clocks to a fixed mode.

- **Lowest clocks that stay smooth**, learned per game and per refresh rate. Up at once when a frame is late, down slowly.
- **Adaptive 60/120 Hz**, or 30, 40, 60 and 120 as one choice per game.
- **Frame generation** (2x, 3x, 4x) with the free built-in ZeroFG engine or your own Lossless Scaling DLL. Needs Magisk with Zygisk.
- **Heat guard** at 85 °C that trims step by step, with a quiet fan curve that never pulses.

<div align="center">

<img src="docs/screenshots/app-framegen.png" alt="Performance page, Frame generation: how to turn it on, the state of Lossless.dll, and the Choose file and Find in Download buttons" width="760">

</div>

<details>
<summary><b>How the performance side works</b></summary>

<br>

The **Game Governor** is a background daemon that reads real frame timing from SurfaceFlinger and tunes the hardware frame by frame, instead of pinning clocks with a fixed performance mode.

- **Verified clock changes.** Every clock cap is read back from the kernel after it is written. A cap the kernel doesn't take is retried with backoff, logged, and shown in red in the app instead of being reported as applied. The app shows the cap the kernel actually enforces.
- **Frame-paced CPU/GPU clocks.** Each CPU cluster and the GPU sit at the lowest clock that still hits the game's target fps. Clocks rise immediately on lag or hitches, fall slowly, and any step that causes stutter is undone.
- **Learns every game.** Clocks, light and heavy scene levels, CPU vs GPU bottleneck and heat behaviour are saved per game and per refresh rate, so the next session starts already tuned. Emulators are tracked per ROM (Dolphin, Eden, GameNative, GameHub and DroidDeck titles each get their own profile).
- **Adaptive 60/120 Hz.** Auto runs menus and low-fps scenes at 60 Hz and switches to 120 Hz only when the game can hold it. A game that draws no more than 60 fps at 120 Hz is remembered and gets just one 120 Hz check per session (at launch, or when it resumes after it stopped drawing, e.g. after changing emulator settings) instead of repeated tries, so the screens don't blink from needless switching while you play.
- **Per-game Autopilot** from Thor Manager: frame rate (Auto / 30 / 40 / 60 / 120), render resolution (applied on next launch), and separate **CPU** and **GPU** rows (Auto = lowest clocks that stay smooth, Cool = capped at 65%, Max = full speed, AYN = Odin's own clocks), **Cores** (Auto parks spare cores, All on) and **Memory** (Auto puts the game first, Off lets apps run freely).
- **Frame generation, per game.** Off / 2x / 3x / 4x on Thor Manager's Performance page, right under Frame rate. Generated frames come from the free built-in **ZeroFG** engine or, if you own Lossless Scaling, its engine via your own **Lossless.dll** (pick it once in the app: Performance > Frame generation > Choose file or Find in Download). It always runs at 120 Hz, so while it's on the other frame rates grey out, and each choice shows what it makes (e.g. "Game 60 fps x2 = 120 fps"). Frame-generation sessions start at full clocks and come down one step every 10 s while the frame rate holds, because the extra frames load the GPU, not the CPU. Works in Vulkan games and in OpenGL ES games through ANGLE; a game that crashes with it is detected and frame generation is greyed out for it. Needs Magisk with Zygisk on (one tap in Thor Manager turns Zygisk on, then reboot).


- **Frame rate, one choice per game.** **Auto** (60 or 120 Hz by game, as before), **60** and **120** set the screen rate, which is itself the cap. **30** (60 Hz screen) and **40** (120 Hz screen, so frames stay even) add Android's own frame-rate cap on top, which works in any game and applies when the game starts. The governor aims for the chosen rate, so clocks drop to what it needs. Nothing can conflict: the screen rate and the cap are set together.
- **Power limit (optional, off by default).** A 3-15 W slider per game on Thor Manager's Power page. Off means Thor Tuner picks clocks exactly as before. When it's on, the governor still picks the lowest clocks that hold your frame rate, and the limit only adds a ceiling on top: when the device draws more than the limit, the hungriest cluster (usually the GPU) is stepped down every 0.75 s, and clocks come back as soon as there's room. Heat protection, floors and core parking work as usual. It only measures on battery (a charger's current isn't the device's draw), so while charging it holds where it is.
- **Core parking and memory clock.** Spare mid and prime cores are parked while the frame rate holds and woken on the first late frame. The DDR floor is raised only when a busy cluster can't go any higher.
- **Quiet fan, or your own speed.** By default (**Automatic**) a custom, slewed fan curve that doesn't pulse and goes to full speed before the heat limit. In Thor Manager's **Power** page a **0-100% fan slider** sets a fixed speed instead, saved per game (or for outside games), and one tap goes back to Automatic. A fixed speed still switches to full speed just before the heat limit.
- **Heat guard.** Near the limit (default 85 C, and never above 85 C, even for games on AYN's own clocks) it dims both screens and the stick lights, trims clock ceilings step by step and recovers gradually once cool. Heat never changes the refresh rate.
- **Game priority.** Other apps move to the little cores at low priority while a game runs, so background bursts don't cause hitches.
- **Memory tuning.** Lower swappiness and MGLRU in game, plus an emergency background kill if memory pressure spikes.
- **Do Not Disturb** stays on.

</details>

### Screens, AYN button, keyboard and stick lights

- **Top screen views:** up to 4 parts of the top screen on the bottom one, and you can play by touching them.
- **20 screen filters** and **Adaptive HDR**, saved per game.
- **Game tools:** pause any game, screenshots of both screens, clips of the last 20 to 40 seconds.
- **Stick lights** that follow the picture, and a **keyboard** on the bottom screen that never covers the game.

<div align="center">

<table>
<tr>
<td align="center" width="50%"><img src="docs/screenshots/app-display.png" alt="Display page: bottom screen and stick lights" width="410"><br><sub><b>Display</b>: bottom screen, standby, stick lights</sub></td>
<td align="center" width="50%"><img src="docs/screenshots/app-controls.png" alt="Controls page: button layout, AYN button and keyboard" width="410"><br><sub><b>Controls</b>: buttons, AYN button, keyboard</sub></td>
</tr>
</table>

<img src="docs/screenshots/notifications.png" alt="Two notification pills: settings applied for a game, and a red low battery warning" width="560"><br>
<sub>Notifications: a small pill on the top screen that goes away by itself</sub>

</div>

<details>
<summary><b>Every screen, control and light feature</b></summary>

<br>

- **Thor Manager.** A live dashboard on the bottom screen while you play: game name, battery, power draw, FPS with 1% low and latency, temperature trend, RAM, frame-time graph, per-cluster clocks and load, and a log of what the governor is doing. Its game settings have eight tabs with large touch targets, each row with a short note and its recommended choice: **Performance** (frame rate and frame generation together, then CPU/GPU Autopilot and render resolution), **Display** (**Top screen** and **Bottom screen brightness** with **Join** (the two cards slide together into one slider for both screens) and **Auto** (both dim as the Thor heats up, on by default), **saturation**, Adaptive HDR and the 20 screen filters with live colour previews), **Lights** (stick lights for this game: Auto, one of 10 colours or off, and their brightness), **Controls** (button layout, turbo, gyro aim, crosshair), **Audio** (media **volume** and speaker sound), **Power** (the **fan** slider with Automatic, and the power limit), **Capture** (instant replay, screenshot, save clip) and **Gallery** (this game's screenshots and clips, with a viewer). The game pauses by itself while Game settings is open and carries on when you go back to the monitor. It follows the System theme accent, with sliding tab pills, ring gauges, page slides and a flash plus a light haptic tick on every press. A banner confirms every change. Moved during a game, they are saved for that game, applied every time it starts, and your normal values come back when it closes. Without a game they just change the system values.
- **Top screen views.** Show parts of the top screen live on the bottom screen instead of the stats: a minimap, a health bar, small text, or the whole picture. Tap **Views** in Thor Manager, then drag on a live picture of the top screen to mark up to 4 parts (or tap Top left, Top right, Bottom left, Bottom right, Centre or Whole screen). Drag a view to move it and its corners to resize it; each one shows how much it will be zoomed. Thor Tuner lays them out to fill the bottom screen as large as they fit. They play at the game's own frame rate: SurfaceFlinger draws the top screen a second time, with nothing copied through the CPU. **Touch a view to play there:** taps, holds, drags and pinches go to the same spot on the top screen. Tap the black space (or the small handle at the bottom when the views fill the screen) for **Thor Manager**, **Edit views**, **Move & resize** and **Hide**; they fade after 4 seconds. Views and the last choice (views or Thor Manager) are saved per game, inside emulators and launchers (DroidDeck, GameHub and others) per game too, so the AYN button opens straight onto them next time.
- **Game tools on the monitor.** Under the stats: **Pause** (freezes any game, even ones with no pause menu, behind an animated pause screen; Start or Resume carries on, and taps on the game are absorbed so a touch game doesn't resume by accident), **Screenshot** (both screens stacked into one picture by default, or just the top screen, picked on the Capture page; Thor Manager hides for the shot and comes straight back; saved to Pictures/Screenshots with a flash and the shot shrinking into the corner) and **Save clip** (with instant replay on, saves the last 20-40 s to Movies as one MP4, and shows where it went). A blinking **Live** chip shows while instant replay records. The status line shows your play time and average power draw for the game.
- **Controls, per game (all optional, off by default).** On the Controls page:
  - **Button layout:** Auto (Nintendo layout for Nintendo emulators, as before), Xbox / PS5, or Nintendo.
  - **Turbo** on A, B, X, Y, L1 or R1: hold the button and it repeats about 12 times a second.
  - **Gyro aim (experimental):** tilting the Thor moves the right stick. Low / Medium / High, either always on or only while L2 is held.
  - **Crosshair:** a dot, cross or circle in the centre of the top screen.
- **Capture.** **Instant replay** (off unless you turn it on, on the Capture page) records the top screen at 720p while you play, and **Save clip** keeps the last 20-40 s. It has no sound (Android 13 can't record game audio) and uses the hardware video encoder, so it costs little.
- **Speaker sound, per game.** Standard (the tuned speaker EQ), **Bass**, **Voice** (clearer speech) or **Night** (loud parts tamed). Speakers only; headphones are left alone.
- **Screen filters, per game.** Pick one of 20 in Thor Manager's **Display** page and it's applied live and every time that game starts:
  - **CRT looks:** **CRT** (scanlines, slot mask, vignette), **Aperture** (Trinitron-style vertical grille), **Shadow** (a shadow mask of staggered phosphor dots), **Soft CRT** (light graded scanlines), **Scanlines** (sharp lines only) and **VHS** (lifted blacks, washed warm colour).
  - **Handheld looks:** **LCD grid**, **Dot matrix**, **Game Boy** (DMG green), **GB Pocket** (grey-olive), **GB Light** (teal backlight), and **GBA colour**, **DS colour** and **PSP colour**, which reproduce those LCDs' colour response with Pokefan531's colour matrices.
  - **Colour:** **Vivid**, **Film**, **Warm** (less blue for night play), **B&W** and **Sepia**.

  Colour is done by SurfaceFlinger's colour matrix (both screens) and patterns by static overlays on the top screen and on the bottom screen while Thor Manager is hidden (DS games' bottom screen included), so both run on the display hardware with no CPU cost (and in most games no GPU cost), and touches pass straight through. Every overlay is hardware drawn in the panel's native orientation, so the display composites it directly instead of the GPU turning it every frame (in 4.4.12 a CRT filter could cost fps in Roblox). Colour-only filters are free; pattern filters and Adaptive HDR still cost some GPU in Eden, whose own bottom-screen layer takes the display's only rotator. These are display-level versions of the libretro shader looks, not the shaders themselves: they follow screen pixels (about 270 lines, close to 240p) rather than the game's own pixels, and can't blur, bleed or upscale. For exact, source-aligned shaders like crt-royale or the full handheld presets, use the emulator's own shaders.
- **Adaptive HDR, per game.** Auto reads each scene about 8 times a second (brightness, highlights, dark areas, colour) and manages the top screen's brightness for you: it raises the panel when highlights (lamps, fire, sky, sparks) stand out of a darker scene while the scene's body keeps its light, darkens dark scenes with deeper blacks, dims very bright scenes (no glare) and adds colour to dull ones. Off (default) / Auto / Low / Medium / High per game in Thor Manager's Display page (Low to High = fixed strength). The panel and the colour pipeline do all of it, so there is no overlay, no blur and no GPU cost. Off in standby, outside the game and when the Thor is hot.
- **Bottom screen auto blank.** Blacks out the bottom screen for games that don't use it, which also stops the launcher's bottom-screen activity (otherwise most of a CPU core). Double tap to bring it back.
- **Pause launcher behind dual-screen games.** DS/3DS games that draw on the bottom screen keep it, with the launcher paused underneath.
- **AYN button.** A short press shows or hides Thor Manager straight away: while this is on, Odin's own dashboard (which used to flash up first) is switched off, and it comes back if you turn the option off or remove Thor Tuner. Optional **Close the game** (off by default): an AYN press with Thor Manager off, or Home, force-stops the game you leave (never the launcher or Thor Tuner).
- **Thor Keys.** An on-screen keyboard on the bottom screen, so typing never covers the game.
- **Notifications.** A small pill drops down at the top of the top screen and goes away by itself, never taking touches or focus: "Settings applied for &lt;game&gt;" with a short summary, a random useful tip while a game loads, and red warnings for low battery (15/10/5%), RAM running out and heat. Tips wait while the Thor is in standby; warnings show when you're back.
- **Stick light modes.** In the app: system (Odin's colour picker), off, static, breath, rainbow, cycle, ambient, or live temperature, battery or fps colours, with a different mode in games if you like, your own colours and speed. Per game in Thor Manager's **Lights** tab: Auto (ambient, dimming as the Thor heats up), a colour, or off, plus brightness. While a game is paused under Game settings, Auto keeps the game's colours instead of the pause screen's. Low battery and heat warnings pulse over any choice.
- **Ambient stick lights.** Each stick ring takes the colour of its half of the top screen in real time, using under 1% of one core. Follows the system LED brightness and heat dimming, and restores your chosen colour when turned off. Colours glide smoothly (10 updates a second) and blend from vivid to white as a scene gets greyer, and the rings stay visible in dark scenes.
- **Button layout per game.** Nintendo emulators get the Nintendo (A/B swapped) layout, other games Xbox/PS, everything else keeps your own setting.

</details>

### Sleep, standby and battery

- **Sleep saver:** about 35 mA with the lid closed, game still open.
- **Standby screen:** a clock on both displays that glides to protect the OLED. Any button wakes it.
- **Battery tools:** health, time left in your own games, what drains in the background, and per-app limits.

<div align="center">

<table>
<tr>
<td align="center" width="50%"><img src="docs/screenshots/standby.gif" alt="Standby on both displays: clock, date and battery on the top screen, the game icon in a soft glow on the bottom" width="300"><br><sub><b>Standby</b>: entrance, glide (3x speed) and wake</sub></td>
<td align="center" width="50%"><img src="docs/screenshots/app-battery.png" alt="Battery page: freeze the game when closed, lid guard, deep doze and screen-off settings" width="410"><br><sub><b>Battery</b>: sleep, doze and screen-off settings</sub></td>
</tr>
</table>

</div>

<details>
<summary><b>How sleep, standby and battery work</b></summary>

<br>

- **Sleep saver.** With the screen off or the lid closed: lowest clocks, parked cores, radios and sensors handled, and two known wakelock sources fixed (Qualcomm's dexopt on every screen off, and a 60 s ConnectivityService wakelock). Measured about **35 mA average with the lid closed**, with the game resumed afterwards.
- **Freeze the game when closed.** Optionally pauses the game until the lid opens.
- **Lid guard.** Goes straight back to sleep if woken with the lid closed.
- **Standby screen.** After 15 s with no input (in a game: never while it loads or in its first minute, and a full minute while the picture moves, so cutscenes aren't frozen), both screens show a clock, battery (with time left) and current-app face. It arrives in stages over 1.8 s (clock scales in, date rises, battery fills, the game icon pops in over a glow in its colour), glides smoothly across the screen to prevent burn-in, slides the time to the next minute, and on wake plays its entrance backwards in 0.45 s. Audio is muted, sensors go off and clocks drop to minimum once it's shown, and the game is held (frozen, no pause screen) so it doesn't render behind the face; on wake it carries on only after the exit animation, so it comes back without a stutter. Any button or touch wakes it, and so does holding the Thor in your hands (motion) or playing media.
- **Frosty battery suite** (bundled): deep doze, GMS service freezing, log killing, kernel and RAM tweaks, screen-off optimisation. All its settings are in the app.
- **Background apps.** Per-app control of background running and background data. Core system apps such as Google Play Services are protected, because restricting them causes restart loops.

</details>

### Audio, network, privacy and memory

- **Louder, cleaner speakers** with an EQ, compressor and limiter on every app.
- **Low-latency Wi-Fi** while a game runs, and low ping even during downloads.
- **Google tracking and telemetry blocking**, and **RAM boost** for heavy games.

<div align="center">

<table>
<tr>
<td align="center" width="50%"><img src="docs/screenshots/app-audio.png" alt="Audio page: speaker tuning" width="410"><br><sub><b>Audio</b>: speaker tuning</sub></td>
<td align="center" width="50%"><img src="docs/screenshots/app-network.png" alt="Network page: Wi-Fi low latency, TCP tuning and anti-bufferbloat" width="410"><br><sub><b>Network</b>: Wi-Fi latency and connection</sub></td>
</tr>
<tr>
<td align="center" width="50%"><img src="docs/screenshots/app-privacy.png" alt="Privacy page: Google services that run in the background" width="410"><br><sub><b>Privacy</b>: Google services in the background</sub></td>
<td align="center" width="50%"><img src="docs/screenshots/app-storage.png" alt="Storage page: storage speed, cleaning and compiling" width="410"><br><sub><b>Storage</b>: speed, cleaning, compiling</sub></td>
</tr>
</table>

</div>

<details>
<summary><b>Audio, network and memory in detail</b></summary>

<br>

- **Speaker tuning.** A DynamicsProcessing DSP (EQ, compressor and limiter) on every app, speaker routing through the primary output, and louder low-volume steps via audio policy and volume table overlays.
- **Wi-Fi low latency.** Radio power save off only while a game runs (saves about 80 mA the rest of the time).
- **TCP tuning.** Larger windows, Fast Open and MTU probing.
- **Anti-bufferbloat.** `fq_codel` queueing on Wi-Fi for low ping and jitter even while something downloads.
- **Kernel tweaks and RAM optimiser** from Frosty, plus Google tracking and telemetry blocking.
- **RAM boost for heavy games.** Bundled AynRamScript: while a listed heavy game or emulator is open it drops caches when free RAM runs low and moves memory to the zone the GPU can use, then moves it back afterwards.

All original values are backed up and restored when a feature is turned off.

</details>

<details>
<summary><b>Storage, compiling and cleaning in detail</b></summary>

<br>

- **Low-latency I/O.** `mq-deadline` scheduler instead of bfq, 128 KB read-ahead for faster game and ROM loading, f2fs iostat accounting off.
- **Compile when idle.** New or updated apps are compiled to `speed` while the Thor is idle and charging or above 30% battery. Optional compile right after each install.
- **Compile on little cores.** dex2oat runs on the little cores only, so compiling never heats the big ones.
- **Scheduled cleaning.** Every 30 days while the Thor sleeps: app caches (except launchers and emulator shader caches on the whitelist), crash logs, ANR traces, dropbox, thumbnails and Android's idle maintenance. A notification says what was freed.

</details>

---

## Install

**You do not need root.** Pick one:

| | **No Magisk** | **Magisk module** |
|---|---|---|
| Needs | A stock Thor, nothing else | Magisk already installed |
| Download | `ThorTuner-X.Y.Z-No-Magisk.apk`, labelled **(No Magisk)** | `thor_tuner-X.Y.Z-Magisk.zip`, labelled **(Magisk)** |
| Install | Install the APK, open the app | Flash in Magisk, reboot |
| Features | All of them | All of them |
| Difference | Starts a little later in boot (see below) | Starts earliest in boot, may work slightly better |

Both are in every [release](../../releases/latest).

### Without Magisk (no root needed)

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

### With Magisk

Everything ships in **one zip**: the module, the Thor Tuner app, the governor and DSP daemons, the resource overlay, Frosty and AynRamScript. You don't need to install anything else.

1. Download `thor_tuner-X.Y.Z-Magisk.zip` (labelled **(Magisk)**) from the [latest release](../../releases/latest).
2. In Magisk, open **Modules → Install from storage**, pick the zip and reboot.
3. About 10 seconds after boot finishes, the module sets itself up:
   - installs the **Thor Tuner app** and grants it root in Magisk automatically
   - creates its settings folder (`/data/adb/thor_tuner`) from the bundled defaults
   - starts the Game Governor, Thor Manager, speaker DSP, scheduler, Frosty and RAM boost
4. Open **Thor Tuner** from the app drawer. Optional: tap **Recommended settings** at the top right (twice) to match the developer's setup.

> [!WARNING]
> Thor Tuner takes over clocks, refresh rate, fan and the bottom screen by itself. **Remove other modules or apps that control the same things first:** performance tweakers, other doze or battery modules, and separate Frosty or ClearBox installs.

**Updating:** tap **Update now** in the app's update banner, or flash the newer zip over the old one. Your settings and learned game profiles are kept, and the app updates itself when its APK changes.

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
| `nomagisk/` | No Magisk install kit: `thor_tuner_root.sh` (manual install), `thor_tuner_uninstall.sh`, README and an offline `selfcheck.sh`. The installer, boot hook and uninstaller themselves (`install_nomagisk.sh`, `boot_nomagisk.sh`, `uninstall_nomagisk.sh`) live in the module folder, which the app bundles as `assets/payload.tar` |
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

If Thor Tuner makes your Thor better, the easiest way to help is to **star the repo** (the **Star** button at the top right of this page). It is free, takes one tap, and helps other Thor owners find Thor Tuner.

You can also support development here:

<a href="https://ko-fi.com/camdendk"><img src="https://ko-fi.com/img/githubbutton_sm.svg" alt="Support me on Ko-fi"></a> <a href="https://buymeacoffee.com/camdendk"><img src="https://cdn.buymeacoffee.com/buttons/v2/default-yellow.png" alt="Buy Me a Coffee" height="30"></a>

> **Latest version:** 6.0.0. See [what changed](https://github.com/CamdenDk/thor-tuner/releases/latest).
>
> **Found a bug?** [Open a bug report](https://github.com/CamdenDk/thor-tuner/issues/new/choose). **Questions, ideas or feedback?** [Join the Discussions](https://github.com/CamdenDk/thor-tuner/discussions).

## Credits

Thor Tuner bundles these projects. Their files are included with their original licence and credits:

- **[Frosty](https://github.com/Drsexo/Frosty)** by Drsexo: the full battery-saver suite (GMS freezing, deep doze, log killing, kernel and RAM tweaks), embedded in `frosty/` and controlled from the Thor Tuner app. Licensed under **GPL-3.0** (`frosty/LICENSE`); the changes made for embedding are listed in `frosty/NOTICE`.
- **[AynRamScript](https://github.com/asa07-salihg/AynRamScript)** by asa07-salihg and AYNRAMSCRIPT contributors: the RAM boost for heavy games, bundled unchanged (v8.7) in `ramboost/` under the MIT licence (`ramboost/LICENSE`).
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
