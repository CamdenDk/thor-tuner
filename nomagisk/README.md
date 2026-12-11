# Thor Tuner without Magisk

Thor Tuner can run on a **stock, unrooted AYN Thor**, using AYN's own root service
(`pservice`, the one behind Thor settings -> Advanced -> **Run script as Root**). No Magisk,
no bootloader unlock, no PC. This is the same mechanism [AynRamScript](https://github.com/asa07-salihg/AynRamScript)
uses.

## How it works

- **Root at runtime:** `pservice` runs as root (uid 0) and exposes a binder, `PServerBinder`,
  that answers any app. The Thor Tuner app sends its commands there instead of using `su`, so
  the app's buttons work with no root manager installed.
- **Root at boot:** `pservice` runs `sh /data/boot_start.sh &` as root at every boot (and every
  time the service restarts). The installer adds one line to `/data/boot_start.sh` that starts
  Thor Tuner, so everything comes back after a reboot - exactly like AynRamScript's autostart.

## Easiest install (recommended)

1. Install **`ThorTuner-X.Y.Z-No-Magisk.apk`** from the latest release, labelled **(No Magisk)** (enable "install unknown apps" for your browser/files app).
2. Open **Thor Tuner**. On first launch it installs itself to `/data/thor_tuner` through
   `pservice` and starts the Game Governor, Thor Manager, sleep saver and the rest. Done - it
   survives reboots.

No "Run script as Root" step is needed on the Thor, because the app can reach `pservice`
directly.

## Updating

Install the newer No Magisk APK and open the app. If the APK carries a newer module than the one in
`/data/thor_tuner`, the app unpacks it next to the old one, swaps the folders (never writing over files
a running daemon has open) and re-runs the installer. Settings in `/data/adb/thor_tuner` are kept.
Reboot once to finish.

## Manual install (fallback)

Use this if the app can't reach `pservice` on your firmware.

1. Download the **(No Magisk) manual kit** zip from the release and copy its `thor_tuner` folder to
   internal storage, so you have `/sdcard/thor_tuner/tt.sh`. (From source: the contents of
   `magisk_modules/thor_tuner/`.)
2. Copy `thor_tuner_root.sh` (in the kit, or this folder) to internal storage too.
3. Thor settings -> Advanced -> **Run script as Root** -> pick `thor_tuner_root.sh`.
4. Install **ThorTuner.apk** and open it.

`thor_tuner_root.sh` copies the files to `/data/thor_tuner`, adds the boot-start line and
starts the module.

## What differs from the Magisk build

Almost nothing. Two small caveats, because `pservice` runs the boot hook *after* Android has
started (Magisk runs its hooks earlier):

- **Speaker tuning** applies after a quick `audioserver` restart at boot (a brief audio blip),
  instead of silently before audio starts.
- A few **Frosty** read-only system properties that need `resetprop` (a Magisk tool) are
  skipped. Everything else in Frosty works.
- Shade **notifications** from the module are posted as root, which Android may drop; this only
  affects the occasional "cleanup done" style notice.

## Uninstall

Thor settings -> Advanced -> **Run script as Root** -> pick `thor_tuner_uninstall.sh` (in the kit, or this
folder). It removes the autostart line from `/data/boot_start.sh`, stops every Thor Tuner process, runs the
module's own `uninstall.sh` (stock performance mode, fan, refresh rate, per-game overrides, Frosty revert)
and deletes `/data/thor_tuner` and `/data/adb/thor_tuner`. Then uninstall the app and reboot.

## Safe to re-run

`pservice` runs `/data/boot_start.sh` again whenever it restarts, not only at boot. The boot hook and the
installer check whether Thor Tuner is already running and never start a second copy of its daemons.
