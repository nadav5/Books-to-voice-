#!/bin/sh
# Installs the released app, saves a position, installs the new build over it and checks nothing moved.
set -e
PKG=il.booksvoice.reader
NEW=apk/app-debug.apk
gh release download android-latest -p books-to-voice.apk -O /tmp/old.apk --clobber
adb install /tmp/old.apk
start() { adb shell am start -W -n $PKG/.MainActivity >/dev/null; sleep 8; }
# Only one reason to be gone is not ours: Google Play services restarted and Android closed whoever used their fonts.
closed_by_google() { adb logcat -d -b all | grep -E "Killing .*$PKG/.*depends on provider com.google"; }
sql() { adb shell "run-as $PKG sqlite3 databases/progress.db \"$1\""; }
start
adb shell am force-stop $PKG
sql "INSERT OR REPLACE INTO pos VALUES('mybook.epub|123','My book',7,42,1700000000000)"
before=$(sql "SELECT * FROM pos")
adb logcat -b all -c
adb install -r -d $NEW
start
after=$(sql "SELECT * FROM pos")
echo "before: $before"
echo "after:  $after"
[ -n "$before" ] && [ "$before" = "$after" ]
if ! adb shell pidof $PKG >/dev/null; then
  echo "the new version is not running:"
  adb logcat -d -b all | grep -E "Killing.*$PKG|am_kill.*$PKG|am_crash|FATAL|AndroidRuntime: |died.*$PKG|Fatal signal" | cut -c1-260 | tail -40
  closed_by_google; start; adb shell pidof $PKG >/dev/null
fi
echo "UPGRADE OK"
adb uninstall $PKG >/dev/null
