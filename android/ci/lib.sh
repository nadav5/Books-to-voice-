# Shared by the emulator scripts.
PKG=il.booksvoice.reader
APK=apk/app-debug.apk
TEST=apk/app-debug-androidTest.apk
# Pictures go into the log as text, so they can be looked at without downloading an artifact.
show() { convert "$1" -resize "${2:-420x}" -quality 55 jpg:- | base64 -w0 | sed "s/^/IMG $(basename "$1" .png) /"; echo; }
shot() { adb exec-out screencap -p > "$1.png"; show "$1.png" "$2"; }
run_tests() {
  adb shell am instrument -w "$@" $PKG.test/androidx.test.runner.AndroidJUnitRunner > out.txt 2>&1 || true
  cat out.txt
  grep -q '^OK (' out.txt
}
