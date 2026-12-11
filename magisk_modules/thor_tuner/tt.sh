#!/system/bin/sh
# Thor Tuner control script. Everything (boot, the app, the scheduler) goes through here.
#   tt.sh boot | status [full] | set <key> <value> | run clean|dexopt|trim | list get|set <whitelist|dexopt_exclude> | log
# Module dir = where this script lives (Magisk /data/adb/modules/thor_tuner, or /data/thor_tuner without Magisk).
M=${0%/*}; [ "$M" = "$0" ] && M=/data/adb/modules/thor_tuner; M=$(cd "$M" 2>/dev/null && pwd) || M=/data/adb/modules/thor_tuner
D=/data/adb/thor_tuner
HAVE_SU=0; command -v su >/dev/null 2>&1 && HAVE_SU=1   # Magisk present? else pservice already runs us as root (no su needed)
CFG=$D/config.prop
LOG=$D/tuner.log
APP=dev.claude.thortuner
mkdir -p $D

KEYS="launch_boost led_ambient speaker wifi_lowlatency tcp_tune fq_codel io_sched io_tune art_props dexopt_install dexopt_auto dexopt_mode clean_auto clean_days clean_app_cache clean_ext_cache clean_logs clean_thumbs clean_empty_dirs clean_trim gov gov_hz gov_fan fan_profile temp_limit gov_sleep sleep_saver sleep_freeze lid_guard bottom_blank bottom_pause bottom_dash bottom_delay ayn_dash bottom_keys home_kill core_park game_prio mem_tune ram_boost pad_layout gov_floor standby standby_s"
REBOOT_KEYS=" speaker art_props "
CORE="com.google.android.gms com.google.android.gsf com.android.systemui com.google.android.inputmethod.latin com.android.phone com.android.providers.media.module"  # never background-restricted

log() { echo "$(date '+%m-%d %H:%M:%S') $*" >> $LOG; }
load() {
  for l in whitelist dexopt_exclude gov_exclude gov_handsoff bottom_keep ram_apps; do [ -f $D/$l.txt ] || cp $M/$l.default $D/$l.txt; done
  [ -f $D/gov_learn.prop ] || touch $D/gov_learn.prop   # learned per app by the governor itself
  [ -f $D/gov_hz.txt ] || echo "# package=60 or package=120 forces that refresh rate" > $D/gov_hz.txt
  . $M/config.default
  [ -f $CFG ] && . $CFG
  [ -f $D/state ] && . $D/state
}
state_set() { touch $D/state; sed -i "/^$1=/d" $D/state; echo "$1=$2" >> $D/state; }
now() { date +%s; }
# notification in the shade (posted as the shell user: a root-uid post is dropped). $1 tag, $2 text
# shortcut: without Magisk a root-uid notification post is dropped, so no-Magisk users miss shade notifications; upgrade if pservice ever exposes a uid-drop.
notify() { if [ "$HAVE_SU" = 1 ]; then su 2000 -c "cmd notification post -S bigtext -t 'Thor Tuner' tt_$1 '$2'" >/dev/null 2>&1; else cmd notification post -S bigtext -t 'Thor Tuner' "tt_$1" "$2" >/dev/null 2>&1; fi; }
asleep() { ! dumpsys power | grep -q 'mWakefulness=Awake'; }
# idle = screen off, or no touch/button/controller input for 15 min
idle() { asleep || [ "$(dumpsys power | sed -n 's/.*lastUserActivityTime=[0-9]* (\([0-9]*\) ms ago).*/\1/p' | head -1)" -ge 900000 ] 2>/dev/null; }
batt_ok() { bs=$(cat /sys/class/power_supply/battery/status); bc=$(cat /sys/class/power_supply/battery/capacity); [ "$bs" = Charging ] || [ "$bs" = Full ] || [ "$bc" -ge 30 ]; }  # own names: sched_loop's nap must survive
temps() {  # CPU = cpu-0-1 (AYN menu's sensor), GPU = max gpuss-*; shell builtins only (forking cat per zone took 1.5 s); same sensors as the governor
  c=0; g=0
  for z in /sys/class/thermal/thermal_zone*; do
    read -r ty < $z/type
    case $ty in cpu-0-1|gpuss-*) read -r t < $z/temp 2>/dev/null || continue
      case $ty in cpu-0-1) [ "$t" -gt $c ] && c=$t;; *) [ "$t" -gt $g ] && g=$t;; esac;; esac
  done; echo $((c / 1000)) $((g / 1000))
}

