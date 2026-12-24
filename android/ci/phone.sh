#!/bin/sh
# A phone with Hebrew as its language: upgrading keeps the place, the car's commands, a whole evening of use.
. android/ci/lib.sh
fail=0
ready
sh android/ci/upgrade-test.sh || { echo "UPGRADE FAILED"; fail=1; }
adb install -g $APK && adb install -g $TEST
adb logcat -c
[ "$1" = car ] && CLASS=$PKG.ReaderTest || CLASS=$PKG.PhoneTest
run_tests -e class $CLASS || fail=1
adb logcat -d -s ReaderTest Reader AndroidRuntime | tail -150
adb pull /data/local/tmp/shots . >/dev/null 2>&1 && for f in shots/*.png; do show "$f"; done
if [ "$1" != car ]; then
  # A headphone button when the app is not running at all.
  adb logcat -c
  adb shell am start -W -n $PKG/.MainActivity >/dev/null; sleep 6; adb shell input keyevent HOME; sleep 2
  adb shell am kill $PKG; sleep 2; echo "after kill: pid=$(adb shell pidof $PKG)"
  adb shell cmd media_session dispatch play; sleep 8
  adb shell dumpsys media_session | grep -A12 BooksToVoice | grep -m1 'state='
  if adb logcat -d | grep -E "ForegroundServiceDidNotStartInTime|FATAL EXCEPTION.*|ForegroundServiceStartNotAllowed"; then echo "BUTTON FAILED"; fail=1; else echo "BUTTON OK"; fi
fi
exit $fail
