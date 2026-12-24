# Shared by the emulator scripts.
PKG=il.booksvoice.reader
APK=apk/app-debug.apk
TEST=apk/app-debug-androidTest.apk
# Switches the whole system to Hebrew, which restarts it, and waits until it can be used again.
ready() {
  adb root; sleep 3; adb wait-for-device
  for u in 0 $(adb shell am get-current-user | tr -d '\r'); do adb shell settings --user $u put system system_locales he-IL; done
  adb shell setprop persist.sys.locale he-IL; adb shell stop; sleep 2; adb shell setprop sys.boot_completed 0; adb shell start; sleep 15
  for i in $(seq 1 60); do
    [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ] && adb shell pm path android 2>/dev/null | grep -q package: && adb shell am get-current-user >/dev/null 2>&1 && break
    sleep 3
  done
  # A car starts as the system and then switches to the driver; files can be opened only once that user is unlocked.
  for i in $(seq 1 60); do
    u=$(adb shell am get-current-user | tr -d '\r')
    if adb shell am get-started-user-state "$u" | grep -q RUNNING_UNLOCKED; then
      [ "$u" != 0 ] || ! adb shell pm has-feature android.hardware.type.automotive | grep -q true && break
    fi
    sleep 3
  done
  sleep 10; echo "user $u, ready, locale $(adb shell getprop persist.sys.locale)"
}
# Pictures go into the log as text, so they can be looked at without downloading an artifact.
show() { convert "$1" -resize "${2:-420x}" -quality 55 jpg:- | base64 -w0 | sed "s/^/IMG $(basename "$1" .png) /"; echo; }
shot() { adb exec-out screencap -p > "$1.png"; show "$1.png" "$2"; }
run_tests() {
  adb shell am instrument -w "$@" $PKG.test/androidx.test.runner.AndroidJUnitRunner > out.txt 2>&1 || true
  cat out.txt
  grep -q '^OK (' out.txt && return 0
  # The test alone does not say why a process disappeared; the system's log does.
  adb logcat -d -b all | grep -E "Killing|has died|Force stopping|lowmemory|FATAL|Fatal signal|DEBUG  *:|am_crash|am_kill|am_proc_died|dying proc|WIN DEATH" | cut -c1-260 | tail -60
  return 1
}