# ---------- audio: one tweak = ThorDsp + Wayfinder EQ off (live) + routing/volume curve overlays (post-fs-data, reboot) ----------
WF=/data/data/app.wayfinder/shared_prefs/thor_audio.xml
wayfinder_off() {  # Wayfinder's own speaker EQ/boost fights ThorDsp. cat > keeps owner + SELinux label.
  [ -f $WF ] && grep -qE '"speaker_(eq|tune)" value="true"|"volume_boost" value="[1-9]' $WF || return 0
  [ -f $D/wayfinder_audio.bak ] || cp $WF $D/wayfinder_audio.bak
  sed -e 's/"speaker_eq" value="true"/"speaker_eq" value="false"/' -e 's/"speaker_tune" value="true"/"speaker_tune" value="false"/' -e 's/"volume_boost" value="[0-9]*"/"volume_boost" value="0"/' $WF > $D/w.tmp && cat $D/w.tmp > $WF
  rm -f $D/w.tmp; kill -9 $(pidof app.wayfinder) 2>/dev/null
}
wayfinder_restore() { [ -f $D/wayfinder_audio.bak ] && [ -f $WF ] && cat $D/wayfinder_audio.bak > $WF && kill -9 $(pidof app.wayfinder) 2>/dev/null; }
dsp_running() { pgrep -f '^app_process / ThorDsp' >/dev/null; }
dsp_loop() {
  cp $M/thordsp.dex /data/local/tmp/thordsp.dex; chmod 644 /data/local/tmp/thordsp.dex
  while load; [ "$speaker" = 1 ]; do
    # shortcut: with Magisk ThorDsp runs as system (uid 1000); without it, as root (pservice) - audio APIs accept root here. Upgrade if a route rejects root.
    if [ "$HAVE_SU" = 1 ]; then su 1000 -c 'CLASSPATH=/data/local/tmp/thordsp.dex app_process / ThorDsp' >/data/local/tmp/thordsp.log 2>&1
    else CLASSPATH=/data/local/tmp/thordsp.dex app_process / ThorDsp >/data/local/tmp/thordsp.log 2>&1; fi
    sleep 5
  done
}
apply_speaker() {
  if [ "$speaker" = 1 ]; then
    wayfinder_off
    pgrep -f 'tt.sh _dsploop' >/dev/null || { setsid sh $M/tt.sh _dsploop </dev/null >/dev/null 2>&1 & }
  else
    pkill -f '^app_process / ThorDsp'; wayfinder_restore
  fi
}

# ---------- network ----------
apply_wifi_lowlatency() {
  # the modes themselves are switched by the governor, on only while a game runs (always-on cost ~0.3 W)
  cmd wifi force-low-latency-mode disabled; cmd wifi force-hi-perf-mode disabled
  [ "$wifi_lowlatency" = 1 ] && { settings put global wifi_scan_always_enabled 0; settings put global ble_scan_always_enabled 0; }
}
apply_tcp_tune() {
  P=/proc/sys/net
  if [ "$tcp_tune" = 1 ]; then  # bigger windows for speed, small unsent queue + no idle slow-start for latency
    echo 4096 1048576 16777216 > $P/ipv4/tcp_rmem; echo 4096 1048576 16777216 > $P/ipv4/tcp_wmem
    echo 16777216 > $P/core/rmem_max; echo 16777216 > $P/core/wmem_max
    echo 16384 > $P/ipv4/tcp_notsent_lowat; echo 5000 > $P/core/netdev_max_backlog
    echo 0 > $P/ipv4/tcp_slow_start_after_idle; echo 3 > $P/ipv4/tcp_fastopen; echo 1 > $P/ipv4/tcp_mtu_probing
  else  # stock values (network_settings_backup.txt)
    echo 524288 1048576 2097152 > $P/ipv4/tcp_rmem; echo 524288 1048576 4194304 > $P/ipv4/tcp_wmem
    echo 4294967295 > $P/ipv4/tcp_notsent_lowat; echo 1000 > $P/core/netdev_max_backlog
    echo 1 > $P/ipv4/tcp_slow_start_after_idle; echo 1 > $P/ipv4/tcp_fastopen; echo 0 > $P/ipv4/tcp_mtu_probing
  fi
}
apply_fq_codel() {  # fair queueing + CoDel on each Wi-Fi tx queue: less bufferbloat = lower ping/jitter under load
  q=pfifo_fast; [ "$fq_codel" = 1 ] && q=fq_codel
  echo $q > /proc/sys/net/core/default_qdisc
  # children can't be swapped one by one here (ENOENT); recreating the mq root builds them from default_qdisc
  tc qdisc show dev wlan0 2>/dev/null | grep ' parent [0-9a-f]*:[0-9a-f]' | grep -v clsact | grep -qv "^qdisc $q " && tc qdisc replace dev wlan0 root handle 1: mq
}

