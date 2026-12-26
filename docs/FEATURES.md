# Features in detail

[Back to the README](../README.md)

- [The app](#the-app)
- [Performance](#performance)
- [Screens, controls and lights](#screens-controls-and-lights)
- [Apps and Guide](#apps-and-guide)
- [Sleep, standby and battery](#sleep-standby-and-battery)
- [Audio, network and memory](#audio-network-and-memory)
- [Storage, compiling and cleaning](#storage-compiling-and-cleaning)

## The app

<div align="center">

<img src="screenshots/app-tour.gif" alt="Thor Tuner app tour on the top screen: Home, Performance, Display, Controls, Audio, Storage, System theme and System" width="820">

</div>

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

<div align="center">

<table>
<tr>
<td align="center" width="50%"><img src="screenshots/app-home.png" alt="Thor Tuner Home page: the bolt inside a temperature ring, the Autopilot state, gauges for frame rate, power and fan, then live values" width="410"><br><sub><b>Home</b>: what Autopilot is doing, live</sub></td>
<td align="center" width="50%"><img src="screenshots/app-bottom-remote.png" alt="The app on the bottom screen: live gauges, every page as a tile, and switches for Autopilot, Auto fan, Standby and Speaker" width="410"><br><sub><b>Bottom screen</b>: the remote, always in sync</sub></td>
</tr>
<tr>
<td align="center" width="50%"><img src="screenshots/app-theme.png" alt="System theme page: OLED, Blue, Cyan, Green, Purple, Pink, Red, Orange, Gold and Material You" width="410"><br><sub><b>System theme</b>: colours for the whole Thor</sub></td>
<td align="center" width="50%"><img src="screenshots/app-system.png" alt="System page: screen timeout, text size, dark mode, battery percentage, touch sounds, status bar and notifications" width="410"><br><sub><b>System</b>: everyday Android settings in one place</sub></td>
</tr>
</table>

</div>

## Performance

<div align="center">

<table>
<tr>
<td align="center" width="50%"><img src="screenshots/app-performance-2.png" alt="Performance page: Autopilot, smart loading, memory tuning, fan profile and temperature limit" width="410"><br><sub><b>The app</b>: Autopilot, fan and heat</sub></td>
<td align="center" width="50%"><img src="screenshots/manager-performance.png" alt="Game settings, Performance: frame rate, frame generation with quality and engine, CPU, GPU and render resolution" width="410"><br><sub><b>Thor Manager</b>: frame rate, frame generation, clocks, resolution</sub></td>
</tr>
</table>

</div>

The **Game Governor** is a background daemon that reads real frame timing from SurfaceFlinger and tunes the hardware frame by frame, instead of pinning clocks with a fixed performance mode.

- **Verified clock changes.** Every clock cap is read back from the kernel after it is written. A cap the kernel doesn't take is retried with backoff, logged, and shown in red in the app instead of being reported as applied. The app shows the cap the kernel actually enforces.
- **Frame-paced CPU/GPU clocks.** Each CPU cluster and the GPU sit at the lowest clock that still hits the game's target fps. Clocks rise immediately on lag or hitches, fall slowly, and any step that causes stutter is undone.
- **Smart loading.** From the moment a game or app opens until it has really loaded, every clock limit is lifted, then the clocks go back to automatic. Loaded means that the frame rate has settled near what the game normally reaches and the processor and storage have calmed down, so a slow loading screen doesn't count as finished. It also notices long loading screens inside a game. It ends early if the Thor gets hot, if you leave the game or if the screen turns off, and there is a time limit for apps (15 s), game launchers (45 s) and games (90 s). If Thor Tuner's background service is ever stopped, Android gets its normal clock range back within a second.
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

## Screens, controls and lights

<div align="center">

<img src="screenshots/thor-manager-views.gif" alt="Thor Manager's Game settings tabs one after the other, then Top screen views: parts of the top screen shown live on the bottom screen" width="560"><br>
<sub>Every Game settings tab, then <b>Top screen views</b></sub>

</div>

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

<div align="center">

<table>
<tr>
<td align="center" width="50%"><img src="screenshots/manager-monitor-2.png" alt="Thor Manager monitor during Megabonk: 60 of 60 fps, temperature, RAM, a flat frame-time line, clocks below their maximum and the governor's last actions" width="410"><br><sub><b>Monitor</b>: live stats and what the governor is doing</sub></td>
<td align="center" width="50%"><img src="screenshots/manager-display.png" alt="Game settings, Display: top and bottom screen brightness, colour, Adaptive HDR and twenty screen filters" width="410"><br><sub><b>Display</b>: brightness, colour, Adaptive HDR, 20 filters</sub></td>
</tr>
<tr>
<td align="center" width="50%"><img src="screenshots/manager-lights.png" alt="Game settings, Lights: Default, Auto, Colour or Off, ten colours and brightness" width="410"><br><sub><b>Lights</b>: stick lights for this game</sub></td>
<td align="center" width="50%"><img src="screenshots/manager-controls.png" alt="Game settings, Controls: button layout, turbo, gyro aim and crosshair" width="410"><br><sub><b>Controls</b>: button layout, turbo, gyro aim, crosshair</sub></td>
</tr>
<tr>
<td align="center" width="50%"><img src="screenshots/manager-audio.png" alt="Game settings, Audio: volume and speaker sound" width="410"><br><sub><b>Audio</b>: volume and speaker sound</sub></td>
<td align="center" width="50%"><img src="screenshots/manager-capture.png" alt="Game settings, Capture: instant replay, what a screenshot takes, Screenshot and Save clip" width="410"><br><sub><b>Capture</b>: instant replay, screenshots, clips</sub></td>
</tr>
<tr>
<td align="center" width="50%"><img src="screenshots/app-display.png" alt="Display page: bottom screen and stick lights" width="410"><br><sub><b>Display in the app</b>: bottom screen and stick lights</sub></td>
<td align="center" width="50%"><img src="screenshots/app-controls.png" alt="Controls page: button layout, AYN button and keyboard" width="410"><br><sub><b>Controls in the app</b>: buttons, AYN button, keyboard</sub></td>
</tr>
</table>

</div>

## Apps and Guide

<div align="center">

<table>
<tr>
<td align="center" width="50%"><img src="screenshots/manager-apps.png" alt="The Apps page: a search field and a grid of apps" width="410"><br><sub><b>Apps</b>: one tap opens an app on the bottom screen</sub></td>
<td align="center" width="50%"><img src="screenshots/manager-guide.png" alt="The Guide page for Megabonk with written guides" width="410"><br><sub><b>Guide</b>: written guides for the game you are in</sub></td>
</tr>
<tr>
<td align="center" width="50%"><img src="screenshots/manager-guide-videos.png" alt="The Guide page for Megabonk with video searches" width="410"><br><sub><b>Videos</b>: opened in your YouTube app</sub></td>
<td align="center" width="50%"><img src="screenshots/manager-app-open.png" alt="A Steam guide on the bottom screen with the bar open: Manager, Apps, Guide, Back, Pad, Hide and Close" width="410"><br><sub><b>The bar</b>: opens from the grip on the right edge</sub></td>
</tr>
</table>

</div>

Both are buttons in Thor Manager (AYN button in a game).

- **Apps.** Every installed app, with search and the ones you used last. A tap opens the app on the bottom screen; an app that is open already moves there with its page. The list updates by itself when you install or remove something.
- **The game keeps the controls,** also while you touch the app. Tap a text field while the gamepad rests and the keyboard opens for the app. **Pad** in the bar hands the gamepad to the app and back.
- **The grip on the right edge** opens a bar: Manager, Apps, Guide, Back, Pad, Hide and Close. Drag the grip to move it.
- **DS and 3DS games** use the bottom screen themselves, so the app opens over their picture. Hide or Close brings the picture back.
- **Guide.** Finds the running game and lists its top rated Steam guides and its StrategyWiki page, plus ready searches for the best walkthrough, IGN, GameFAQs, a wiki and videos. Search for a boss, a level or an item, or type any other game. **Continue** reopens the last guide of that game.
- **The right app for every link.** Videos open in your YouTube app (the one Android opens them with, or any other YouTube app you have), everything else in your default browser. If there is no YouTube app or it doesn't start, the browser opens the video. Thor Tuner looks at every tap which apps are installed.
- **Apps page under apps** (on by default). Open something that isn't a game and the Apps page appears below it. Closed by hand, it stays closed until you open that app again. Switch it off under Display > Bottom screen.
- **Limits.** Apps made for two screens (PPSSPP Duo, WiiDS, PKForge) move themselves to the top screen; the game waits and the Apps page shows **Back to game**. Some Android games may pause when a video plays. Steam and StrategyWiki don't have a guide for every game.

## Sleep, standby and battery

<div align="center">

<table>
<tr>
<td align="center" width="50%"><img src="screenshots/app-battery.png" alt="Battery page: freeze the game when closed, lid guard, deep doze and screen-off settings" width="410"><br><sub><b>Battery</b>: sleep, doze and screen-off settings</sub></td>
<td align="center" width="50%"><img src="screenshots/manager-power.png" alt="Game settings, Power: fan, power limit, cores and memory" width="410"><br><sub><b>Power</b>: fan, power limit, cores, memory</sub></td>
</tr>
</table>

</div>

- **Sleep saver.** With the screen off or the lid closed: lowest clocks, parked cores, radios and sensors handled, and two known wakelock sources fixed (Qualcomm's dexopt on every screen off, and a 60 s ConnectivityService wakelock). Measured about **35 mA average with the lid closed**, with the game resumed afterwards.
- **Freeze the game when closed.** Optionally pauses the game until the lid opens.
- **Lid guard.** Goes straight back to sleep if woken with the lid closed.
- **Standby screen.** After 15 s with no input (in a game: never while it loads or in its first minute, and a full minute while the picture moves, so cutscenes aren't frozen), both screens show a clock, battery (with time left) and current-app face. It arrives in stages over 1.8 s (clock scales in, date rises, battery fills, the game icon pops in over a glow in its colour), glides smoothly across the screen to prevent burn-in, slides the time to the next minute, and on wake plays its entrance backwards in 0.45 s. Audio is muted, sensors go off and clocks drop to minimum once it's shown, and the game is held (frozen, no pause screen) so it doesn't render behind the face; on wake it carries on only after the exit animation, so it comes back without a stutter. Any button or touch wakes it, and so does holding the Thor in your hands (motion) or playing media.
- **Frosty battery suite** (bundled): deep doze, GMS service freezing, log killing, kernel and RAM tweaks, screen-off optimisation. All its settings are in the app.
- **Background apps.** Per-app control of background running and background data. Core system apps such as Google Play Services are protected, because restricting them causes restart loops.

## Audio, network and memory

<div align="center">

<table>
<tr>
<td align="center" width="50%"><img src="screenshots/app-audio.png" alt="Audio page: speaker tuning" width="410"><br><sub><b>Audio</b>: speaker tuning</sub></td>
<td align="center" width="50%"><img src="screenshots/app-network.png" alt="Network page: Wi-Fi low latency, TCP tuning and anti-bufferbloat" width="410"><br><sub><b>Network</b>: Wi-Fi latency and connection</sub></td>
</tr>
</table>

</div>

- **Speaker tuning.** A DynamicsProcessing DSP (EQ, compressor and limiter) on every app, speaker routing through the primary output, and louder low-volume steps via audio policy and volume table overlays. At volume 0 the speakers are silent, except for a ringing alarm.
- **Wi-Fi low latency.** Radio power save off only while a game runs (saves about 80 mA the rest of the time).
- **TCP tuning.** Larger windows, Fast Open and MTU probing.
- **Anti-bufferbloat.** `fq_codel` queueing on Wi-Fi for low ping and jitter even while something downloads.
- **Kernel tweaks and RAM optimiser** from Frosty, plus Google tracking and telemetry blocking.
- **RAM boost for heavy games.** Bundled AynRamScript: while a listed heavy game or emulator is open it drops caches when free RAM runs low and moves memory to the zone the GPU can use, then moves it back afterwards.

All original values are backed up and restored when a feature is turned off.

## Storage, compiling and cleaning

<div align="center">

<table>
<tr>
<td align="center" width="50%"><img src="screenshots/app-storage.png" alt="Storage page: storage speed, cleaning and compiling" width="410"><br><sub><b>Storage</b>: speed, cleaning, compiling</sub></td>
<td align="center" width="50%"><img src="screenshots/app-privacy.png" alt="Privacy page: Google services that run in the background" width="410"><br><sub><b>Privacy</b>: Google services in the background</sub></td>
</tr>
</table>

</div>

- **Low-latency I/O.** `mq-deadline` scheduler instead of bfq, 128 KB read-ahead for faster game and ROM loading, f2fs iostat accounting off.
- **Compile when idle.** New or updated apps are compiled to `speed` while the Thor is idle and charging or above 30% battery. Optional compile right after each install.
- **Compile on little cores.** dex2oat runs on the little cores only, so compiling never heats the big ones.
- **Scheduled cleaning.** Every 30 days while the Thor sleeps: app caches (except launchers and emulator shader caches on the whitelist), crash logs, ANR traces, dropbox, thumbnails and Android's idle maintenance. A notification says what was freed.
