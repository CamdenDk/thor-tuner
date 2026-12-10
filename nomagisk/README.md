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

1. Install **ThorTuner.apk** (enable "install unknown apps" for your browser/files app).
2. Open **Thor Tuner**. On first launch it installs itself to `/data/thor_tuner` through
   `pservice` and starts the Game Governor, Thor Manager, sleep saver and the rest. Done - it
   survives reboots.

No "Run script as Root" step is needed on the Thor, because the app can reach `pservice`
directly.

## Manual install (fallback)

Use this if the app can't reach `pservice` on your firmware.

1. Copy the **contents of the module** (everything in `magisk_modules/thor_tuner/`, i.e. `tt.sh`,
   `thorgov.dex`, `frosty/`, ...) into a folder named `thor_tuner` on internal storage, so you
   have `/sdcard/thor_tuner/tt.sh`.
2. Copy `thor_tuner_root.sh` (this folder) to internal storage too.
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

Delete the autostart line from `/data/boot_start.sh`, then `rm -rf /data/thor_tuner`
`/data/adb/thor_tuner`, reboot, and uninstall the app. (A root file manager or another
Run-script-as-Root script can do the deletes.)
