#!/system/bin/sh
# Module removed: give Wayfinder back its own speaker EQ/boost, remove its settings (uninstall the Thor Tuner app by hand).
D=/data/adb/thor_tuner; M=${0%/*}; W=/data/data/app.wayfinder/shared_prefs/thor_audio.xml
[ -f $D/wayfinder_audio.bak ] && [ -f $W ] && cat $D/wayfinder_audio.bak > $W
sh $M/frosty/uninstall.sh   # Frosty's own full revert (unfreeze GMS, doze, kernel values...)
# Governor: Odin performance mode, fan mode and refresh rate as they were before it took over (settings need a booted system)
g() { sed -n "s/^$1=//p" $D/gov.state 2>/dev/null; }
sl=$(g slept); for t in $sl; do case $t in fz*) echo 0 > /sys/fs/cgroup/uid_${t#fz}/cgroup.freeze;; esac; done   # removed mid-sleep: thaw the frozen game
ip=$(cat $D/ime_prev 2>/dev/null); th=$(cat $D/theme 2>/dev/null)   # keyboard before Thor Keys; colour theme set in the app
bp=$(g base_perf); bf=$(g base_fan); bh=$(g base_hz); ot=$(g odin_tcc)
sb=$(g sb); pd=$(g pad); ld=$(g led)   # removed mid-standby / mid-game: what the daemon would have restored itself (these outlive a reboot)
read sw sbl < $D/scan_stock 2>/dev/null   # Wi-Fi / Bluetooth background scanning as it was before Wi-Fi low latency (v5.6)
rs=$(sed -nE 's/\.(res|fps)=[0-9]*$//p' $D/gov_user.prop 2>/dev/null | sort -u)   # Thor Manager game settings live in device_config/game modes
( until [ "$(getprop sys.boot_completed)" = 1 ]; do sleep 2; done; sleep 5
  [ -n "$bp" ] && { settings put system performance_mode $bp; setprop persist.vendor.debug.mode $bp; }
  [ -n "$bf" ] && settings put system fan_mode $bf
  [ "$ot" = off ] && { pm enable com.odin.dualscreen.assistant/.services.TccServices; am startservice -n com.odin.dualscreen.assistant/.services.TccServices; }   # Odin's AYN-button dashboard back
  case "$sl" in *sensors*) service call sensor_privacy 9 i32 0;; esac   # removed mid-sleep: undo the sleep saver
  case "$sl" in *airplane*) cmd connectivity airplane-mode disable;; esac
  case "$sl" in *wifi*) cmd wifi set-wifi-enabled enabled;; esac; case "$sl" in *bt*) cmd bluetooth_manager enable;; esac
  case "$sl" in *saver*) cmd power set-mode 0;; esac
  case "$sb" in *sensors*) service call sensor_privacy 9 i32 0;; esac; case "$sb" in *saver*) cmd power set-mode 0;; esac
  case "$sb" in *mute*) pm set-user-restriction no_unmute_device 0;; esac   # AudioService stores master mute as this user restriction (kept across reboots)
  [ -n "$pd" ] && { settings put system temp_abxy_layout_mode $pd; settings put system flip_button_layout $([ "$pd" = 0 ] && echo 1 || echo 0); settings put system no_create_gamepad_button_layout $([ "$pd" = 2 ] && echo 1 || echo 0); }   # = padWrite()
  [ -n "$ld" ] && settings put system led_light_brightness_percent $ld
  for t in $sl; do case $t in rb*=*) t=${t#rb}; cmd appops set ${t%%=*} RUN_ANY_IN_BACKGROUND ${t#*=};; esac; done
  for p in $rs; do cmd game reset $p; device_config delete game_overlay $p; done
  case $sw in 0|1) settings put global wifi_scan_always_enabled $sw;; esac; case $sbl in 0|1) settings put global ble_scan_always_enabled $sbl;; esac
  # Thor Keys still picked: the keyboard it replaced comes back (the app may be uninstalled next = no keyboard at all)
  case "$(settings get secure default_input_method)" in dev.claude.thortuner/*) [ -n "$ip" ] && { ime enable "$ip"; ime set "$ip"; } ;; esac
  case "$th" in ''|material) ;; *) for o in $(cmd overlay list android | grep -o 'com.android.shell:oled_[a-z0-9_]*'); do cmd overlay disable $o; done ;; esac   # Android's own colours back
  [ -n "$bh" ] && { settings put system peak_refresh_rate $bh.0; settings put system min_refresh_rate $bh.0; }
) </dev/null >/dev/null 2>&1 &
# Backups of Wayfinder per-app perf/fan/Hz and ClusterTune are kept: copy them out before they go
mkdir -p /data/local/tmp/thor_tuner_backup && cp -r $D/backup/. /data/local/tmp/thor_tuner_backup/ 2>/dev/null
rm -rf /data/local/tmp/dropcache_* /data/local/tmp/dropcache.lock   # RAM boost: runs from there, reboot undid its RAM moves
# APKs of apps removed on the Apps page: often the only copy left, never deleted with the module (they went with it before 6.0)
if [ -n "$(ls -A $D/removed 2>/dev/null)" ]; then
  b=/data/local/tmp/thor_tuner_backup/removed_apps; mkdir -p $b && cp -r $D/removed/. $b/ && rm -rf $D/removed
  [ -d $D/removed ] && { find $D -mindepth 1 -maxdepth 1 ! -name removed -exec rm -rf {} +; exit 0; }   # copy failed (storage full): they stay where they are
fi
rm -rf $D
