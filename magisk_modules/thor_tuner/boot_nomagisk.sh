#!/system/bin/sh
# No-Magisk boot hook. AYN's pservice runs "sh /data/boot_start.sh &" as root at every boot and every pservice
# restart; /data/boot_start.sh calls this file. It waits for Android to be up, then runs tt.sh boot (as root).
# (Magisk installs use service.sh instead; this file is only used by the /data/thor_tuner install.)
M=/data/thor_tuner
until [ "$(getprop sys.boot_completed)" = 1 ]; do sleep 2; done
# pservice restarted (not a boot): the module is already running, a second tt.sh boot would double every daemon
pgrep -f "tt.sh _gov$" >/dev/null 2>&1 && exit 0   # any install path: a Magisk module already running must not get a second set
sleep 8
mkdir -p /data/adb/thor_tuner
echo "$(date) boot_nomagisk start" > /data/adb/thor_tuner/boot.out
sh $M/tt.sh boot >> /data/adb/thor_tuner/boot.out 2>&1
echo "exit $?" >> /data/adb/thor_tuner/boot.out
