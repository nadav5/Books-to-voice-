#!/bin/sh
# Installs the released app, saves a position, installs the new build over it and checks nothing moved.
set -e
PKG=il.booksvoice.reader
NEW=android/app/build/outputs/apk/debug/app-debug.apk
gh release download android-latest -p books-to-voice.apk -O /tmp/old.apk --clobber
adb install /tmp/old.apk
start() { adb shell am start -W -n $PKG/.MainActivity >/dev/null; sleep 8; }
sql() { adb shell "run-as $PKG sqlite3 databases/progress.db \"$1\""; }
start
adb shell am force-stop $PKG
sql "INSERT OR REPLACE INTO pos VALUES('mybook.epub|123','My book',7,42,1700000000000)"
before=$(sql "SELECT * FROM pos")
adb install -r -d $NEW
start
after=$(sql "SELECT * FROM pos")
echo "before: $before"
echo "after:  $after"
[ -n "$before" ] && [ "$before" = "$after" ]
adb shell pidof $PKG >/dev/null
echo "UPGRADE OK"
adb uninstall $PKG >/dev/null
