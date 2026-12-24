# Shared by the emulator scripts.
PKG=il.booksvoice.reader
APK=apk/app-debug.apk
TEST=apk/app-debug-androidTest.apk
# Changing the language restarts Android once more after it reports that it has started.
ready() {
  adb wait-for-device; sleep 20
  for i in $(seq 1 60); do
    [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ] && adb shell pm path android 2>/dev/null | grep -q package: && adb shell am get-current-user >/dev/null 2>&1 && break
    sleep 3
  done
  sleep 10; echo "ready, locale $(adb shell getprop persist.sys.locale)"
}
# Pictures go into the log as text, so they can be looked at without downloading an artifact.
show() { convert "$1" -resize "${2:-420x}" -quality 55 jpg:- | base64 -w0 | sed "s/^/IMG $(basename "$1" .png) /"; echo; }
shot() { adb exec-out screencap -p > "$1.png"; show "$1.png" "$2"; }
run_tests() {
  adb shell am instrument -w "$@" $PKG.test/androidx.test.runner.AndroidJUnitRunner > out.txt 2>&1 || true
  cat out.txt
  grep -q '^OK (' out.txt
}
