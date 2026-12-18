#!/system/bin/sh
M=${0%/*}; D=/data/adb/thor_tuner
# Magisk only runs executable service.d / post-fs-data.d scripts; /data/adb perms get reset to 666 (seen after re-root),
# which silently stopped the OLED theme, wallpaper keeper and home guard. post-fs-data runs before service.d.
# v5.6 audit: only our own scripts (it made every script there executable, other modules' and the user's disabled ones too)
chmod 755 /data/adb/service.d 2>/dev/null; for f in thor_oled_theme thor_haptics_fix thor_home_guard thor_net_opt thor_wallpaper_keep; do [ -f /data/adb/service.d/$f.sh ] && chmod 755 /data/adb/service.d/$f.sh; done
. $M/config.default; [ -f $D/config.prop ] && . $D/config.prop

# Speaker tweak: audio overlays bind-mounted here (not magic mount) so the app can switch them; takes effect on reboot.
bind() { chcon u:object_r:vendor_configs_file:s0 $1; mount -o bind $1 $2; }
if [ "$speaker" = 1 ]; then
  bind $M/audio/default_volume_tables.xml /vendor/etc/default_volume_tables.xml
  # Speaker routed through primary output only, so ThorDsp (session 0, primary) processes every app
  bind $M/audio/audio_policy_configuration.xml /vendor/etc/audio/sku_kalama_qssi/audio_policy_configuration.xml
  resetprop audio.deep_buffer.media false
fi

# Sleep saver: Qualcomm UxPerformance recompiles frequent apps to "speed" on every screen off (PAppsSpeedThread); at sleep
# clocks that holds a *dexopt* wakelock for minutes and keeps the Thor out of suspend. Our own dexopt covers it.
if [ "$sleep_saver" = 1 ]; then mkdir -p $D
  sed 's/"vendor.iop.enable_speed" Value="true"/"vendor.iop.enable_speed" Value="false"/' /vendor/etc/perf/perfconfigstore.xml > $D/perfconfigstore.xml
  bind $D/perfconfigstore.xml /vendor/etc/perf/perfconfigstore.xml
fi

# Embedded Frosty. Its state (config/backup/tmp/logs) lives in $D/frosty so module updates keep it.
F=$M/frosty
mkdir -p $D/frosty/backup $D/frosty/tmp $D/frosty/logs
[ -d $D/frosty/config ] || cp -r $F/config.default $D/frosty/config
for d in config backup tmp logs; do [ -L $F/$d ] || { rm -rf $F/$d; ln -s $D/frosty/$d $F/$d; }; done
# Frosty writes its log-binary stubs to $F/system: point that at the module's real system/ so Magisk mounts them
[ -L $F/system ] || { rm -rf $F/system; mkdir -p $M/system; ln -s ../system $F/system; }
sh $F/post-fs-data.sh
grep -q '^ENABLE_SYSTEM_PROPS=1' $D/frosty/config/user_prefs && [ -f $F/system.prop ] && resetprop -f $F/system.prop
