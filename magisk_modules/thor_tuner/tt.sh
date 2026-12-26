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

KEYS="launch_boost led_ambient speaker wifi_lowlatency tcp_tune fq_codel io_sched io_tune art_props dexopt_install dexopt_auto dexopt_mode clean_auto clean_days clean_app_cache clean_ext_cache clean_logs clean_thumbs clean_empty_dirs clean_trim gov gov_hz gov_fan fan_profile temp_limit gov_sleep sleep_saver sleep_freeze lid_guard bottom_blank bottom_pause bottom_dash bottom_apps bottom_delay ayn_dash bottom_keys home_kill core_park game_prio mem_tune ram_boost pad_layout gov_floor standby standby_s led_mode led_game led_c1 led_c2 led_c3 led_c4 led_link led_speed led_bri led_lowbatt led_heat led_charge crash_send"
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
start_once() { pgrep -f "tt.sh $1\$" >/dev/null || { setsid sh $M/tt.sh $1 </dev/null >/dev/null 2>&1 & }; }   # a tt.sh loop unless one runs (any install path)
# one key=value in a settings file, swapped in whole: a reader (governor, app) or a power cut never meets a file with the key missing
kv_put() { touch $1; { grep -v "^$2=" $1; echo "$2=$3"; } > $1.tt$$ && mv -f $1.tt$$ $1; }
# a settings lock names its process: one left by a killed process is taken over at once (was: the next tap waited 60-90 s). $1 dir, $2 longest wait (1/10 s)
klock() { kl_n=0
  until mkdir $1 2>/dev/null; do kl_p=$(cat $1/pid 2>/dev/null)
    if [ -n "$kl_p" ] && [ ! -d /proc/$kl_p ] && mkdir $1.tk 2>/dev/null; then   # .tk: one taker at a time, and it looks again
      [ "$(cat $1/pid 2>/dev/null)" = "$kl_p" ] && rm -rf $1; rmdir $1.tk; continue; fi
    kl_n=$((kl_n + 1)); [ $kl_n -ge $2 ] && { log "${1##*/}: stuck lock broken"; rm -rf $1 $1.tk; kl_n=0; }; sleep 0.1; done
  echo $$ > $1/pid; }
