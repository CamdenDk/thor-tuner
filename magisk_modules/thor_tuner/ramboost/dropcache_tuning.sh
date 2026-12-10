# dropcache_tuning.sh - AUTO package: picks the limits that fit the amount of RAM
#
# Every number the script decides with is in this file. It holds the limits of the 16gb,
# 12gb and 8gb packages, and tune() picks one set after reading how much RAM the device
# has. The 16 GB set is measured on an AYN Thor Max. The 12 and 8 GB sets are the same
# numbers times 3/4 and 1/2, and nobody has measured them on such a device yet.
#
# This file is part of the script. To change a limit on your own device, the easier and
# safer place is dropcache.conf (see dropcache.conf.example).

TUNING=auto

# --- When to drop the cache (kB; 1 GB = 1048576 kB) ----------------------------------
# "free" is MemFree. "new cache" is the file cache that has built up since the last drop.
# These are the 16 GB values. tune() replaces four of them on a smaller device.
HIGH_KB=2621440        # rule "cache": free is below 2.5 GB ...
CAP_KB=786432          #               ... and more than 768 MB of new cache is there
LOW_KB=1048576         # rule "low":   free is below 1 GB ...
LOW_NEW_KB=131072      #               ... and at least 128 MB of new cache is there
FLOOR_KB=393216        # rule "floor": free is below 384 MB ...
FLOOR_NEW_KB=65536     #               ... and at least 64 MB of new cache is there

# --- Timing --------------------------------------------------------------------------
POLL=3                 # seconds between checks while a watched app is open
FAST_POLL=3            # the same while free memory is below LOW_KB. Loading can use several
                       # hundred MB per second, so 1 reacts sooner, but 1 has only been
                       # tried in one short session.
IDLE_POLL=30           # seconds between checks while no watched app is open
RECHECK=20             # look the app's process up again every 20 checks
LOW_GAP=6              # seconds to leave between two "low" drops
FALLBACK=120           # rule "floor": after 2 minutes without a drop, drop once anyway
HEARTBEAT=60           # seconds between two status lines in the log (0 = none)
LOGMAX=204800          # the log is cut back to its newer half above ~200 KB

# --- Files that are read back in (optional) ---------------------------------------------
# With a value such as 131072 (128 MB): when a drop frees less than that and the cache
# then climbs back to where it was, the same files were read in again, and they are left
# alone instead of being dropped every half minute. 0 switches this off. All sessions on
# a device but one were played with 0.
REREAD_KB=0

# tune: called once at start, after the RAM size ($ram_kb) has been read.
# Sets $limits (named in the log) and $tune_note (a warning for the log, or empty).
#
# A device reports a little less than its nominal RAM, and the exact figure can differ
# by a few MB from one boot to the next. So the RAM is sorted into a class instead of
# being used as a number: about 15.6 million kB is a 16 GB device, about 11.5 million a
# 12 GB one, about 7.5 million an 8 GB one. More than 16 GB uses the 16 GB set.
tune() {
  limits=16gb
  tune_note=
  if [ "$ram_kb" -eq 0 ]; then
    tune_note="could not read the amount of RAM, using the 16 GB limits"
  elif [ "$ram_kb" -lt 10000000 ]; then
    limits=8gb
    HIGH_KB=1310720; CAP_KB=393216; LOW_KB=524288; FLOOR_KB=196608
  elif [ "$ram_kb" -lt 14000000 ]; then
    limits=12gb
    HIGH_KB=1966080; CAP_KB=589824; LOW_KB=786432; FLOOR_KB=294912
  fi
}
