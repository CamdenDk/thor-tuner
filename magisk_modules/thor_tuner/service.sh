#!/system/bin/sh
until [ "$(getprop sys.boot_completed)" = 1 ]; do sleep 2; done
sleep 10
# boot output kept: a boot that dies silently leaves the whole module off (2026-12-07)
echo "$(date) service start" > /data/adb/thor_tuner/boot.out
sh ${0%/*}/tt.sh boot >> /data/adb/thor_tuner/boot.out 2>&1; echo "exit $?" >> /data/adb/thor_tuner/boot.out