kunlock() { rm -rf $1; }
pkg_ok() { case "$1" in android) return 0 ;; ''|.*|*.|*..*|*[!A-Za-z0-9._]*) return 1 ;; *.*) return 0 ;; esac; return 1; }   # a package name, never a path piece ("..")
state_set() { kv_put $D/state "$1" "$2"; }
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
    # log appended (was overwritten at each start: a restart hid why the last one ended), rotated at 64 KB
    DL=/data/local/tmp/thordsp.log; [ "$(stat -c %s $DL 2>/dev/null || echo 0)" -gt 65536 ] && mv -f $DL $DL.1
    echo "$(date '+%F %T') ThorDsp start" >> $DL
    if [ "$HAVE_SU" = 1 ]; then su 1000 -c 'CLASSPATH=/data/local/tmp/thordsp.dex app_process / ThorDsp' >>$DL 2>&1
    else CLASSPATH=/data/local/tmp/thordsp.dex app_process / ThorDsp >>$DL 2>&1; fi
    r=$?; echo "$(date '+%F %T') ThorDsp exited ($r)" >> $DL; crash_note "speaker DSP" $r $DL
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
  # v5.6 audit: background Wi-Fi/Bluetooth scanning is put back as it was when the setting goes off (it stayed off for good before)
  B=$D/scan_stock
  if [ "$wifi_lowlatency" = 1 ]; then
    [ -f $B ] || echo "$(settings get global wifi_scan_always_enabled) $(settings get global ble_scan_always_enabled)" > $B
    settings put global wifi_scan_always_enabled 0; settings put global ble_scan_always_enabled 0
  elif [ -f $B ]; then
    read w b < $B; case $w in 0|1) settings put global wifi_scan_always_enabled $w ;; esac; case $b in 0|1) settings put global ble_scan_always_enabled $b ;; esac; rm -f $B
  fi
}
apply_tcp_tune() {
  P=/proc/sys/net; B=$D/tcp_stock
  # v5.6 audit: the values found before the first change are saved and put back when off (it wrote fixed "stock" numbers and left rmem_max/wmem_max raised)
  # (a value already at ours, e.g. updated while on, is saved only once it reads different: after the next reboot)
  for f in ipv4/tcp_rmem=4096_1048576_16777216 ipv4/tcp_wmem=4096_1048576_16777216 core/rmem_max=16777216 core/wmem_max=16777216 ipv4/tcp_notsent_lowat=16384 core/netdev_max_backlog=5000 ipv4/tcp_slow_start_after_idle=0 ipv4/tcp_fastopen=3 ipv4/tcp_mtu_probing=1; do
    t=${f#*=}; f=$P/${f%%=*}; [ -f $f ] || continue; grep -q "^$f " $B 2>/dev/null && continue; v=$(cat $f | tr -s ' \t' ' '); [ "$v" = "$(echo $t | tr _ ' ')" ] || echo "$f $v" >> $B; done
  if [ "$tcp_tune" = 1 ]; then  # bigger windows for speed, small unsent queue + no idle slow-start for latency
    echo 4096 1048576 16777216 > $P/ipv4/tcp_rmem; echo 4096 1048576 16777216 > $P/ipv4/tcp_wmem
    echo 16777216 > $P/core/rmem_max; echo 16777216 > $P/core/wmem_max
    echo 16384 > $P/ipv4/tcp_notsent_lowat; echo 5000 > $P/core/netdev_max_backlog
    echo 0 > $P/ipv4/tcp_slow_start_after_idle; echo 3 > $P/ipv4/tcp_fastopen; echo 1 > $P/ipv4/tcp_mtu_probing
  else
    while read f v; do case $f in $P/*) echo "$v" > $f ;; esac; done < $B 2>/dev/null
    for f in ipv4/tcp_notsent_lowat=4294967295 core/netdev_max_backlog=1000 ipv4/tcp_slow_start_after_idle=1 ipv4/tcp_fastopen=1 ipv4/tcp_mtu_probing=0; do  # not saved yet: the Thor's stock
      grep -q "^$P/${f%%=*} " $B 2>/dev/null || echo ${f#*=} > $P/${f%%=*}; done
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

apply_led_bri() {  # stick light brightness = Odin's own setting (its quick settings slider and the governor's heat dim use it)
  case "$led_bri" in ''|*[!0-9]*) return ;; esac; [ "$led_bri" -gt 100 ] && led_bri=100
  settings put system led_light_brightness_percent $(awk "BEGIN{print $led_bri/100}")
}
apply_all() { for k in speaker wifi_lowlatency tcp_tune fq_codel io_sched io_tune art_props; do apply_$k; done; }

# minimum clocks back to their lowest: a governor killed while something loads (kill -9, a crash) can't undo its own full-speed minimums
gov_unpin() {
  for p in 0 3 7; do q=/sys/devices/system/cpu/cpufreq/policy$p; [ -f $q/cpuinfo_min_freq ] && cat $q/cpuinfo_min_freq > $q/scaling_min_freq; done
  k=/sys/class/kgsl/kgsl-3d0; n=$(cat $k/num_pwrlevels 2>/dev/null); [ "${n:-0}" -gt 1 ] && echo $((n - 1)) > $k/min_pwrlevel
  echo 547000 > /sys/devices/system/cpu/bus_dcvs/DDR/24091000.qcom,bwmon-ddr/min_freq
} 2>/dev/null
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
  # v5.6 audit: one Frosty change at a time (two taps at once raced on sed -i of user_prefs and shared one fset.out); stale lock broken after 90 s
  klock $D/fset.lock 900
  if grep -q "^$1=" $FP; then sed "s|^$1=.*|$1=$2|" $FP > $FP.tt && mv -f $FP.tt $FP; else echo "$1=$2" >> $FP; fi || { kunlock $D/fset.lock; echo "couldn't save (storage full?)"; return 1; }
  log "frosty $1=$2"
  # output to a file, not a pipe: daemons Frosty (re)starts keep the fd open and a pipe would never close
  frosty_apply "$1" "$2" </dev/null >$D/fset.out 2>&1
  fdedupe
  grep -qx reboot $D/fset.out && r=reboot || r=ok
  kunlock $D/fset.lock; echo $r
}
fjson() { awk -F= -v keys="$FKEYS" 'BEGIN{n=split(keys,k," ")} {v[$1]=$2} END{printf "\"fr\":{"; for(i=1;i<=n;i++) printf "\"%s\":\"%s\",",k[i],v[k[i]]; printf "\"_\":0},"}' $FP; }

# ---------- health + repair (v5.6): what is and isn't working, per part, and a one-tap repair for what can be fixed
# health: one line per part "id<TAB>state<TAB>name<TAB>why<TAB>repair" ; state ok | fail | warn | off (turned off) | na (not supported here)
hl() { printf '%s\t%s\t%s\t%s\t%s\n' "$@"; }
up1() { pgrep -f "$1" >/dev/null; }
health() {
  load; today=$(date '+%m-%d')
  if command -v magisk >/dev/null 2>&1; then hl root ok "Root" "Magisk $(magisk -v 2>/dev/null | cut -d: -f1)" ""
  else hl root ok "Root" "No Magisk: AYN's root service (pservice)" ""; fi
  if [ "$gov" != 1 ]; then hl gov off "Autopilot" "Turned off in Performance" ""
  elif up1 '^app_process / ThorGov'; then
    a=$(( $(now) - $(stat -c %Y /dev/tt_gov.json 2>/dev/null || echo 0) ))
    n=$(grep "^$today.*gov daemon exited" $LOG 2>/dev/null | grep -vcE '\((143|137)\)')   # 143/137 = stopped on purpose (update, repair)
    if [ $a -gt 30 ]; then hl gov fail "Autopilot" "Running but not answering (no status for ${a} s)" gov
    elif [ "${n:-0}" -gt 2 ]; then hl gov warn "Autopilot" "Running, restarted $n times today after a crash (sent with error reports)" ""
    else hl gov ok "Autopilot" "Running: clocks, fan, refresh rate, standby, Thor Manager" ""; fi
  elif grep -q "unsupported hardware" $LOG 2>/dev/null; then hl gov na "Autopilot" "This device isn't an AYN Thor (SD8G2): the governor stays off" ""
  else hl gov fail "Autopilot" "Not running" gov; fi
  if [ "$speaker" != 1 ]; then hl dsp off "Speaker DSP" "Speaker tuning is off" ""
  elif up1 '^app_process / ThorDsp'; then
    if tail -n 3 /data/local/tmp/thordsp.log 2>/dev/null | grep -q "lost the effect\|effect gone"; then hl dsp warn "Speaker DSP" "Running, re-attaching its sound effect" ""
    else hl dsp ok "Speaker DSP" "Running on the speaker output" ""; fi
  else hl dsp fail "Speaker DSP" "Not running" dsp; fi
  z=$(getprop ro.dalvik.vm.native.bridge)
  case "$z" in *zygisk*) [ -s $D/Lossless.dll ] && hl fg ok "Frame generation" "Zygisk on, ZeroFG and Lossless ready" "" || hl fg ok "Frame generation" "Zygisk on, ZeroFG ready. Lossless is optional: it needs your own Lossless.dll" "" ;;
    *) hl fg na "Frame generation" "Needs Magisk with Zygisk on (Magisk > Settings > Zygisk, then reboot)" "" ;; esac
  if [ "$standby" != 1 ]; then hl standby off "Standby" "Turned off" ""
  elif up1 '^app_process / ThorGov'; then hl standby ok "Standby" "Handled by the Autopilot daemon" ""
  else hl standby fail "Standby" "Needs the Autopilot daemon, which isn't running" gov; fi
  if [ -z "$(settings get system led_light_brightness_percent 2>/dev/null | grep -v null)" ]; then hl lights na "Lights" "This firmware has no stick light setting" ""
  else hl lights ok "Lights" "Stick lights: $(settings get system led_light_brightness_percent | awk '{printf "%d%%", $1*100+0.5}')" ""; fi
  up1 'tt.sh _sched' && hl sched ok "Scheduler" "Cleaning and app compile timers" "" || hl sched fail "Scheduler" "Not running: timed cleaning and compiling stopped" sched
  if [ "$dexopt_install" = 1 ]; then up1 'inotifyd .*onapp.sh' && hl watch ok "Install watcher" "New apps get compiled" "" || hl watch fail "Install watcher" "Not running: new apps won't be compiled" watch
  else hl watch off "Install watcher" "Compile on install is off" ""; fi
  if [ -f $D/frosty/tmp/applied ]; then hl frosty ok "Frosty" "Battery and background tweaks applied" ""
  elif up1 'frosty/service.sh'; then hl frosty warn "Frosty" "Still applying" ""
  else hl frosty fail "Frosty" "Not applied" frosty; fi
  # kernel values against what the settings ask for
  bad=
  [ "$io_sched" = 1 ] && ! grep -q '\[mq-deadline\]' /sys/block/sda/queue/scheduler 2>/dev/null && bad="$bad I/O scheduler,"
  [ "$io_tune" = 1 ] && [ "$(cat /sys/block/sda/queue/read_ahead_kb 2>/dev/null)" != 128 ] && bad="$bad read-ahead,"
  [ "$tcp_tune" = 1 ] && [ "$(cat /proc/sys/net/ipv4/tcp_notsent_lowat)" != 16384 ] && bad="$bad TCP tuning,"
  [ "$fq_codel" = 1 ] && ip link show wlan0 2>/dev/null | grep -q 'state UP' && ! tc qdisc show dev wlan0 2>/dev/null | grep -q fq_codel && bad="$bad Wi-Fi queue,"
  [ "$wifi_lowlatency" = 1 ] && [ "$(settings get global wifi_scan_always_enabled)" = 1 ] && bad="$bad Wi-Fi scanning,"
  if [ -n "$bad" ] && [ "$(cut -d. -f1 /proc/uptime)" -lt 240 ]; then hl kernel warn "System values" "Still being applied after the start:${bad%,}" "" # Wi-Fi comes up after our first pass; _sched sets them again at 2 min
  elif [ -n "$bad" ]; then hl kernel fail "System values" "Not in force:${bad%,} (something changed them back)" kernel
  else hl kernel ok "System values" "Every system value matches your settings" ""; fi
  # settings file: unreadable lines, keys twice, a write lock left behind by a killed process
  cb=$(grep -cvE '^([a-z0-9_]+=[a-z0-9-]*)?$' $CFG 2>/dev/null); cd=$(sed -n 's/=.*//p' $CFG 2>/dev/null | sort | uniq -d | grep -c .)
  st=; for l in $D/set.lock $D/fset.lock; do [ -d $l ] && [ $(( $(now) - $(stat -c %Y $l) )) -gt 120 ] && st=1; done
  [ -d $D/lock ] && [ $(( $(now) - $(stat -c %Y $D/lock) )) -gt 7200 ] && st=1
  if [ "${cb:-0}" -gt 0 ] || [ "${cd:-0}" -gt 0 ] || [ -n "$st" ]; then hl config fail "Settings file" "$([ "${cb:-0}" -gt 0 ] && echo "$cb broken line(s) ")$([ "${cd:-0}" -gt 0 ] && echo "$cd setting(s) saved twice ")$([ -n "$st" ] && echo "a stuck save lock")" config
  else hl config ok "Settings file" "Saved settings read back fine" ""; fi
  # other Magisk modules that fight over the same things
  cf=; for m in /data/adb/modules/*; do id=${m##*/}; [ "$id" = thor_tuner ] && continue; [ -f $m/disable ] || [ -f $m/remove ] && continue
    case "$id" in *frosty*|*clearbox*|*ClearBox*|*uperf*|*scene*|*fde*|*ktweak*|*KTweak*|*lkt*|*thermal*|*governor*|*fps*|*FPS*|*gpu_turbo*|thor_louder_speaker|*audio*|*dolby*|*viper*|*Viper*) cf="$cf $(sed -n 's/^name=//p' $m/module.prop 2>/dev/null | head -c 40)," ;; esac; done
  [ -d /data/thor_tuner ] && [ -d /data/adb/modules/thor_tuner ] && cf="$cf the No Magisk install (/data/thor_tuner),"
  [ -n "$cf" ] && hl modules warn "Other modules" "May fight Thor Tuner:${cf%,}. Disable them in Magisk if something acts up" "" || hl modules ok "Other modules" "No conflicting modules" ""
  fr=$(( $(df -k /data | awk 'NR==2{print $4}') / 1024 ))
  [ $fr -lt 1024 ] && hl storage warn "Storage" "Only $fr MB free: logs, clips and compiling may fail" "" || hl storage ok "Storage" "$(( fr / 1024 )) GB free" ""
}
repair() {
  load; r=
  case " $1 " in *" all "*|*" config "*) # keep the last value of each key, drop unreadable lines; stale locks off
    klock $D/set.lock 50
    grep -E '^[a-z0-9_]+=[a-z0-9-]*$' $CFG 2>/dev/null | awk -F= '{v[$1]=$0; if(!($1 in o)){o[$1]=++n; k[n]=$1}} END{for(i=1;i<=n;i++) print v[k[i]]}' > $CFG.tt && mv -f $CFG.tt $CFG
    kunlock $D/set.lock; klock $D/fset.lock 50; kunlock $D/fset.lock; [ -d $D/lock ] && [ $(( $(now) - $(stat -c %Y $D/lock) )) -gt 7200 ] && rm -rf $D/lock; lock_free; r="$r settings," ;; esac
  case " $1 " in *" all "*|*" kernel "*) apply_all >/dev/null 2>&1; r="$r system values," ;; esac
  case " $1 " in *" all "*|*" gov "*) [ "$gov" = 1 ] && { up1 '^app_process / ThorGov' && ! [ $(( $(now) - $(stat -c %Y /dev/tt_gov.json 2>/dev/null || echo 0) )) -gt 30 ] || { pkill -f '^app_process / ThorGov'; sleep 1; start_once _gov; r="$r Autopilot,"; }; } ;; esac
  case " $1 " in *" all "*|*" dsp "*) [ "$speaker" = 1 ] && ! up1 '^app_process / ThorDsp' && { pkill -f 'tt.sh _dsploop'; apply_speaker >/dev/null 2>&1; r="$r Speaker DSP,"; } ;; esac
  case " $1 " in *" all "*|*" sched "*) up1 'tt.sh _sched' || { start_once _sched; r="$r scheduler,"; } ;; esac
  case " $1 " in *" all "*|*" watch "*) [ "$dexopt_install" = 1 ] && ! up1 'inotifyd .*onapp.sh' && { apply_dexopt_install >/dev/null 2>&1; r="$r install watcher,"; } ;; esac
  case " $1 " in *" all "*|*" frosty "*) [ -f $D/frosty/tmp/applied ] || up1 'frosty/service.sh' || { setsid sh $M/frosty/service.sh </dev/null >/dev/null 2>&1 & r="$r Frosty,"; } ;; esac
  chmod 755 /data/adb/service.d 2>/dev/null
  log "repair ($1):${r%,}"; echo "ok${r%,}"
}

