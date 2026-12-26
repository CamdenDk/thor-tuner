# For developers

[Back to the README](../README.md)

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
| `recommended` | Apply the bundled recommended settings (`recommended.prop`, `recommended_frosty.prop`) |
| `log` / `glog` / `flog` / `rlog` | Module / governor / Frosty / RAM boost logs |

Settings live in `/data/adb/thor_tuner/config.prop` (only changed keys; defaults are in the module's `config.default`). Governor data, learned profiles and per-game settings are kept in the same folder.

## Repository layout

| Path | Contents |
|---|---|
| `magisk_modules/thor_tuner/` | The Magisk module: `tt.sh` (main script), `service.sh`, `post-fs-data.sh`, `uninstall.sh`, defaults, audio overlays, fonts, bundled Frosty and AynRamScript, prebuilt `thorgov.dex`, `thordsp.dex`, `ThorTuner.apk` and `ThorConnOverlay.apk` |
| `nomagisk/` | No Magisk install kit: `thor_tuner_root.sh` (manual install), `thor_tuner_uninstall.sh`, README and an offline `selfcheck.sh`. The installer, boot hook and uninstaller themselves (`install_nomagisk.sh`, `boot_nomagisk.sh`, `uninstall_nomagisk.sh`) live in the module folder, which the app bundles as `assets/payload.tar` |
| `tuner-app/` | Source for the Thor Tuner app (Java + a single `assets/index.html` UI) |
| `tools/thorgov/` | Source for the Game Governor / Thor Manager / standby / LED daemon (`ThorGov.java`), Apps and Guide (`Deck.java`), and the panel that shows an app over a DS or 3DS game (`ThorPanel.java`) |
| `tools/thordsp/` | Source for the speaker DSP daemon (`ThorDsp.java`) |
| `tools/connoverlay/` | Source for the ConnectivityService wakelock overlay |

## Building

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

## README pictures

`docs/design/make.py` builds the artwork from the captures in `docs/screenshots/`, and `docs/benchmarks/make.py` draws the charts from the recorded values.
