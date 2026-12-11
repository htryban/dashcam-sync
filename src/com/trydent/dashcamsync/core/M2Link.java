package com.trydent.dashcamsync.core;

import java.util.HashMap;
import java.util.Map;

/** Root helper script for the second Wi-Fi interface (link=iface) and its machine-readable status lines. No Android dependencies. */
public final class M2Link {
    private M2Link() {}

    /** Directory inside the chroot that holds the script, the wpa_supplicant conf (0600), log and state markers. */
    public static final String DIR_IN_CHROOT = "/var/lib/dashcamsync";
    public static final String SCRIPT_NAME = "m2link.sh";

    public enum Kind { OK, FAIL, DOWN, INFO, LOG, OTHER }

    /** One parsed "M2LINK ..." line. */
    public static final class Status {
        public Kind kind;
        /** FAIL: the reason word; INFO/LOG/OTHER: first word. */
        public String reason = "";
        /** Rest of the line after the reason / key=value pairs for OK. */
        public String detail = "";
        public final Map<String, String> kv = new HashMap<>();

        @Override
        public String toString() {
            return kind + (reason.isEmpty() ? "" : " " + reason) + (detail.isEmpty() ? "" : " " + detail);
        }
    }

    /** Returns null if the line is not an M2LINK line. */
    public static Status parse(String line) {
        if (line == null) return null;
        String l = line.trim();
        if (!l.startsWith("M2LINK ") && !l.equals("M2LINK")) return null;
        String rest = l.length() > 7 ? l.substring(7).trim() : "";
        Status s = new Status();
        String word = rest, tail = "";
        int sp = rest.indexOf(' ');
        if (sp >= 0) {
            word = rest.substring(0, sp);
            tail = rest.substring(sp + 1).trim();
        }
        switch (word) {
            case "OK":
                s.kind = Kind.OK;
                s.detail = tail;
                for (String p : tail.split("\\s+")) {
                    int eq = p.indexOf('=');
                    if (eq > 0) s.kv.put(p.substring(0, eq), p.substring(eq + 1));
                }
                break;
            case "FAIL":
                s.kind = Kind.FAIL;
                int sp2 = tail.indexOf(' ');
                s.reason = sp2 < 0 ? tail : tail.substring(0, sp2);
                s.detail = sp2 < 0 ? "" : tail.substring(sp2 + 1).trim();
                break;
            case "DOWN":
                s.kind = Kind.DOWN;
                s.detail = tail;
                break;
            case "INFO":
                s.kind = Kind.INFO;
                s.detail = tail;
                break;
            case "LOG":
                s.kind = Kind.LOG;
                s.detail = tail;
                break;
            default:
                s.kind = Kind.OTHER;
                s.reason = word;
                s.detail = tail;
        }
        return s;
    }

    /** Single-quotes a value for /bin/sh. */
    public static String shellQuote(String v) {
        return "'" + v.replace("'", "'\\''") + "'";
    }