# ---------- storage / ART ----------
apply_io_sched() {  # mq-deadline: lower I/O latency and CPU overhead than bfq on UFS
  s=bfq; [ "$io_sched" = 1 ] && s=mq-deadline
  for f in /sys/block/sd[a-z]/queue/scheduler; do echo $s > $f 2>/dev/null; done
}
apply_io_tune() {  # read-ahead 128 KB (something at boot leaves 8 KB: slow game/ROM loads); f2fs iostat accounting off
  B=$D/io_stock
  [ -f $B ] || for q in /sys/block/sd[a-z]/queue /sys/block/dm-*/queue; do echo "$q/read_ahead_kb $(cat $q/read_ahead_kb)"; done > $B
  if [ "$io_tune" = 1 ]; then
    for q in /sys/block/sd[a-z]/queue /sys/block/dm-*/queue; do [ "$(cat $q/read_ahead_kb)" = 128 ] || echo 128 > $q/read_ahead_kb; done
    for f in /sys/fs/f2fs/*/iostat_enable; do echo 0 > $f; done 2>/dev/null
  else
    while read f v; do echo $v > $f; done < $B 2>/dev/null
  fi
}
apply_art_props() {  # dex2oat on the little cores only, so compiling never heats the big cores
  [ "$art_props" = 1 ] || return 0
  cpus=$(tr ' ' ',' < /sys/devices/system/cpu/cpufreq/policy0/related_cpus); n=$(echo $cpus | tr ',' '\n' | grep -c .)
  for p in dex2oat background-dex2oat; do resetprop dalvik.vm.$p-cpu-set $cpus; resetprop dalvik.vm.$p-threads $n; done
  resetprop pm.dexopt.bg-dexopt speed-profile; resetprop pm.dexopt.shared speed
}
apply_bottom_keys() {  # Thor Keys (bottom-screen keyboard in the app) as the keyboard; off = the one it replaced
  K=$APP/.KeysIme; pm path $APP >/dev/null 2>&1 || return 0
  cur=$(settings get secure default_input_method)
  if [ "$bottom_keys" = 1 ]; then
    appops set $APP SYSTEM_ALERT_WINDOW allow   # the keys are an overlay on the bottom display
    [ "$cur" = "$K" ] && return 0
    case "$cur" in ''|null) ;; *) echo "$cur" > $D/ime_prev;; esac
    ime enable $K >/dev/null 2>&1; ime set $K >/dev/null 2>&1; log "keyboard: Thor Keys (was $cur)"
  elif [ "$cur" = "$K" ]; then
    prev=$(cat $D/ime_prev 2>/dev/null); [ -n "$prev" ] && ime set "$prev" >/dev/null 2>&1; ime disable $K >/dev/null 2>&1; log "keyboard: back to $prev"
  fi
}
# ---------- RAM boost: AynRamScript 8.7 (ramboost/, unchanged upstream files) with plus, watching ram_apps.txt ----------
# It runs from /data/local/tmp (its paths are fixed there); it reads its settings only at start, so a change restarts it.
RB=/data/local/tmp
ram_conf() {
  cp $M/ramboost/dropcache_body.sh $RB/dropcache_body.sh.new && mv $RB/dropcache_body.sh.new $RB/dropcache_body.sh
  cp $M/ramboost/dropcache_tuning.sh $RB/dropcache_tuning.sh.new && mv $RB/dropcache_tuning.sh.new $RB/dropcache_tuning.sh
  echo "APPS=$(grep -v '^#' $D/ram_apps.txt | grep . | tr '\n' ',' | sed 's/,$//')" > $RB/dropcache.conf
  echo NOTIFY=off >> $RB/dropcache.conf   # 8.8+: its own notification/menu needs dropcache_picker.dex (not shipped); Thor Tuner is the UI
}
ram_loop() {  # restarts the script after a stop (settings change); ends once ram_boost is off
  while load; [ "$ram_boost" = 1 ]; do ram_conf; sh $RB/dropcache_body.sh plus </dev/null >/dev/null 2>&1; sleep 10; done
}
apply_ram_boost() {
  : > $RB/dropcache_stop   # the running copy stops within 30 s; the loop starts it again with the new settings if still on
  [ "$ram_boost" = 1 ] && ! pgrep -f 'tt.sh _ramloop' >/dev/null && { setsid sh $M/tt.sh _ramloop </dev/null >/dev/null 2>&1 & }
  return 0
}

apply_all() { for k in speaker wifi_lowlatency tcp_tune fq_codel io_sched io_tune art_props; do apply_$k; done; }

# ---------- embedded Frosty (GMS freeze, doze, kernel/RAM tweaks, log killing...) ----------
# Same scripts and settings file as the Frosty module; this ports its WebUI's toggle -> action logic.
FP=$D/frosty/config/user_prefs
FS="sh $M/frosty/scripts/frosty.sh"
FKEYS="ENABLE_KERNEL_TWEAKS ENABLE_SYSTEM_PROPS ENABLE_BLUR_DISABLE ENABLE_LOG_KILLING ENABLE_KILL_TRACKING ENABLE_RAM_OPTIMIZER RAM_OPT_LEVEL MULTITASK_ENABLED MULTITASK_PROFILE ENABLE_DEEP_DOZE DEEP_DOZE_LEVEL DEEP_DOZE_ALWAYS ENABLE_CUSTOM_APP_DOZE ENABLE_BATTERY_SAVER BSS_SOUNDTRIGGER_DISABLED BSS_FULLBACKUP_DEFERRED BSS_KEYVALUEBACKUP_DEFERRED BSS_FORCE_STANDBY BSS_FORCE_BG_CHECK BSS_SENSORS_DISABLED BSS_GPS_MODE BSS_DATASAVER BSS_MAX_REFRESH ENABLE_SCREEN_OFF_OPT SOO_KILL_WIFI SOO_KILL_BT SOO_KILL_DATA SOO_KILL_NFC SOO_KILL_LOCATION SOO_KILL_SENSORS SOO_KILL_PANEL_LPM SOO_CONN_DELAY SOO_RESTORE_ON_UNLOCK SOO_RAM_CLEAN_MODE SOO_RAM_CLEAN_DELAY DISABLE_TELEMETRY DISABLE_BACKGROUND DISABLE_LOCATION DISABLE_CONNECTIVITY DISABLE_CLOUD DISABLE_PAYMENTS DISABLE_WEARABLES DISABLE_GAMES"
fval() { case "$1" in
  RAM_OPT_LEVEL) case $2 in moderate|maximum) ;; *) return 1;; esac ;;
  MULTITASK_PROFILE) case $2 in performance|balanced|powersaving) ;; *) return 1;; esac ;;
  DEEP_DOZE_LEVEL) case $2 in minimum|moderate|maximum) ;; *) return 1;; esac ;;
  SOO_RAM_CLEAN_MODE) case $2 in off|safe|aggressive|extreme) ;; *) return 1;; esac ;;
  *) case $2 in ''|*[!0-9]*) return 1;; esac ;;
esac; }
fget() { sed -n "s/^$1=//p" $FP | tail -1; }
frosty_apply() {  # $1 key, $2 new value; prints "reboot" when Frosty says it needs one
  on=$2; DZ="sh $M/frosty/scripts/deep_doze.sh"
  case $1 in
    ENABLE_KERNEL_TWEAKS) if [ $on = 1 ]; then $FS apply_kernel; else $FS revert_kernel; fi ;;
    ENABLE_BLUR_DISABLE) $FS apply_blur; echo reboot ;;
    ENABLE_LOG_KILLING) if [ $on = 1 ]; then $FS kill_logs; else $FS revert_logs; fi; echo reboot ;;
    ENABLE_KILL_TRACKING) if [ $on = 1 ]; then $FS kill_tracking; else $FS revert_tracking; fi ;;
    ENABLE_SYSTEM_PROPS) $FS apply_sysprops; echo reboot ;;
    ENABLE_SCREEN_OFF_OPT) if [ $on = 1 ]; then $FS apply_soo; else $FS revert_soo; fi ;;
    SOO_*) [ "$(fget ENABLE_SCREEN_OFF_OPT)" = 1 ] && { $FS revert_soo; $FS apply_soo; } ;;
    ENABLE_DEEP_DOZE) if [ $on = 1 ]; then $DZ freeze; else $DZ stock; fi ;;
    DEEP_DOZE_LEVEL|DEEP_DOZE_ALWAYS) [ "$(fget ENABLE_DEEP_DOZE)" = 1 ] && $DZ freeze ;;
    ENABLE_RAM_OPTIMIZER) if [ $on = 1 ]; then $FS apply_ram; else $FS revert_ram; fi ;;
    RAM_OPT_LEVEL) [ "$(fget ENABLE_RAM_OPTIMIZER)" = 1 ] && $FS apply_ram ;;
    MULTITASK_ENABLED) if [ $on = 1 ]; then $FS apply_multitask "$(fget MULTITASK_PROFILE)"; else $FS revert_multitask; fi ;;
    MULTITASK_PROFILE) [ "$(fget MULTITASK_ENABLED)" = 1 ] && $FS apply_multitask $on ;;
    ENABLE_CUSTOM_APP_DOZE) if [ $on = 1 ]; then sh $M/frosty/scripts/app_doze.sh apply; else sh $M/frosty/scripts/app_doze.sh revert; fi; echo reboot ;;
    ENABLE_BATTERY_SAVER) if [ $on = 1 ]; then $FS apply_bss; else $FS revert_bss; fi ;;
    BSS_*) [ "$(fget ENABLE_BATTERY_SAVER)" = 1 ] && $FS apply_bss ;;
    DISABLE_*) c=$(echo ${1#DISABLE_} | tr A-Z a-z); if [ $on = 1 ]; then $FS freeze_category $c; else $FS unfreeze_category $c; fi ;;
  esac
}
fdedupe() {  # Frosty's restart doesn't stop the previous monitor: keep only the one in its pid file
  for pair in screen_off_opt.sh:soo_monitor deep_doze.sh:screen_monitor; do
    keep=$(cat $D/frosty/tmp/${pair#*:}.pid 2>/dev/null)
    for p in $(ps -ef | awk -v s="frosty/scripts/${pair%%:*}" '$3==1 && index($0,s) {print $2}'); do [ "$p" = "$keep" ] || kill -9 $(ps -o pid= --ppid $p) $p 2>/dev/null; done
  done
}
cmd_fset() {
  case " $FKEYS " in *" $1 "*) ;; *) echo "bad key"; return 1;; esac
  fval "$1" "$2" || { echo "bad value"; return 1; }
  if grep -q "^$1=" $FP; then sed -i "s|^$1=.*|$1=$2|" $FP; else echo "$1=$2" >> $FP; fi
  log "frosty $1=$2"
  # output to a file, not a pipe: daemons Frosty (re)starts keep the fd open and a pipe would never close
  frosty_apply "$1" "$2" </dev/null >$D/fset.out 2>&1
  fdedupe
  grep -qx reboot $D/fset.out && echo reboot || echo ok
}
fjson() { awk -F= -v keys="$FKEYS" 'BEGIN{n=split(keys,k," ")} {v[$1]=$2} END{printf "\"fr\":{"; for(i=1;i<=n;i++) printf "\"%s\":\"%s\",",k[i],v[k[i]]; printf "\"_\":0},"}' $FP; }

# ---------- jobs ----------
lock() { mkdir $D/lock 2>/dev/null || { log "skip $1: another job running"; return 1; }; }
unlock() { rmdir $D/lock 2>/dev/null; }
listed() { grep -qxF "$1" $D/$2.txt 2>/dev/null; }

wipe_caches() {  # each <pkg>/cache dir given, emptied unless the package is whitelisted
  for d in "$@"; do p=${d%/cache}; p=${p##*/}; listed $p whitelist || rm -rf "$d"/* "$d"/.[!.]* 2>/dev/null; done
}
job_clean() {  # what ClearBox did on its timers, on one schedule
  lock clean || return 1
  before=$(df -k /data | awk 'NR==2{print $4}')
  [ "$clean_app_cache" = 1 ] && wipe_caches /data/data/*/cache /data/user_de/0/*/cache
  [ "$clean_ext_cache" = 1 ] && wipe_caches /data/media/0/Android/data/*/cache
  [ "$clean_logs" = 1 ] && rm -rf /data/tombstones/* /data/anr/* /data/system/dropbox/* 2>/dev/null
  [ "$clean_thumbs" = 1 ] && find /data/media/0 -maxdepth 3 -type d -name .thumbnails -not -path '*/Android/*' -exec rm -rf {} + 2>/dev/null
  [ "$clean_empty_dirs" = 1 ] && find /data/media/0 -mindepth 2 -type d -empty -not -path '/data/media/0/Android*' -delete 2>/dev/null
  after=$(df -k /data | awk 'NR==2{print $4}')
  [ "$clean_trim" = 1 ] && sm idle-maint run   # Android's own fstrim + F2FS GC
  state_set last_clean $(now); log "clean: freed $(( (after - before) / 1024 )) MB"
  notify clean "Cleaned: $(( (after - before) / 1024 )) MB freed (caches, logs, thumbnails). Next clean in $clean_days days."
  unlock
}

rank() { case $1 in everything) echo 4;; speed) echo 3;; speed-profile) echo 2;; *) echo 0;; esac; }
dexopt_todo() {  # user apps compiled below mode $1 (default dexopt_mode)
  want=$(rank ${1:-$dexopt_mode})
  user=" $(pm list packages -3 | sed 's/package://' | tr '\n' ' ') "
  dumpsys package dexopt | awk '/^  \[/{p=substr($1,2,length($1)-2); next} p!="" && /status=/{match($0,/status=[a-z-]+/); print p, substr($0,RSTART+7,RLENGTH-7); p=""}' |
  while read p s; do
    case "$user" in *" $p "*) ;; *) continue;; esac
    [ $(rank $s) -lt $want ] || continue
    listed $p dexopt_exclude || echo $p
  done
}
job_dexopt() {  # $1=sched: stop as soon as the Thor is used again
  lock dexopt || return 1
  n=0; paused=
  for p in $(dexopt_todo); do
    [ "$1" = sched ] && ! idle && { paused=1; log "dexopt: paused, Thor in use"; break; }
    if cmd package compile -m $dexopt_mode $p >/dev/null 2>&1; then n=$((n + 1)); else log "dexopt: $p failed"; fi
  done
  [ -z "$paused" ] && { rm -f $D/pending; state_set last_dexopt $(now); state_set app_seen $(stat -c %Y /data/app); }
  log "dexopt: $n apps compiled ($dexopt_mode)"
  [ $n -gt 0 ] && notify dexopt "Compiled $n app$([ $n -gt 1 ] && echo s) for speed ($dexopt_mode)$([ -n "$paused" ] && echo ', the rest when the Thor is idle again')."
  unlock
}

# New/updated app = new ~~ dir in /data/app. Event-driven via inotifyd (toybox masks are broken, so onapp.sh filters).
install_watch() { chmod 755 $M/onapp.sh; exec inotifyd $M/onapp.sh /data/app; }
apply_dexopt_install() {  # watcher only while needed: with no mask inotifyd forks onapp.sh for every open/read in /data/app
  if [ "$dexopt_install" = 1 ]; then pgrep -f 'inotifyd .*onapp.sh' >/dev/null || { setsid sh $M/tt.sh _watch </dev/null >/dev/null 2>&1 & }
  else pkill -f 'inotifyd .*onapp.sh'; fi
}
on_installed() {
  load; [ "$dexopt_install" = 1 ] && [ ! -f $D/inst.busy ] || return 0   # full compiles: sched_loop, once idle
  touch $D/inst.busy; sleep 20; job_install; rm -f $D/inst.busy   # 20 s lets the install (and update bursts) finish
}
job_install() {  # quick speed-profile pass right after install (hot code from the app's profile)
  lock install || return 1
  for p in $(dexopt_todo speed-profile); do
    cmd package compile -m speed-profile $p >/dev/null 2>&1 && log "install: $p speed-profile"
  done
  unlock
}

sched_loop() {  # wakes every 10 min (first pass 2 min after boot, once Wi-Fi is up); jobs run while the Thor is idle (clean: asleep, or anyway once 3 days overdue)
  nap=120
  while true; do
    sleep $nap || sleep 600; nap=600   # a failed sleep must never turn this into a busy loop
    load; t=$(now)
    if [ "$clean_auto" = 1 ] && [ $((t - ${last_clean:-0})) -ge $((clean_days * 86400)) ]; then
      { asleep || [ $((t - ${last_clean:-0})) -ge $(( (clean_days + 3) * 86400)) ]; } && job_clean
    fi
    # new or updated apps (/data/app changes) or a pass that was paused: compile what is below dexopt_mode once idle
    if [ "$dexopt_auto" = 1 ] && [ "$(stat -c %Y /data/app)" != "${app_seen:-0}" ] && batt_ok && idle; then job_dexopt sched; fi
    [ "$fq_codel" = 1 ] && apply_fq_codel   # Wi-Fi off/on recreates the queues
    [ "$io_tune" = 1 ] && apply_io_tune
    [ $(wc -c < $LOG) -gt 262144 ] && mv $LOG $LOG.old
  done
}

install_app() {  # keep the bundled control app installed + granted root
  [ -f $M/ThorTuner.apk ] || return 0
  h=$(md5sum $M/ThorTuner.apk | cut -c1-32)
  if [ "$(cat $D/apk.md5 2>/dev/null)" != "$h" ] || ! pm path $APP >/dev/null 2>&1; then
    cp $M/ThorTuner.apk /data/local/tmp/tt.apk && pm install -r /data/local/tmp/tt.apk >/dev/null 2>&1 && echo $h > $D/apk.md5
    rm -f /data/local/tmp/tt.apk; log "app installed"
  fi
  if command -v magisk >/dev/null 2>&1; then uid=$(stat -c %u /data/data/$APP 2>/dev/null)
    [ -n "$uid" ] && magisk --sqlite "REPLACE INTO policies (uid,policy,until,logging,notification) VALUES($uid,2,0,0,0)" >/dev/null
  fi
}

# ---------- app interface ----------
json_status() {
  load
  printf '{'
  for k in $KEYS; do eval "printf '\"%s\":\"%s\",' $k \"\$$k\""; done
  printf '"last_clean":%s,"last_dexopt":%s,"now":%s,' ${last_clean:-0} ${last_dexopt:-0} $(now)
  printf '"cpu_t":%s,"gpu_t":%s,"bat_t":%s,"bat":%s,' $(temps) $(( $(cat /sys/class/power_supply/battery/temp) / 10 )) $(cat /sys/class/power_supply/battery/capacity)
  up() { pgrep -f "$1" >/dev/null && echo 1 || echo 0; }
  printf '"perf_mode":"%s","dsp":%s,"sched":%s,"watch":%s,"pending":%s,"frosty":%s,' "$(settings get system performance_mode)" $(up '^app_process / ThorDsp') $(up 'tt.sh _sched') $(up 'inotifyd .*onapp.sh') $([ -f $D/pending ] && echo 1 || echo 0) $([ -f $D/frosty/tmp/applied ] && echo 1 || echo 0)
  fjson
  printf '"qdisc":"%s","io":"%s","data_free_gb":%s,' "$(tc qdisc show dev wlan0 | awk '/parent/{print $2; exit}')" "$(sed 's/.*\[\(.*\)\].*/\1/' /sys/block/sda/queue/scheduler)" $(( $(df -k /data | awk 'NR==2{print $4}') / 1048576 ))
  [ "$1" = full ] && printf '"dexopt_todo":%s,' $(dexopt_todo | grep -c .)
  printf '"govd":%s,"gov_live":%s,' $(up '^app_process / ThorGov') "$(cat /dev/tt_gov.json 2>/dev/null || echo '{}')"
  printf '"busy":%s}\n' $([ -d $D/lock ] && echo 1 || echo 0)
}

