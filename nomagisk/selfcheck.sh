#!/system/bin/sh
# Offline checks for the no-Magisk install kit. No device, changes nothing. Run from the repo root:
#   sh nomagisk/selfcheck.sh
set -e
root=$(cd "$(dirname "$0")/.." && pwd)
mod=$root/magisk_modules/thor_tuner
fail() { echo "FAIL: $1"; exit 1; }

# 1. Run-script-as-Root launcher: pservice sends it line by line (<256 chars, no vars/cwd/loops across lines).
while IFS= read -r line; do
  [ -z "$line" ] && continue
  [ "${#line}" -lt 256 ] || fail "launcher line >=256 chars: $line"
  case "$line" in *" && "*|*";"*|"for "*|"while "*|"if "*) fail "launcher line not standalone: $line";; esac
done < "$root/nomagisk/thor_tuner_root.sh"
grep -qx 'sh /data/thor_tuner/uninstall_nomagisk.sh' "$root/nomagisk/thor_tuner_uninstall.sh" || fail "uninstall launcher"

# 2. Scripts parse.
for f in "$mod/tt.sh" "$mod/boot_nomagisk.sh" "$mod/install_nomagisk.sh" "$mod/uninstall_nomagisk.sh" "$root/nomagisk/thor_tuner_root.sh" "$root/nomagisk/thor_tuner_uninstall.sh"; do
  sh -n "$f" || fail "sh -n $f"
done

# 3. Launcher's lines refer to the right paths.
grep -q '^mkdir -p /data/thor_tuner$' "$root/nomagisk/thor_tuner_root.sh" || fail "launcher missing mkdir"
grep -q 'sh /data/thor_tuner/install_nomagisk.sh' "$root/nomagisk/thor_tuner_root.sh" || fail "launcher missing install call"

# 4. install/boot use the fixed /data/thor_tuner location and the boot_start autostart line.
grep -q "sh /data/thor_tuner/boot_nomagisk.sh &" "$mod/install_nomagisk.sh" || fail "install missing boot_start line"
grep -q "sys.boot_completed" "$mod/boot_nomagisk.sh" || fail "boot hook does not wait for Android"

# 4b. pservice re-runs boot_start.sh on every restart: boot hook and installer must not start a second set of daemons.
grep -q 'pgrep -f "$M/tt.sh _gov"' "$mod/boot_nomagisk.sh" || fail "boot hook has no already-running guard"
grep -q 'pgrep -f "$M/tt.sh _gov"' "$mod/install_nomagisk.sh" || fail "installer has no already-running guard"
grep -q '/data/thor_tuner/boot_nomagisk.sh|d' "$mod/uninstall_nomagisk.sh" || fail "uninstall leaves the autostart line"

# 5. tt.sh is Magisk-optional: guards present, no unconditional magisk/su that would break a no-root device.
grep -q 'command -v su' "$mod/tt.sh" || fail "tt.sh missing su guard"
grep -q 'command -v magisk' "$mod/tt.sh" || fail "tt.sh missing magisk guard"

echo "no-magisk selfcheck OK"
