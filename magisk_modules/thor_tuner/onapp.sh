#!/system/bin/sh
# inotifyd handler for /data/app: $1 = event letters, $3 = entry. A finished install/update renames a ~~ dir in.
case "$1" in *[nmy]*) case "$3" in "~~"*) setsid sh /data/adb/modules/thor_tuner/tt.sh _installed </dev/null >/dev/null 2>&1 & ;; esac ;; esac