# ---------- battery (v5.6): health over time, charging, gaming time, background drain and sleep reports (both written by ThorGov)
bv() { bv_v=; read -r bv_v < $B/$1; echo "${bv_v:-$2}"; } 2>/dev/null   # one battery reading, or $2: an empty one made the whole answer unreadable
batt_json() {
  B=/sys/class/power_supply/battery; f=$(cat $B/charge_full 2>/dev/null || echo 0); d=$(cat $B/charge_full_design 2>/dev/null || echo 0); cy=$(cat $B/cycle_count 2>/dev/null || echo -1)
  t=$(date +%Y-%m-%d); [ "$f" -gt 0 ] && ! grep -q "^$t " $D/batt_hist.tsv 2>/dev/null && echo "$t $f $cy" >> $D/batt_hist.tsv   # one capacity reading a day
  printf '{"full":%s,"design":%s,"cycles":%s,"pct":%s,"status":"%s","ua":%s,"uv":%s,"temp":%s,"ttf":%s,' ${f:-0} ${d:-0} ${cy:--1} $(bv capacity 0) "$(bv status Unknown)" $(bv current_now 0) $(bv voltage_now 0) $(bv temp 0) $(bv time_to_full_now -1)
  # average watts of recent unplugged game sessions (History index: column 10 avgW, 13 charged)
  printf '"game_w":%s,' $(tail -n 30 $D/sessions/index.tsv 2>/dev/null | awk -F'\t' '$13==0 && $10>0.5 {s+=$10; n++} END{printf "%.2f", n ? s/n : 0}')
  printf '"hist":['; tail -n 120 $D/batt_hist.tsv 2>/dev/null | awk '{printf "%s[\"%s\",%s,%s]", (NR>1?",":""), $1, $2, $3}'; printf '],'
  printf '"drain":['; n=$(now); awk -F'\t' -v n=$n '$1 > n - 86400 {c[$2]+=$3; w[$2]++} END{for (p in c) printf "%s\t%d\t%d\n", p, c[p], w[p]}' $D/drain.tsv 2>/dev/null | sort -t"$(printf '\t')" -k2 -nr | head -n 6 | awk -F'\t' '{printf "%s[\"%s\",%s,%s]", (NR>1?",":""), $1, $2, $3}'; printf '],'
  printf '"sleeps":['; tail -n 12 $D/sleep.tsv 2>/dev/null | awk -F'\t' '{printf "%s[%s,%s,%s,%s,%s,\"%s\"]", (NR>1?",":""), $1, $2, $3, $4, $5, $6}'; printf ']}\n'
}

# ---------- crash logs (v5.6): a daemon that died on its own (not stopped: 0, 143 TERM, 137 KILL) leaves its last output in crash.log;
# ThorGov adds its own uncaught exceptions. The app sends new entries (scrubbed like reports) when "Send crash logs" is on, then acks.
crash_note() { case $2 in 0|143|137) return ;; esac; [ "$(stat -c %s $D/crash.log 2>/dev/null || echo 0)" -gt 262144 ] && { mv -f $D/crash.log $D/crash.log.1; rm -f $D/crash.sent; }
  { echo "=== $(date '+%F %T') $1 exited ($2), module $(sed -n 's/^version=//p' $M/module.prop)"; tail -n 40 $3 2>/dev/null | grep -vxE 'Terminated ?|Killed ?'; } >> $D/crash.log; }
crashes() {  # crashes new: unsent part (stdin: L lines as for report) | crashes ack <size>: mark sent up to there | crashes count
  c=$D/crash.log; sz=$(stat -c %s $c 2>/dev/null || echo 0); at=$(cat $D/crash.sent 2>/dev/null || echo 0); [ "$at" -gt "$sz" ] && at=0
  case "$1" in
    new) [ $sz -gt $at ] || return 0; cat > $D/crash.in; echo "size $sz"; tail -c +$((at + 1)) $c | head -c 60000 | rep_scrub $D/crash.in; rm -f $D/crash.in ;;
    add) { echo "=== $(date '+%F %T') app crash, module $(sed -n 's/^version=//p' $M/module.prop)"; head -c 65536; } >> $c; echo ok ;;
    ack) case "$2" in ''|*[!0-9]*) echo "bad size";; *) echo $2 > $D/crash.sent; echo ok;; esac ;;
    *) [ $sz -gt $at ] && tail -c +$((at + 1)) $c | grep -c '^===' || echo 0 ;;
  esac; }