    /**
     * Runs inside the Debian chroot as root (dash). usage:
     *   m2link.sh up SSID IFACE FREQ PHY TABLE PREF   (password = first line of stdin; FREQ empty = no scan_freq; PHY auto)
     *   m2link.sh down IFACE TABLE PREF               (always safe to repeat)
     * Everything it prints is "M2LINK <OK|FAIL|DOWN|INFO|LOG> ...". It only removes what it created (state markers
     * under /var/lib/dashcamsync, ignored after a reboot) and never touches wlan0.
     */
    public static final String SCRIPT = """
#!/bin/sh
PATH=/usr/sbin:/usr/bin:/sbin:/bin
export PATH
D=/var/lib/dashcamsync
CONF=$D/wpa.conf
CTRL=$D/ctrl
LOG=$D/wpa.log
PIDF=$D/wpa.pid
ASSOC_TIMEOUT=${M2LINK_ASSOC_TIMEOUT:-20}
umask 077

say() { echo "M2LINK $*"; }
fail() { say FAIL "$*"; }

check_env() {
  if [ ! -r /proc/net/dev ] || [ ! -d /sys/class/net ] || [ ! -c /dev/null ]; then
    fail chroot_not_mounted "/proc, /sys or /dev are not mounted inside the chroot; start the Debian chroot first"
    return 1
  fi
  for b in iw ip wpa_supplicant wpa_cli; do
    if ! command -v $b >/dev/null 2>&1; then
      fail missing_binary "$b not found in the chroot (apt install iw wpa_supplicant iproute2)"
      return 1
    fi
  done
  return 0
}

# markers only count within the boot that wrote them (interfaces/rules vanish on reboot, names may be reused by Android)
state_check() {
  BOOT=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)
  if [ "$(cat $D/boot_id 2>/dev/null)" != "$BOOT" ]; then
    rm -f $D/iface.created $D/rule.added $D/route.added $PIDF
    echo "$BOOT" > $D/boot_id
  fi
}

do_down() {
  IF=$1; T=$2; P=$3
  if [ -f $D/rule.added ]; then
    if ip rule del pref "$P" 2>/dev/null; then say INFO "rule pref $P removed"; else say INFO "rule pref $P already gone"; fi
    rm -f $D/rule.added
  fi
  if [ -f $D/route.added ]; then
    ip route flush table "$T" 2>/dev/null
    say INFO "table $T flushed"
    rm -f $D/route.added
  fi
  CIF=$(cat $D/iface.created 2>/dev/null)
  if [ -n "$CIF" ] && [ -S "$CTRL/$CIF" ]; then
    wpa_cli -p "$CTRL" -i "$CIF" terminate >/dev/null 2>&1
  fi
  if [ -f $PIDF ]; then
    pid=$(cat $PIDF 2>/dev/null)
    n=0
    while [ -n "$pid" ] && [ -d /proc/$pid ] && [ $n -lt 5 ]; do sleep 1; n=$((n+1)); done
    if [ -n "$pid" ] && [ "$(cat /proc/$pid/comm 2>/dev/null)" = wpa_supplicant ]; then
      kill "$pid" 2>/dev/null
      say INFO "wpa_supplicant $pid killed"
    fi
    rm -f $PIDF
  fi
  if [ -n "$CIF" ]; then
    if [ -d /sys/class/net/$CIF ]; then
      iw dev "$CIF" del 2>/dev/null && say INFO "interface $CIF deleted" || say INFO "interface $CIF delete failed"
    fi
    rm -f $D/iface.created
  fi
  rm -rf $CONF $CTRL
  say DOWN OK
  return 0
}

do_up() {
  SSID=$1; IF=$2; FREQ=$3; PHY=$4; T=$5; P=$6
  IFS= read -r PW
  if [ -z "$SSID" ] || [ -z "$IF" ] || [ -z "$T" ] || [ -z "$P" ]; then fail bad_args "usage: up SSID IFACE FREQ PHY TABLE PREF"; return 1; fi
  if [ ${#PW} -lt 8 ] || [ ${#PW} -gt 63 ]; then fail bad_password "password must be 8..63 characters (got ${#PW})"; return 1; fi
  check_env || return 1
  if [ -f $D/iface.created ] || [ -f $D/rule.added ] || [ -f $D/route.added ]; then
    say INFO "cleaning up leftovers of an earlier run"
    do_down "$IF" "$T" "$P" >/dev/null
  fi
  if [ -d /sys/class/net/$IF ]; then
    fail iface_exists "$IF already exists and was not created by us; not touching it (set iface_name to another name)"
    return 1
  fi
  if ip rule show | grep -q "^$P:"; then
    fail pref_in_use "ip rule pref $P already exists and is not ours"
    return 1
  fi
  if [ -z "$PHY" ] || [ "$PHY" = auto ]; then
    PHY=$(iw dev wlan0 info 2>/dev/null | awk '/wiphy/ {print "phy" $2; exit}')
    [ -n "$PHY" ] || { fail no_phy "could not find the phy that owns wlan0 (iw dev wlan0 info)"; return 1; }
  fi
  say INFO "phy=$PHY iface=$IF freq=${FREQ:-any} table=$T pref=$P"
  OUT=$(iw phy "$PHY" interface add "$IF" type managed 2>&1) || { fail iface_add "$OUT"; return 1; }
  echo "$IF" > $D/iface.created
  OUT=$(ip link set "$IF" up 2>&1) || { fail link_up "$OUT"; do_down "$IF" "$T" "$P" >/dev/null; return 1; }
  mkdir -p $CTRL
  {
    echo "ctrl_interface=$CTRL"
    echo "update_config=0"
    echo "network={"
    echo "  ssid=\\"$SSID\\""
    echo "  psk=\\"$PW\\""
    [ -n "$FREQ" ] && echo "  scan_freq=$FREQ"
    echo "}"
  } > $CONF
  chmod 600 $CONF
  : > $LOG
  OUT=$(wpa_supplicant -B -i "$IF" -D nl80211 -c $CONF -f $LOG -P $PIDF 2>&1) || { fail wpa_start "$OUT"; do_down "$IF" "$T" "$P" >/dev/null; return 1; }
  i=0; ST=
  while [ $i -lt "$ASSOC_TIMEOUT" ]; do
    ST=$(wpa_cli -p $CTRL -i "$IF" status 2>/dev/null | sed -n 's/^wpa_state=//p')
    [ "$ST" = COMPLETED ] && break
    sleep 1; i=$((i+1))
  done
  if [ "$ST" != COMPLETED ]; then
    fail assoc_timeout "wpa_state=$ST after ${i}s"
    tail -n 15 $LOG 2>/dev/null | while IFS= read -r l; do say LOG "$l"; done
    do_down "$IF" "$T" "$P" >/dev/null
    return 1
  fi
  FR=$(wpa_cli -p $CTRL -i "$IF" status 2>/dev/null | sed -n 's/^freq=//p')
  OUT=$(ip addr add 192.168.42.2/24 dev "$IF" 2>&1) || { fail ip_addr "$OUT"; do_down "$IF" "$T" "$P" >/dev/null; return 1; }
  OUT=$(ip route add 192.168.42.0/24 dev "$IF" table "$T" 2>&1) || { fail ip_route "$OUT"; do_down "$IF" "$T" "$P" >/dev/null; return 1; }
  touch $D/route.added
  OUT=$(ip rule add to 192.168.42.0/24 lookup "$T" pref "$P" 2>&1) || { fail ip_rule "$OUT"; do_down "$IF" "$T" "$P" >/dev/null; return 1; }
  touch $D/rule.added
  say OK iface=$IF phy=$PHY freq=$FR ip=192.168.42.2 assoc_s=$i
  return 0
}

mkdir -p $D 2>/dev/null
case "$1" in
  up)
    shift
    [ -r /proc/sys/kernel/random/boot_id ] && state_check
    do_up "$@"
    exit $?
    ;;
  down)
    shift
    check_env || exit 1
    state_check
    do_down "$@"
    exit 0
    ;;
  *)
    fail bad_args "usage: m2link.sh up SSID IFACE FREQ PHY TABLE PREF | down IFACE TABLE PREF"
    exit 2
    ;;
esac
""";
}
