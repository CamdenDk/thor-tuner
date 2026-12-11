#!/system/bin/sh
# Set up Thor Tuner WITHOUT Magisk, using AYN's own root. Run as root - either by the app (through pservice's
# PServerBinder) or by picking nomagisk/thor_tuner_root.sh in Thor settings -> Run script as Root.
# It assumes the module files are already at /data/thor_tuner (the app's self-install, or the launcher's cp, puts
# them there). Idempotent: safe to run again to update the boot hook or the module.
M=/data/thor_tuner
BS=/data/boot_start.sh

[ -f $M/tt.sh ] || { echo "ERROR: $M/tt.sh missing - copy the module files to $M first"; exit 1; }
chmod 755 $M/*.sh 2>/dev/null

# Autostart: one line in /data/boot_start.sh, which pservice runs as root at boot (and on pservice restart).
touch $BS; chmod 755 $BS
grep -q '/data/thor_tuner/boot_nomagisk.sh' $BS || echo 'sh /data/thor_tuner/boot_nomagisk.sh &' >> $BS

mkdir -p /data/adb/thor_tuner
if pgrep -f "$M/tt.sh _gov" >/dev/null 2>&1; then
  # update over a running install: the governor loop restarts itself with the new dex in 5 s; the rest after a reboot
  for p in $(pidof app_process app_process64); do grep -q ThorGov /proc/$p/cmdline 2>/dev/null && kill $p; done
  echo "Thor Tuner updated without Magisk. Reboot once to finish the update."
else
  sh $M/tt.sh boot   # start now (don't wait for a reboot)
  echo "Thor Tuner installed without Magisk. It will start automatically at every boot."
fi