# ---------- error reports (v5.6): logs + settings + device info in one zip for a GitHub issue, with personal info taken out.
# report pkgs: app packages named in the logs (the app looks up their names, to scrub those too)
# report make: stdin "L<TAB>pkg<TAB>label" lines + "N<TAB>text" (what happened); writes the zip to Download, prints its path then the
# short summary for the issue text. Scrubbed: every non-system app package and its name (app1, App1...), the game inside an emulator,
# e-mail addresses, IP/MAC addresses, the serial number. Never included: app lists, gov_user.prop (ROM names), accounts, gallery files.
REP_FILES="$D/gov.log $D/tuner.log $D/gov.out $D/boot.out /data/local/tmp/thordsp.log $D/crash.log"
rep_pkgs() { cat $REP_FILES 2>/dev/null | grep -oE '(com|org|net|io|dev|app|me|tv|jp|de|uk|ru|cn|xyz|info|rip|air|br|eu|fr|kr|it|co|games|vn|in)\.[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)*' | grep -vE '^(com\.android|com\.google\.android|android|com\.odin|com\.ayn|dev\.claude|com\.qualcomm|com\.qti|org\.codeaurora|vendor|app\.wayfinder)\b' | sort -u | head -n 300; }
rep_scrub() {  # $1 labels file; stdin -> stdout
  awk -v LF="$1" -v SER="$(getprop ro.serialno)" '
    BEGIN { while ((getline l < LF) > 0) { split(l, x, "\t"); if (x[1] == "L" && length(x[3]) > 2) { nl++; lab[nl] = x[3]; pk[x[2]] = 1 }
              } ; for (i = 1; i <= nl; i++) { a = lab[i]; gsub(/[^A-Za-z0-9]/, "", a); lab2[i] = a } }
    function rep(s, a, b,   o, i) { while ((i = index(s, a)) > 0) { o = o substr(s, 1, i - 1) b; s = substr(s, i + length(a)) } return o s }   # goes forward: a name inside its own replacement ("App") looped forever
    function app(p) { if (!(p in id)) id[p] = ++n; return "app" id[p] }
    { line = $0
      if (SER != "") line = rep(line, SER, "[serial]")
      for (i = 1; i <= nl; i++) { line = rep(line, lab[i], "App" i); if (length(lab2[i]) > 3) line = rep(line, lab2[i], "App" i) }
      out = ""
      while (match(line, /(com|org|net|io|dev|app|me|tv|jp|de|uk|ru|cn|xyz|info|rip|air|br|eu|fr|kr|it|co|games|vn|in)\.[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)*(#[^ ,:;)]*)?/)) {
        p = substr(line, RSTART, RLENGTH); h = index(p, "#"); q = h ? substr(p, 1, h - 1) : p
        keep = q ~ /^(com\.android|com\.google\.android|android|com\.odin|com\.ayn|dev\.claude|com\.qualcomm|com\.qti|org\.codeaurora|vendor|app\.wayfinder)([.]|$)/
        out = out substr(line, 1, RSTART - 1) (keep ? q : app(q)) (h ? "#game" : ""); line = substr(line, RSTART + RLENGTH) }
      line = out line
      gsub(/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]+/, "[email]", line)
      gsub(/([0-9a-fA-F][0-9a-fA-F]:){5}[0-9a-fA-F][0-9a-fA-F]/, "[mac]", line)
      gsub(/[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+/, "[ip]", line)
      gsub(/ThorTuner_[A-Za-z0-9]+_/, "ThorTuner_app_", line)
      print line }'
}
rep_make() {
  load; R=/data/local/tmp/ttreport; rm -rf $R $R.zip; mkdir -p $R; cat > $R.in
  sc() { rep_scrub $R.in; }
  tail -n 3000 $D/gov.log 2>/dev/null | sc > $R/gov.log; tail -n 1500 $LOG 2>/dev/null | sc > $R/tuner.log
  tail -n 600 $D/gov.out 2>/dev/null | grep -vxE 'Terminated ?|Killed ?' | sc > $R/gov.out
  for x in boot.out crash.log; do [ -f $D/$x ] && tail -n 400 $D/$x | sc > $R/$x; done
  tail -n 300 /data/local/tmp/thordsp.log 2>/dev/null | sc > $R/thordsp.log
  cp $CFG $R/config.prop 2>/dev/null; cp $FP $R/frosty_prefs.txt 2>/dev/null
  health > $R/health.txt 2>&1
  { echo "module $(sed -n 's/^version=//p' $M/module.prop) ($(sed -n 's/^versionCode=//p' $M/module.prop)) at $M"
    echo "app $(dumpsys package $APP | sed -n 's/^ *versionName=//p' | head -n 1)"
    echo "device $(getprop ro.product.manufacturer) $(getprop ro.product.model) / Android $(getprop ro.build.version.release) / build $(getprop ro.build.display.id)"
    echo "kernel $(uname -r)"; echo "root $(magisk -v 2>/dev/null || echo 'no Magisk (pservice)')"
    echo "zygisk $(getprop ro.dalvik.vm.native.bridge)"; echo "uptime $(cut -d' ' -f1 /proc/uptime) s"
    echo "battery $(cat /sys/class/power_supply/battery/capacity)% $(cat /sys/class/power_supply/battery/status)"
  } > $R/device.txt
  sed -n 's/^N\t//p' $R.in | head -c 4000 | sc > $R/what_happened.txt
  o=/sdcard/Download/ThorTuner_report_$(date +%Y%m%d_%H%M%S).zip
  CLASSPATH=$M/thorgov.dex app_process / ThorGov zip $R.zip $R >/dev/null 2>&1 && cp $R.zip $o && chmod 664 $o || { echo "ERROR could not make the zip"; rm -rf $R $R.zip $R.in; return 1; }
  am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file://$o" >/dev/null 2>&1
  echo "$o"
  # issue text: what happened, device, health problems, last errors
  echo "**What happened**"; [ -s $R/what_happened.txt ] && cat $R/what_happened.txt || echo "(not given)"; echo
  echo "**Device**"; sed 's/^/    /' $R/device.txt; echo
  echo "**Health**"; awk -F'\t' '$2!="ok"{print "    " $3 ": " $2 " - " $4}' $R/health.txt; echo
  echo "**Last errors**"; grep -hE 'CRASH|Exception|ERROR|exited \(|failed' $R/gov.log $R/tuner.log 2>/dev/null | grep -vE '\((143|137)\)' | tail -n 12 | cut -c1-220 | sed 's/^/    /'
  log "error report saved: ${o##*/}"; rm -rf $R $R.zip $R.in
}

# ---------- jobs ----------
# one job at a time; the lock names its process, so one left by a killed job is taken over at once (was: jobs skipped for up to 2 h, or until a reboot)
lock_free() { [ -d $D/lock ] || return 0; lk=$(cat $D/lock/pid 2>/dev/null); [ -n "$lk" ] && [ ! -d /proc/$lk ] && { rm -rf $D/lock; log "jobs: lock of a stopped job cleared"; return 0; }; return 1; }
lock() { lock_free; mkdir $D/lock 2>/dev/null && { echo $$ > $D/lock/pid; return 0; }; log "skip $1: another job running"; return 1; }
unlock() { rm -rf $D/lock; }
listed() { grep -qxF "$1" $D/$2.txt 2>/dev/null; }

wipe_caches() {  # each <pkg>/cache dir given, emptied unless the package is whitelisted
  # inside the real folder only: an app can make its cache a link to another app's files, and root would have emptied those. Apps on screen are left alone
  wc_vis=" $(dumpsys activity activities 2>/dev/null | sed -n 's/.*ResumedActivity.* u0 \([^/ ]*\)\/.*/\1/p' | tr '\n' ' ') "
  for d in "$@"; do p=${d%/cache}; p=${p##*/}; listed $p whitelist && continue; case "$wc_vis" in *" $p "*) continue ;; esac
    ( cd -P "$d" 2>/dev/null && [ "$PWD" = "$d" ] && rm -rf ./* ./.[!.]* 2>/dev/null ); done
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
  n=0; paused=; tried=
  for p in $(dexopt_todo); do
    [ "$1" = sched ] && ! idle && { paused=1; log "dexopt: paused, Thor in use"; break; }
    if cmd package compile -m $dexopt_mode $p >/dev/null 2>&1; then n=$((n + 1)); tried="$tried $p"; else log "dexopt: $p failed"; fi
  done
  if [ $n -gt 0 ]; then left=" $(dexopt_todo | tr '\n' ' ') "   # Android says Success for apps it leaves uncompiled (debuggable ones): don't count them
    for p in $tried; do case "$left" in *" $p "*) n=$((n - 1)); log "dexopt: $p can't be compiled (Android leaves it as it is)";; esac; done; fi
  [ -z "$paused" ] && { state_set last_dexopt $(now); state_set app_seen $(stat -c %Y /data/app); }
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
    [ -s /data/misc/profiles/ref/$p/primary.prof ] || [ -s /data/misc/profiles/cur/0/$p/primary.prof ] || continue   # no profile yet = nothing to compile from (it was redone at every boot); the full pass gets it once idle
    v="$p $(pm path $p | head -n 1)"; grep -qxF "$v" $D/inst.skip 2>/dev/null && continue   # this version can't be compiled; an update has a new path
    cmd package compile -m speed-profile $p >/dev/null 2>&1 || continue
    case " $(dexopt_todo speed-profile | tr '\n' ' ') " in
      *" $p "*) { grep -v "^$p " $D/inst.skip 2>/dev/null; echo "$v"; } > $D/inst.skip.new; mv $D/inst.skip.new $D/inst.skip; log "install: $p can't be compiled (Android leaves it as it is)" ;;
      *) log "install: $p speed-profile" ;;
    esac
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
json_status() {  # 2026-12-19: ~120 processes per call -> ~8 (mksh has no builtin printf: it ran once per key; `settings` starts Java each time)
  st_full=$1; load
  read -r st_up _ < /proc/uptime; st_up=${st_up%.*}; SC=$D/.stcache
  [ -f $SC ] && . $SC
  if [ $((st_up - ${sc_at:-0})) -ge 10 ] || [ $st_up -lt ${sc_at:-0} ]; then   # slow values: at most every 10 s (cmd_set clears the cache)
    sc_led=$(settings get system led_light_brightness_percent 2>/dev/null | awk '{printf "%d", $1*100+0.5}')   # Odin's slider can change it too
    sc_perf=$(settings get system performance_mode); sc_q=$(tc qdisc show dev wlan0 | awk '/parent/{print $2; exit}')
    sc_free=$(( $(df -k /data | awk 'NR==2{print $4}') / 1048576 )); sc_at=$st_up
    echo "sc_at=$sc_at; sc_led='$sc_led'; sc_perf='$sc_perf'; sc_q='$sc_q'; sc_free='$sc_free'" > $SC.$$ && mv -f $SC.$$ $SC   # app and bottom screen read it at the same time: never half a file
  fi
  led_bri=$sc_led
  st_ps=$(ps -A -o ARGS 2>/dev/null)
  up() { case "$st_ps" in *"$1"*) echo 1 ;; *) echo 0 ;; esac; }
  o='{'; for k in $KEYS; do eval "v=\$$k"; o="$o\"$k\":\"$v\","; done
  read -r st_bt < /sys/class/power_supply/battery/temp; read -r st_bc < /sys/class/power_supply/battery/capacity
  set -- $(temps)
  o="$o\"last_clean\":${last_clean:-0},\"last_dexopt\":${last_dexopt:-0},\"now\":$(now),\"cpu_t\":$1,\"gpu_t\":$2,\"bat_t\":$((st_bt / 10)),\"bat\":$st_bc,"
  st_fr=0; [ -f $D/frosty/tmp/applied ] && st_fr=1
  o="$o\"perf_mode\":\"$sc_perf\",\"dsp\":$(up 'app_process / ThorDsp'),\"sched\":$(up 'tt.sh _sched'),\"watch\":$(up 'onapp.sh'),\"frosty\":$st_fr,$(fjson)"
  read -r st_io < /sys/block/sda/queue/scheduler; st_io=${st_io#*[}; st_io=${st_io%%]*}
  o="$o\"qdisc\":\"$sc_q\",\"io\":\"$st_io\",\"data_free_gb\":${sc_free:-0},"
  [ "$st_full" = full ] && o="$o\"dexopt_todo\":$(dexopt_todo | grep -c .),"
  st_gl=$(cat /dev/tt_gov.json 2>/dev/null); [ -n "$st_gl" ] || st_gl='{}'; st_v=; while IFS== read -r a b; do [ "$a" = version ] && st_v=$b; done < $M/module.prop
  st_bz=0; lock_free || st_bz=1
  printf '%s\n' "$o\"govd\":$(up 'app_process / ThorGov'),\"gov_live\":$st_gl,\"ver\":\"$st_v\",\"busy\":$st_bz}"
}

# what a setting accepts (same limits as the app's controls): a wrong value is refused, not saved
in_range() { case "$1" in ''|*[!0-9]*|??????*) return 1 ;; esac; [ "$1" -ge "$2" ] && [ "$1" -le "$3" ]; }
cval() { case "$1" in
  temp_limit) in_range "$2" 60 85 ;; standby_s) in_range "$2" 5 600 ;; bottom_delay) in_range "$2" 1 30 ;; clean_days) in_range "$2" 1 365 ;;
  led_speed) in_range "$2" 1 10 ;; led_bri) in_range "$2" 0 100 ;;
  dexopt_mode) case "$2" in speed|speed-profile|everything) ;; *) return 1 ;; esac ;;
  fan_profile) case "$2" in quiet|balanced|cool) ;; *) return 1 ;; esac ;;
  led_mode|led_game) case "$1:$2" in led_mode:system|led_game:same|*:off|*:static|*:breath|*:rainbow|*:cycle|*:ambient|*:temp|*:battery|*:fps) ;; *) return 1 ;; esac ;;
  led_c[1-4]) case "$2" in none|[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]) ;; *) return 1 ;; esac ;;
  *) case "$2" in 0|1) ;; *) return 1 ;; esac ;; esac; }
cmd_set() {
  case " $KEYS " in *" $1 "*) ;; *) echo "bad key"; return 1;; esac
  cval "$1" "$2" || { echo "bad value"; return 1; }
  # one writer at a time: the app runs each tap in its own process, two at once lost a line of config.prop (sed -i + append)
  # and applied out of order.
  klock $D/set.lock 600
  kv_put $CFG "$1" "$2" || { rm -f $CFG.tt$$; kunlock $D/set.lock; echo "couldn't save (storage full?)"; return 1; }
  rm -f $D/.stcache   # status shows the new value at once
  load; log "set $1=$2"
  type apply_$1 >/dev/null 2>&1 && apply_$1
  kunlock $D/set.lock
  case "$REBOOT_KEYS" in *" $1 "*) echo reboot;; *) echo ok;; esac
}

# ---------- system theme (v5.0): the Android colour palette from fabricated overlays (thor_oled_theme.sh did OLED only); presets below
TONES="0 10 50 100 200 300 400 500 600 700 800 900 1000"
theme_pal() { case $1 in
    oled) echo "neutral1:ffffffff,ffffffff,fff2f2f2,ffe6e6e6,ffcccccc,ffb3b3b3,ff909090,ff707070,ff4a4a4a,ff1f1f1f,ff000000,ff000000,ff000000 neutral2:ffffffff,ffffffff,fff2f2f2,ffe6e6e6,ffcccccc,ffb3b3b3,ff909090,ff707070,ff4a4a4a,ff1f1f1f,ff000000,ff000000,ff000000 accent1:ffffffff,ffffffff,ffffffff,ffffffff,ffffffff,ffe0e0e0,ffbdbdbd,ff9e9e9e,ff757575,ff424242,ff1a1a1a,ff000000,ff000000 accent2:ffffffff,ffffffff,ffffffff,ffffffff,ffffffff,ffe0e0e0,ffbdbdbd,ff9e9e9e,ff757575,ff424242,ff1a1a1a,ff000000,ff000000 accent3:ffffffff,ffffffff,ffffffff,ffffffff,ffffffff,ffe0e0e0,ffbdbdbd,ff9e9e9e,ff757575,ff424242,ff1a1a1a,ff000000,ff000000" ;;
    blue) echo "neutral1:ffffffff,ffffffff,fff1f2f4,ffe3e5e8,ffc7cbd1,ffabb1ba,ff858e9b,ff656e7b,ff434951,ff1c1e22,ff0a0b0d,ff000000,ff000000 neutral2:ffffffff,ffffffff,fff0f2f4,ffe1e5ea,ffc4cbd4,ffa6b0bf,ff7e8da2,ff5e6d82,ff3e4856,ff1a1e23,ff0a0b0d,ff000000,ff000000 accent1:ffffffff,fffafcff,ffe7f0fd,ffd0e2fb,ffaacbf8,ff7badf4,ff4c90f0,ff1d73ed,ff105cc6,ff0b428e,ff072755,ff03142a,ff000000 accent2:ffffffff,fffcfcfd,ffeef2f7,ffdde4ee,ffc1cee1,ff9fb3d1,ff7c98c0,ff5a7daf,ff466591,ff324867,ff1e2b3e,ff0f161f,ff000000 accent3:ffffffff,fffdfbfe,fff4ebfa,ffe8d6f5,ffd6b6ed,ffbf8de2,ffa864d8,ff913bce,ff762bab,ff541f7a,ff321249,ff190925,ff000000" ;;
    cyan) echo "neutral1:ffffffff,ffffffff,fff1f3f4,ffe3e7e8,ffc7cfd1,ffabb8ba,ff85979b,ff65787b,ff434f51,ff1c2122,ff0a0c0d,ff000000,ff000000 neutral2:ffffffff,ffffffff,fff0f4f4,ffe1e8ea,ffc4d1d4,ffa6bbbf,ff7e9ca2,ff5e7c82,ff3e5256,ff1a2223,ff0a0d0d,ff000000,ff000000 accent1:ffffffff,fffafeff,ffe7f9fd,ffd0f4fb,ffaaebf8,ff7be0f4,ff4cd5f0,ff1dcaed,ff10a8c6,ff0b788e,ff074855,ff03242a,ff000000 accent2:ffffffff,fffcfdfd,ffeef5f7,ffddebee,ffc1dce1,ff9fc8d1,ff7cb5c0,ff5aa1af,ff468491,ff325e67,ff1e393e,ff0f1c1f,ff000000 accent3:ffffffff,fffbfbfe,ffedebfa,ffdbd6f5,ffbfb6ed,ff9b8de2,ff7764d8,ff543bce,ff402bab,ff2e1f7a,ff1c1249,ff0e0925,ff000000" ;;
    green) echo "neutral1:ffffffff,ffffffff,fff1f4f2,ffe3e8e6,ffc7d1cc,ffabbab2,ff859b90,ff657b70,ff43514a,ff1c221f,ff0a0d0b,ff000000,ff000000 neutral2:ffffffff,ffffffff,fff0f4f2,ffe1eae6,ffc4d4cc,ffa6bfb2,ff7ea290,ff5e8270,ff3e564a,ff1a231f,ff0a0d0b,ff000000,ff000000 accent1:ffffffff,fffafffc,ffe7fdf2,ffd0fbe6,ffaaf8d1,ff7bf4b8,ff4cf09e,ff1ded85,ff10c66b,ff0b8e4d,ff07552e,ff032a17,ff000000 accent2:ffffffff,fffcfdfc,ffeef7f2,ffddeee6,ffc1e1d1,ff9fd1b8,ff7cc09e,ff5aaf85,ff46916b,ff32674d,ff1e3e2e,ff0f1f17,ff000000 accent3:ffffffff,fffbfcfe,ffebf2fa,ffd6e5f5,ffb6d1ed,ff8db8e2,ff649ed8,ff3b85ce,ff2b6bab,ff1f4c7a,ff122e49,ff091725,ff000000" ;;
    purple) echo "neutral1:ffffffff,ffffffff,fff2f1f4,ffe6e3e8,ffccc7d1,ffb2abba,ff90859b,ff70657b,ff4a4351,ff1f1c22,ff0b0a0d,ff000000,ff000000 neutral2:ffffffff,ffffffff,fff2f0f4,ffe6e1ea,ffccc4d4,ffb2a6bf,ff907ea2,ff705e82,ff4a3e56,ff1f1a23,ff0b0a0d,ff000000,ff000000 accent1:ffffffff,fffcfaff,fff2e7fd,ffe5d0fb,ffd1aaf8,ffb87bf4,ff9e4cf0,ff851ded,ff6b10c6,ff4c0b8e,ff2e0755,ff17032a,ff000000 accent2:ffffffff,fffcfcfd,fff2eef7,ffe6ddee,ffd1c1e1,ffb89fd1,ff9e7cc0,ff855aaf,ff6b4691,ff4c3267,ff2e1e3e,ff170f1f,ff000000 accent3:ffffffff,fffefbfc,fffaebf2,fff5d6e6,ffedb6d1,ffe28db8,ffd8649e,ffce3b85,ffab2b6b,ff7a1f4d,ff49122e,ff250917,ff000000" ;;
    pink) echo "neutral1:ffffffff,ffffffff,fff4f1f2,ffe8e3e6,ffd1c7cc,ffbaabb2,ff9b8590,ff7b6570,ff51434a,ff221c1f,ff0d0a0b,ff000000,ff000000 neutral2:ffffffff,ffffffff,fff4f0f2,ffeae1e6,ffd4c4cc,ffbfa6b2,ffa27e90,ff825e70,ff563e4a,ff231a1f,ff0d0a0b,ff000000,ff000000 accent1:ffffffff,fffffafc,fffde7f2,fffbd0e6,fff8aad1,fff47bb8,fff04c9e,ffed1d85,ffc6106b,ff8e0b4d,ff55072e,ff2a0317,ff000000 accent2:ffffffff,fffdfcfc,fff7eef2,ffeedde6,ffe1c1d1,ffd19fb8,ffc07c9e,ffaf5a85,ff91466b,ff67324d,ff3e1e2e,ff1f0f17,ff000000 accent3:ffffffff,fffefcfb,fffaf2eb,fff5e6d6,ffedd1b6,ffe2b88d,ffd89e64,ffce853b,ffab6b2b,ff7a4c1f,ff492e12,ff251709,ff000000" ;;
    red) echo "neutral1:ffffffff,ffffffff,fff4f1f1,ffe8e3e3,ffd1c7c7,ffbaabab,ff9b8585,ff7b6565,ff514343,ff221c1c,ff0d0a0a,ff000000,ff000000 neutral2:ffffffff,ffffffff,fff4f0f0,ffeae1e1,ffd4c4c4,ffbfa6a6,ffa27e7e,ff825e5e,ff563e3e,ff231a1a,ff0d0a0a,ff000000,ff000000 accent1:ffffffff,fffffafa,fffde7e7,fffbd0d0,fff8aaaa,fff47b7b,fff04c4c,ffed1d1d,ffc61010,ff8e0b0b,ff550707,ff2a0303,ff000000 accent2:ffffffff,fffdfcfc,fff7eeee,ffeedddd,ffe1c1c1,ffd19f9f,ffc07c7c,ffaf5a5a,ff914646,ff673232,ff3e1e1e,ff1f0f0f,ff000000 accent3:ffffffff,fffefefb,fffafaeb,fff5f5d6,ffededb6,ffe2e28d,ffd8d864,ffcece3b,ffabab2b,ff7a7a1f,ff494912,ff252509,ff000000" ;;
    orange) echo "neutral1:ffffffff,ffffffff,fff4f2f1,ffe8e5e3,ffd1ccc7,ffbab2ab,ff9b8f85,ff7b6f65,ff514943,ff221e1c,ff0d0b0a,ff000000,ff000000 neutral2:ffffffff,ffffffff,fff4f2f0,ffeae5e1,ffd4cbc4,ffbfb2a6,ffa28f7e,ff826f5e,ff56493e,ff231e1a,ff0d0b0a,ff000000,ff000000 accent1:ffffffff,fffffcfa,fffdf2e7,fffbe4d0,fff8ceaa,fff4b47b,fff0994c,ffed7e1d,ffc66510,ff8e480b,ff552b07,ff2a1603,ff000000 accent2:ffffffff,fffdfcfc,fff7f2ee,ffeee5dd,ffe1d0c1,ffd1b69f,ffc09c7c,ffaf825a,ff916946,ff674b32,ff3e2d1e,ff1f160f,ff000000 accent3:ffffffff,fffdfefb,fff3faeb,ffe7f5d6,ffd3edb6,ffbae28d,ffa2d864,ff89ce3b,ff6fab2b,ff507a1f,ff304912,ff182509,ff000000" ;;
    gold) echo "neutral1:ffffffff,ffffffff,fff4f3f1,ffe8e7e3,ffd1cfc7,ffbab6ab,ff9b9685,ff7b7665,ff514e43,ff22201c,ff0d0c0a,ff000000,ff000000 neutral2:ffffffff,ffffffff,fff4f3f0,ffeae8e1,ffd4d0c4,ffbfb9a6,ffa2997e,ff82795e,ff56503e,ff23211a,ff0d0c0a,ff000000,ff000000 accent1:ffffffff,fffffefa,fffdf8e7,fffbf0d0,fff8e5aa,fff4d67b,fff0c74c,ffedb91d,ffc69910,ff8e6d0b,ff554107,ff2a2103,ff000000 accent2:ffffffff,fffdfdfc,fff7f4ee,ffeeeadd,ffe1d9c1,ffd1c49f,ffc0af7c,ffaf9a5a,ff917e46,ff675a32,ff3e361e,ff1f1b0f,ff000000 accent3:ffffffff,fffcfefb,ffeefaeb,ffdef5d6,ffc3edb6,ffa2e28d,ff81d864,ff60ce3b,ff4bab2b,ff367a1f,ff204912,ff102509,ff000000" ;;
  *) return 1 ;; esac; }
theme_apply() {
  t=$1
  if [ "$t" = material ]; then   # wallpaper colours (Android's own Material You) back
    for o in $(cmd overlay list android | grep -o 'com.android.shell:oled_[a-z0-9_]*'); do cmd overlay disable $o >/dev/null 2>&1; done
    echo material > $D/theme; rm -f /data/adb/service.d/thor_oled_theme.sh; log "theme: Material You"; return 0; fi
  p=$(theme_pal "$t") || return 1
  for row in $p; do g=${row%%:*}; set -- $(echo "${row#*:}" | tr , ' ')
    for tn in $TONES; do nm=oled_${g}_$tn
      cmd overlay fabricate --target android --name $nm android:color/system_${g}_$tn 0x1c 0x$1 >/dev/null 2>&1
      cmd overlay enable com.android.shell:$nm >/dev/null 2>&1; cmd overlay set-priority com.android.shell:$nm highest >/dev/null 2>&1; shift
    done; done
  echo "$t" > $D/theme; rm -f /data/adb/service.d/thor_oled_theme.sh; log "theme: $t"   # the module keeps it from now on
}
theme_check() {  # boot: the saved theme still active? (an OTA or overlay reset drops it) else apply again
  t=$(cat $D/theme 2>/dev/null); [ -n "$t" ] && [ "$t" != material ] || return 0
  want=$(theme_pal "$t" | tr ' ' '\n' | sed -n 's/^accent1://p' | cut -d, -f8)
  [ "$(cmd overlay lookup android android:color/system_accent1_500 2>/dev/null)" = "#$want" ] || theme_apply "$t"
}
# ---------- system settings page (v5.0)
sys_get() {  # three lists, one awk: a process start costs ~20 ms here (16 single reads took 0.7-0.8 s)
  { settings list global | sed 's/^/g:/'; settings list system | sed 's/^/s:/'; settings list secure | sed 's/^/c:/'; } | awk -v th="$(cat $D/theme 2>/dev/null || echo oled)" '
    { i = index($0, "="); if (i) v[substr($0, 1, i - 1)] = substr($0, i + 1) }
    function p(n, k, d) { x = v[k]; if (x !~ /^[0-9.]+$/) x = d; printf "\"%s\":\"%s\",", n, x }
    END { printf "{"; p("anim", "g:window_animation_scale", 1); p("timeout", "s:screen_off_timeout", 60000); p("font", "s:font_scale", "1.0"); p("battpct", "s:status_bar_show_battery_percent", 0)
      p("touch", "s:sound_effects_enabled", 1); p("haptic", "s:haptic_feedback_enabled", 1); p("stayon", "g:stay_on_while_plugged_in", 0); p("rotate", "s:accelerometer_rotation", 0)
      p("secs", "c:clock_seconds", 0); p("locknotif", "c:lock_screen_show_notifications", 1); p("mono", "s:master_mono", 0); p("chgsnd", "c:charging_sounds_enabled", 1); p("locksnd", "s:lockscreen_sounds_enabled", 1); p("hold", "c:long_press_timeout", 400)
      printf "\"night\":\"%d\",\"loc\":\"%d\",\"theme\":\"%s\"}\n", (v["c:ui_night_mode"] == 2), (v["c:location_mode"] + 0 != 0), th }'
}
sys_set() {
  case "$2" in ''|*[!0-9.]*|*.*.*|.|????????*) echo "bad value"; return 1 ;; esac
  case $1 in anim) sr='0 1.5' ;; timeout) sr='5000 1800000' ;; font) sr='0.85 1.3' ;; hold) sr='400 1500' ;; *) sr='0 1' ;; esac   # a text size of 0 or 50 leaves Android unusable
  awk "BEGIN{split(\"$sr\", r, \" \"); exit !($2 >= r[1]+0 && $2 <= r[2]+0)}" || { echo "bad value"; return 1; }
  case $1 in
    anim) for k in window_animation_scale transition_animation_scale animator_duration_scale; do settings put global $k $2; done ;;
    timeout) settings put system screen_off_timeout $2 ;;
    font) settings put system font_scale $2 ;;
    night) cmd uimode night $([ "$2" = 1 ] && echo yes || echo no) >/dev/null ;;
    battpct) settings put system status_bar_show_battery_percent $2 ;;
    touch) settings put system sound_effects_enabled $2 ;;
    haptic) settings put system haptic_feedback_enabled $2 ;;
    stayon) settings put global stay_on_while_plugged_in $([ "$2" = 1 ] && echo 7 || echo 0) ;;
    rotate) settings put system accelerometer_rotation $2 ;;
    secs) settings put secure clock_seconds $2 ;;
    locknotif) settings put secure lock_screen_show_notifications $2 ;;
    mono) settings put system master_mono $2 ;;
    chgsnd) settings put secure charging_sounds_enabled $2 ;;
    locksnd) settings put system lockscreen_sounds_enabled $2 ;;
    hold) case $2 in 400|1000|1500) settings put secure long_press_timeout $2 ;; *) echo "bad value"; return 1 ;; esac ;;
    loc) cmd location set-location-enabled $([ "$2" = 1 ] && echo true || echo false) ;;
    *) echo "bad key"; return 1 ;; esac
  log "system: $1 = $2"; echo ok
}
# ---------- gallery (v5.0): Thor Tuner's screenshots and clips; the app reads the files itself (storage permission granted here)
# v5.7 Apps page: apps Android or Thor Tuner can't run without (never offered for uninstall). prot_init once, then app_protected <pkg>
prot_init() { PH=$(cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null | tail -1); PH=${PH%%/*}
  PI=$(settings get secure default_input_method 2>/dev/null); PI=${PI%%/*}
  PM=$(magisk --sqlite "SELECT value FROM strings WHERE key='requester'" 2>/dev/null | sed 's/.*=//'); }
app_protected() { case "$1" in android|com.android.systemui|com.android.settings|com.android.shell|com.android.phone|com.android.providers.*|*packageinstaller|*permissioncontroller|*webview|com.android.bluetooth|com.android.networkstack*|com.android.server.telecom|com.android.externalstorage|com.android.se|com.android.nfc|com.android.location.fused|com.android.inputdevices|dev.claude.thortuner|com.topjohnwu.magisk) return 0 ;; esac
  case " $CORE " in *" $1 "*) return 0 ;; esac
  [ "$1" = "$PH" ] || [ "$1" = "$PI" ] || { [ -n "$PM" ] && [ "$1" = "$PM" ]; }; }
# v5.7: screenshots in per-game folders, Pictures/Screenshots/<Game>/ThorTuner_*.png. Callers send spaces as %20 (the app bridge splits on spaces)
gal_ok() { case "$1" in /sdcard/Pictures/Screenshots/ThorTuner_*.png|/sdcard/Pictures/Screenshots/*/ThorTuner_*.png|/sdcard/Movies/ThorTuner_*.mp4) case "$1" in *[\'\"\;\$\`\\]*|*..*) return 1 ;; esac; return 0 ;; esac; return 1; }
# v5.6 fix: MediaStore keeps /storage/emulated/0 paths, so a /sdcard path never matched (Share and the library delete never worked)
gal_uri() { case $1 in *.mp4) b=content://media/external/video/media ;; *) b=content://media/external/images/media ;; esac
  id=$(content query --uri $b --projection _id --where "_data='/storage/emulated/0/${1#/sdcard/}'" 2>/dev/null | sed -n 's/.*_id=\([0-9]*\).*/\1/p' | head -1); [ -n "$id" ] && echo $b/$id; }

case "$1" in
  boot)
    rm -rf $D/set.lock $D/set.lock.tk $D/fset.lock $D/fset.lock.tk   # from before the reboot: its process number may belong to something else now
    load; [ -f $D/state ] || { state_set last_clean $(now); state_set last_dexopt $(now); }   # first jobs one interval after install
    grep -q '^led_ambient=0' $CFG 2>/dev/null && ! grep -q '^led_mode=' $CFG && echo led_mode=system >> $CFG   # 5.1: ambient off -> Odin's picker
    # v5.6 bug fix (Battery Saver on after boot): Android keeps Battery Saver on across a reboot (low_power_sticky), so one that Thor
    # Tuner turned on for standby/sleep came back at boot with nobody to turn it off. ThorGov leaves saver.ours while its saver is on
    [ -f $D/saver.ours ] && { cmd power set-mode 0 >/dev/null 2>&1; rm -f $D/saver.ours; log "boot: Battery Saver that Thor Tuner had turned on is off again"; }
    if ! command -v magisk >/dev/null 2>&1; then                 # no Magisk: run the post-fs-data overlays ourselves
      sh $M/post-fs-data.sh >/dev/null 2>&1
      [ "$speaker" = 1 ] && setprop ctl.restart audioserver     # overlay bound late; make audioserver re-read it
    fi
    apply_all >/dev/null 2>&1; install_app; apply_bottom_keys >/dev/null 2>&1
    ( theme_check ) >/dev/null 2>&1 &
    rm -f $D/inst.busy; rm -rf $D/lock
    # each loop once, whichever install (Magisk or /data/thor_tuner) started it: a second boot (installer re-run, both installs present) doubled them
    start_once _sched; apply_dexopt_install
    pgrep -f 'frosty/service.sh' >/dev/null || { setsid sh $M/frosty/service.sh </dev/null >/dev/null 2>&1 & }
    start_once _gov
    rm -f $RB/dropcache_stop; [ "$ram_boost" = 1 ] && start_once _ramloop
    log "boot: applied" ;;
  _gov)  # performance daemon (clocks, refresh rate, fan, bottom screen); restarted if it ever exits
    # cpus 1-2 (little): the daemon must not load the mid/big cores whose load it measures
    while true; do [ $(stat -c %s $D/gov.out 2>/dev/null || echo 0) -gt 262144 ] && mv -f $D/gov.out $D/gov.out.1   # stack traces only, but never unbounded
      # Android itself may be restarting: the daemon needs its services (without them it would stop as "unsupported" or fail in a loop)
      n=0; while [ $n -lt 90 ]; do service check window 2>/dev/null | grep -q ': found' && pm path android 2>/dev/null | grep -q package: && break; n=$((n+1)); sleep 1; done
      CLASSPATH=$M/thorgov.dex taskset 6 app_process / ThorGov >>$D/gov.out 2>&1; r=$?
      [ $r = 3 ] || gov_unpin   # 3: the other daemon runs the clocks
      [ $r = 5 ] && { log "gov: Android restarted, starting again with it"; sleep 5; continue; }
      [ $r = 3 ] && { log "gov: another governor daemon is already running, this loop stops"; break; }   # its instance lock (/dev/tt_gov.lock)
      [ $r = 4 ] && { log "gov: unsupported hardware (see gov.log), governor not started"; break; }
      log "gov daemon exited ($r), restarting"; crash_note governor $r $D/gov.out; sleep 5; done ;;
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
  health) health ;;
  battery) batt_json ;;
  openpage) p=$(cat $D/open_page 2>/dev/null); rm -f $D/open_page; case "$p" in *[!a-z]*|'') ;; *) echo "$p" ;; esac ;;
  crashes) crashes $2 $3 ;;
  report) case "$2" in pkgs) rep_pkgs ;; make) rep_make ;; *) echo "bad request" ;; esac ;;
  repair) case "$2" in all|config|kernel|gov|dsp|sched|watch|frosty) repair $2 ;; *) echo "bad part" ;; esac ;;
  sessions)  # performance history (ThorGov writes $D/sessions): list = index.tsv newest first | clear | <id> = that session's 2 s rows
    case "$2" in
      ''|list) [ -f $D/sessions/index.tsv ] && sed '1!G;h;$!d' $D/sessions/index.tsv; true ;;
      clear) rm -rf $D/sessions; log "history cleared"; echo ok ;;
      *[!0-9]*) echo "bad id"; exit 1 ;;
      *) cat $D/sessions/$2.csv 2>/dev/null || echo "none" ;;
    esac ;;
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
        if [ "$2" = set ]; then grep -E '^[A-Za-z0-9._]+=(60|120)$' > $f.tt; [ $? -lt 2 ] && mv -f $f.tt $f || { rm -f $f.tt; echo "couldn't save (storage full?)"; exit 1; }; log "list gov_hz saved"; echo ok; else grep -v '^#' $f | grep .; fi; exit 0 ;;
      doze_whitelist|doze_patches) f=$D/frosty/config/$3.txt ;;   # Frosty: deep doze exclusions / custom app doze
      *) echo "bad list"; exit 1;; esac
    if [ "$2" = set ]; then
      grep -E '^[A-Za-z0-9._]+$' > $f.tt; [ $? -lt 2 ] && mv -f $f.tt $f || { rm -f $f.tt; echo "couldn't save (storage full?)"; exit 1; }   # 2 = the write failed: the old list stays
      log "list $3 saved"; echo ok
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
      p=$3; pkg_ok "$p" || { echo "bad package"; exit 1; }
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
  apps)  # v5.7 Apps page: uninstall any app and get it back. list -> "pkg sys prot" | rm <pkg> (stdin: label line, icon data URL line) | removed ->
        # "pkg|sys|label|icon|KB" | restore <pkg> | forget <pkg>. User apps: APKs copied to $D/removed/<pkg>/ first (Android deletes them even with -k,
        # tested 2026-12-19); system apps: removed for user 0 only, back with install-existing. -k keeps the app's data either way.
    R=$D/removed; p=$3
    case "$2" in list|removed) ;; *) pkg_ok "$p" || { echo "bad package"; exit 1; } ;; esac
    case "$2" in
      list) prot_init; { pm list packages -s | sed 's/^package://; s/$/ 1/'; pm list packages -3 | sed 's/^package://; s/$/ 0/'; } | while read a b; do
              c=0; app_protected "$a" && c=1; echo "$a $b $c"; done ;;
      rm) prot_init; app_protected "$p" && { echo "Android or Thor Tuner needs this app"; exit 1; }
          [ -n "$(pm path "$p" 2>/dev/null)" ] || { echo "not installed"; exit 1; }
          IFS= read -r al; IFS= read -r ai
          s=0; pm list packages -s "$p" | grep -qx "package:$p" && s=1
          rm -rf "$R/$p"; mkdir -p "$R/$p" || { echo "can't save a backup"; exit 1; }
          if [ $s = 0 ]; then for a in $(pm path "$p" | sed 's/^package://'); do cp "$a" "$R/$p/" || { rm -rf "$R/$p"; echo "backup failed (storage full?)"; exit 1; }; done; fi
          printf '%s\n' "${al:-$p}" | tr -d '|\r' > "$R/$p/label"; printf '%s\n' "$ai" | grep -E '^data:image/png;base64,[A-Za-z0-9+/=]+$' > "$R/$p/icon"; echo $s > "$R/$p/sys"
          am force-stop "$p" >/dev/null 2>&1
          o=$(pm uninstall -k --user 0 "$p" 2>&1); case "$o" in *Success*) log "apps: removed $p (system $s)"; echo ok ;; *) rm -rf "$R/$p"; echo "${o:-uninstall failed}" ;; esac ;;
      removed) for d in "$R"/*/; do [ -f "$d/sys" ] || continue; q=${d%/}; q=${q##*/}
              echo "$q|$(cat "$d/sys")|$(cat "$d/label" 2>/dev/null)|$(cat "$d/icon" 2>/dev/null)|$(du -sk "$d" | cut -f1)"; done ;;
      restore) [ -f "$R/$p/sys" ] || { echo "no backup"; exit 1; }
          if [ "$(cat "$R/$p/sys")" = 1 ]; then o=$(cmd package install-existing --user 0 "$p" 2>&1)
          else T=/data/local/tmp/tt_restore; rm -rf $T; mkdir -p $T; cp "$R/$p"/*.apk $T/ || { rm -rf $T; echo "copy failed"; exit 1; }; chmod 644 $T/*.apk
               o=$(pm install -r $T/*.apk 2>&1); rm -rf $T; fi   # from /data/local/tmp: system_server may not read /data/adb (SELinux)
          if [ -n "$(pm path "$p" 2>/dev/null)" ]; then rm -rf "$R/$p"; log "apps: restored $p"; echo ok; else echo "${o:-restore failed}"; fi ;;
      forget) rm -rf "$R/$p"; log "apps: backup of $p deleted"; echo ok ;;
      *) echo "bad args" ;;
    esac ;;
  log) tail -n 60 $LOG 2>/dev/null ;;
  flog) tail -n 40 $D/frosty/logs/boot.log $D/frosty/logs/services.log 2>/dev/null ;;
  glog) tail -n 60 $D/gov.log 2>/dev/null ;;
  rlog) tail -n 60 $RB/dropcache_log.txt 2>/dev/null ;;
  learned) grep -E '@[0-9]+=|\.(bound|oku)=' $D/gov_learn.prop 2>/dev/null ;;  # per-game caps/floors, CPU-GPU bound, held load
  theme) if [ -z "$2" ]; then cat $D/theme 2>/dev/null || echo oled; elif theme_apply "$2"; then echo ok; else echo "unknown theme"; fi ;;
  sys) case $2 in get) sys_get ;; set) sys_set "$3" "$4" ;; *) echo "bad args" ;; esac ;;
  gallery) pm grant dev.claude.thortuner android.permission.READ_EXTERNAL_STORAGE 2>/dev/null
    for f in /sdcard/Pictures/Screenshots/ThorTuner_*.png /sdcard/Pictures/Screenshots/*/ThorTuner_*.png /sdcard/Movies/ThorTuner_*.mp4; do [ -f "$f" ] && stat -c '%Y %s %n' "$f"; done | sort -rn ;;
  share) set -- "$1" "$(printf %s "$2" | sed 's/%20/ /g')"; gal_ok "$2" || { echo "bad path"; exit 1; }; u=$(gal_uri "$2"); [ -z "$u" ] && { am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file://$2" >/dev/null 2>&1; echo "not in the media library yet, try again"; exit 0; }
    case $2 in *.mp4) ty=video/mp4 ;; *) ty=image/png ;; esac
    am start -a android.intent.action.SEND -t $ty --eu android.intent.extra.STREAM $u --grant-read-uri-permission -f 0x10000000 >/dev/null 2>&1 && echo ok || echo "no app to share with" ;;
  gopen|gsetas) set -- "$1" "$(printf %s "$2" | sed 's/%20/ /g')"; gal_ok "$2" || { echo "bad path"; exit 1; }; u=$(gal_uri "$2"); [ -z "$u" ] && { am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file://$2" >/dev/null 2>&1; echo "not in the media library yet, try again"; exit 0; }
    case $2 in *.mp4) ty=video/mp4 ;; *) ty=image/png ;; esac   # v5.6 Thor Manager gallery: open in the gallery app / "Set as" (wallpaper, contact photo...)
    a=android.intent.action.VIEW; [ "$1" = gsetas ] && a=android.intent.action.ATTACH_DATA
    am start -a $a -d $u -t $ty --grant-read-uri-permission -f 0x10000001 >/dev/null 2>&1 && echo ok || echo "no app for that" ;;
  gdel) set -- "$1" "$(printf %s "$2" | sed 's/%20/ /g')"; gal_ok "$2" || { echo "bad path"; exit 1; }; u=$(gal_uri "$2"); rm -f "$2"; [ -n "$u" ] && content delete --uri $u >/dev/null 2>&1; case "${2%/*}" in /sdcard/Pictures/Screenshots/*) rmdir "${2%/*}" 2>/dev/null ;; esac; log "gallery: deleted ${2##*/}"; echo ok ;;
  fgdll)  # Lossless Scaling's Lossless.dll for frame generation (user 2026-12-12: set it from the app): status | set <file> (picked in the app) | find
    f=$D/Lossless.dll; z=nozygisk; case "$(getprop ro.dalvik.vm.native.bridge)" in *zygisk*) z=zygisk ;; esac
    case "$2" in
      set|find)
        src=; if [ "$2" = set ]; then src=$3; else for c in /sdcard/Download /sdcard/Documents /sdcard; do s=$(find $c -maxdepth 2 -iname lossless.dll -type f 2>/dev/null | head -n 1); [ -n "$s" ] && { src=$s; break; }; done; fi
        [ -n "$src" ] && [ -f "$src" ] || { echo "not found"; exit 0; }
        sz=$(stat -c %s "$src" 2>/dev/null); [ "${sz:-0}" -gt 1000000 ] || { echo "too small to be Lossless.dll"; exit 0; }
        [ "$(head -c 2 "$src")" = MZ ] || { echo "not a Windows DLL"; exit 0; }
        cp "$src" $f.new && chmod 600 $f.new && mv $f.new $f && { log "frame generation: Lossless.dll installed ($sz bytes)"; echo "ok $sz $z"; } || echo "copy failed" ;;
      *) if [ -s $f ]; then echo "ok $(stat -c %s $f) $z"; else echo "none 0 $z"; fi ;;
    esac ;;
  *) echo "usage: tt.sh boot|status [full]|set k v|fset K v|run clean|dexopt|trim|relearn|list get|set name|bg list|set|log|flog|glog|rlog|learned|theme [name]|sys get|set k v|gallery|share f|gdel f|apps list|rm|removed|restore|forget p|fgdll [set f|find]|sessions [id|clear]|health|repair part|report pkgs|make|crashes [new|ack n|add]" ;;
esac
