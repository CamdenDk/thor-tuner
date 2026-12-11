#!/system/bin/sh
# Remove the no-Magisk install: autostart line, running daemons, every setting it changed (uninstall.sh), its files.
# Run as root: Thor settings -> Run script as Root -> nomagisk/thor_tuner_uninstall.sh. Then uninstall the app.
M=/data/thor_tuner
sed -i '\|/data/thor_tuner/boot_nomagisk.sh|d' /data/boot_start.sh 2>/dev/null
for p in $(pgrep -f "$M/"); do [ "$p" = $$ ] || [ "$p" = $PPID ] || kill -9 $p 2>/dev/null; done   # tt.sh loops, Frosty (not this script)
for p in $(pidof app_process app_process64); do grep -qE 'ThorGov|ThorDsp' /proc/$p/cmdline 2>/dev/null && kill $p; done
sh $M/uninstall.sh   # same revert as the Magisk module's removal (removes /data/adb/thor_tuner too)
rm -rf $M /data/thor_tuner.new /data/thor_tuner.old
echo "Thor Tuner removed. Uninstall the Thor Tuner app, then reboot."