cmd_set() {
  case " $KEYS " in *" $1 "*) ;; *) echo "bad key"; return 1;; esac
  case "$2" in ''|*[!a-z0-9-]*) echo "bad value"; return 1;; esac
  touch $CFG; sed -i "/^$1=/d" $CFG; echo "$1=$2" >> $CFG
  load; log "set $1=$2"
  type apply_$1 >/dev/null 2>&1 && apply_$1
  case "$REBOOT_KEYS" in *" $1 "*) echo reboot;; *) echo ok;; esac
}

case "$1" in
  boot)
    load; [ -f $D/state ] || { state_set last_clean $(now); state_set last_dexopt $(now); }   # first jobs one interval after install
    rm -f $D/pending
    if ! command -v magisk >/dev/null 2>&1; then                 # no Magisk: run the post-fs-data overlays ourselves
      sh $M/post-fs-data.sh >/dev/null 2>&1
      [ "$speaker" = 1 ] && setprop ctl.restart audioserver     # overlay bound late; make audioserver re-read it
    fi
    apply_all >/dev/null 2>&1; install_app; apply_bottom_keys >/dev/null 2>&1
    rm -f $D/inst.busy; rmdir $D/lock 2>/dev/null
    setsid sh $M/tt.sh _sched </dev/null >/dev/null 2>&1 &
    apply_dexopt_install
    setsid sh $M/frosty/service.sh </dev/null >/dev/null 2>&1 &
    setsid sh $M/tt.sh _gov </dev/null >/dev/null 2>&1 &
    rm -f $RB/dropcache_stop; [ "$ram_boost" = 1 ] && { setsid sh $M/tt.sh _ramloop </dev/null >/dev/null 2>&1 & }
    log "boot: applied" ;;
  _gov)  # performance daemon (clocks, refresh rate, fan, bottom screen); restarted if it ever exits
    # cpus 1-2 (little): the daemon must not load the mid/big cores whose load it measures
    while true; do CLASSPATH=$M/thorgov.dex taskset 6 app_process / ThorGov >>$D/gov.out 2>&1; log "gov daemon exited ($?), restarting"; sleep 5; done ;;
  _dsploop) dsp_loop ;;
  _ramloop) ram_loop ;;
  _sched) sched_loop ;;
  _watch) install_watch ;;
  _installed) on_installed ;;
  _job) load; job_$2 manual ;;
  recommended)  # apply the bundled recommended settings (recommended.prop + recommended_frosty.prop); only keys that differ are set
    load; rec_r=ok; rec_n=0
    while IFS='=' read -r rec_k rec_v; do case "$rec_k" in ''|\#*) continue;; esac
      eval "rec_c=\"\$$rec_k\""; [ "$rec_c" = "$rec_v" ] && continue
      cmd_set "$rec_k" "$rec_v" </dev/null >$D/rec.out 2>&1; rec_n=$((rec_n+1))   # to a file: daemons started by apply_* keep a pipe open
      grep -qx reboot $D/rec.out && rec_r=reboot
    done < $M/recommended.prop
    while IFS='=' read -r rec_k rec_v; do case "$rec_k" in ''|\#*) continue;; esac
      [ "$(fget "$rec_k")" = "$rec_v" ] && continue
      cmd_fset "$rec_k" "$rec_v" </dev/null >$D/rec.out 2>&1; rec_n=$((rec_n+1))
      grep -qx reboot $D/rec.out && rec_r=reboot
    done < $M/recommended_frosty.prop
    rm -f $D/rec.out; log "recommended: $rec_n changed"; echo $rec_r ;;
  status) json_status $2 ;;
  set) cmd_set "$2" "$3" ;;
  fset) cmd_fset "$2" "$3" ;;
  run)
    load
    case "$2" in
      clean|dexopt) setsid sh $M/tt.sh _job $2 </dev/null >/dev/null 2>&1 & echo started ;;
      trim) sm idle-maint run; log "trim: started"; echo started ;;
      relearn) rm -f $D/gov_learn.prop; touch $D/gov_learn.prop; log "governor: relearn all apps"; echo ok ;;
      *) echo "bad job" ;;
    esac ;;
  list)
    case "$3" in
      whitelist|dexopt_exclude|gov_exclude|gov_handsoff|bottom_keep|ram_apps) f=$D/$3.txt ;;
      gov_hz) f=$D/gov_hz.txt
        if [ "$2" = set ]; then grep -E '^[A-Za-z0-9._]+=(60|120)$' > $f; log "list gov_hz saved"; echo ok; else grep -v '^#' $f | grep .; fi; exit 0 ;;
      doze_whitelist|doze_patches) f=$D/frosty/config/$3.txt ;;   # Frosty: deep doze exclusions / custom app doze
      *) echo "bad list"; exit 1;; esac
    if [ "$2" = set ]; then
      grep -E '^[A-Za-z0-9._]+$' > $f; log "list $3 saved"; echo ok
      [ $3 = ram_apps ] && { load; apply_ram_boost; }
      [ $3 = doze_whitelist ] && [ "$(fget ENABLE_DEEP_DOZE)" = 1 ] && { setsid sh $M/frosty/scripts/deep_doze.sh freeze </dev/null >/dev/null 2>&1 & }
      [ $3 = doze_patches ] && [ "$(fget ENABLE_CUSTOM_APP_DOZE)" = 1 ] && { setsid sh $M/frosty/scripts/app_doze.sh apply </dev/null >/dev/null 2>&1 & }
    else grep -v '^#' $f 2>/dev/null | grep .; fi ;;
  bg)  # per-app background battery (appop RUN_ANY_IN_BACKGROUND) and background data (netpolicy blacklist), what EnforceDoze listed.
        # Both are stored by Android itself, so nothing to reapply at boot. bg list -> "pkg uid bat data" | bg set <pkg> bat|data 0|1
    if [ "$2" = list ]; then
      bl=" $(cmd netpolicy list restrict-background-blacklist | sed 's/.*: *//') "
      ig=" $(cmd appops query-op RUN_ANY_IN_BACKGROUND ignore | tr '\n' ' ') "
      pm list packages -3 -U | sed 's/^package://; s/ uid:\([0-9]*\).*/ \1/' | while read p u; do
        b=1; d=1; case "$ig" in *" $p "*) b=0;; esac; case "$bl" in *" $u "*) d=0;; esac; echo "$p $u $b $d"; done
    else
      p=$3; echo "$p" | grep -qE '^[A-Za-z0-9._]+$' || { echo "bad package"; exit 1; }
      u=$(pm list packages -U "$p" | sed -n "s/^package:$p uid:\([0-9]*\).*/\1/p" | head -1); [ -n "$u" ] || { echo "not installed"; exit 1; }
      case "$4$5" in
        bat1) cmd appops set $p RUN_ANY_IN_BACKGROUND allow ;;
        bat0) case " $CORE " in *" $p "*) echo "core service: restricting it makes Android kill and restart it over and over"; exit 1;; esac
              cmd appops set $p RUN_ANY_IN_BACKGROUND ignore; am make-uid-idle $p >/dev/null 2>&1 ;;
        data1) cmd netpolicy remove restrict-background-blacklist $u ;;
        data0) cmd netpolicy add restrict-background-blacklist $u ;;
        *) echo "bad args"; exit 1 ;; esac
      log "background $4 $5 for $p"; echo ok
    fi ;;
  log) tail -n 60 $LOG 2>/dev/null ;;
  flog) tail -n 40 $D/frosty/logs/boot.log $D/frosty/logs/services.log 2>/dev/null ;;
  glog) tail -n 60 $D/gov.log 2>/dev/null ;;
  rlog) tail -n 60 $RB/dropcache_log.txt 2>/dev/null ;;
  learned) grep -E '@[0-9]+=|\.(bound|oku)=' $D/gov_learn.prop 2>/dev/null ;;  # per-game caps/floors, CPU-GPU bound, held load
  *) echo "usage: tt.sh boot|status [full]|set k v|fset K v|run clean|dexopt|trim|relearn|list get|set name|bg list|set|log|flog|glog|rlog|learned" ;;
esac
