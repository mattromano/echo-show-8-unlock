#!/system/bin/sh
# adbd watchdog for the unlocked Echo Shows. Installed as /system/bin/kh-adbd-watchdog.sh.
# Started once per boot by Kitchen Home (AdbWatchdog.java) through a local adb shell, because
# SELinux won't let an init service run a shell as root on these units. It must run as root (su).
#
# Problem it fixes: Fire OS adbd serves one TCP (Wi-Fi adb) connection at a time. If the PC's
# connection dies without a clean close (adb server restart, Wi-Fi blip, PC sleep), adbd keeps
# waiting on it, and every new `adb connect` is accepted by the kernel but never read, so the PC
# shows the device as "offline" until the Echo is power-cycled.
#
# Check: a socket on port 5555 whose receive queue still holds unread bytes at two checks in a
# row (30 s apart) is a client adbd is ignoring. Then adbd is restarted, which drops the dead
# connection, and the PC's next connect works. A healthy connection never keeps unread data for 30 s.

INTERVAL=30
# One copy only: debug.kh.adbdwd holds the running watchdog's pid (cleared on reboot).
old=$(getprop debug.kh.adbdwd)
if [ -n "$old" ] && [ "$old" != "$$" ] && grep -q kh-adbd-watchdog "/proc/$old/cmdline" 2>/dev/null; then
  exit 0
fi
setprop debug.kh.adbdwd $$
prev=""
log -t kh-adbd-watchdog "started (pid $$)"
while true; do
  sleep $INTERVAL
  cur=""
  for f in /proc/net/tcp /proc/net/tcp6; do
    [ -r "$f" ] || continue
    while read sl local rem st queues tr retr uid tmo inode rest; do
      case "$local" in *:15B3) ;; *) continue ;; esac   # 0x15B3 = 5555
      [ "${queues#*:}" != "00000000" ] && cur="$cur $inode"
    done < "$f"
  done
  stuck=""
  for i in $cur; do
    case " $prev " in *" $i "*) stuck=1 ;; esac
  done
  if [ -n "$stuck" ]; then
    log -t kh-adbd-watchdog "a connection on :5555 has been ignored for ${INTERVAL}s+, restarting adbd"
    setprop ctl.restart adbd
    prev=""
    sleep 10
    continue
  fi
  prev="$cur"
done
