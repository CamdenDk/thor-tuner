#!/system/bin/sh
# Set up Thor Tuner WITHOUT Magisk, using AYN's own root. Run as root - either by the app (through pservice's
# PServerBinder) or by picking nomagisk/thor_tuner_root.sh in Thor settings -> Run script as Root.
# It assumes the module files are already at /data/thor_tuner (the app's self-install, or the launcher's cp, puts
# them there). Idempotent: safe to run again to update the boot hook or restart the module.
M=/data/thor_tuner
BS=/data/boot_start.sh

[ -f $M/tt.sh ] || { echo "ERROR: $M/tt.sh missing - copy the module files to $M first"; exit 1; }
chmod 755 $M/tt.sh $M/boot_nomagisk.sh $M/*.sh 2>/dev/null

# Autostart: one line in /data/boot_start.sh, which pservice runs as root at boot (and on pservice restart).
touch $BS; chmod 755 $BS
grep -q '/data/thor_tuner/boot_nomagisk.sh' $BS || echo 'sh /data/thor_tuner/boot_nomagisk.sh &' >> $BS

# Start now (don't wait for a reboot).
mkdir -p /data/adb/thor_tuner
sh $M/tt.sh boot
echo "Thor Tuner installed without Magisk. It will start automatically at every boot."
