#!/bin/sh
# A phone with Hebrew as its language: upgrading keeps the place, the car's commands, a whole evening of use.
. android/ci/lib.sh
fail=0
ready
sh android/ci/upgrade-test.sh || { echo "UPGRADE FAILED"; fail=1; }
adb install -g $APK && adb install -g $TEST
adb logcat -b all -c
[ "$1" = car ] && CLASS=$PKG.ReaderTest || CLASS=$PKG.PhoneTest
run_tests -e class $CLASS || {
  # The test runs inside the app and dies with it. What the app itself does in that case is checked further down.
  if adb logcat -d -b all | grep -E "Killing .*$PKG/.*depends on provider"; then
    echo "AGAIN: Google Play services restarted and Android closed the app under test"
    adb uninstall $PKG; adb install -g $APK; run_tests -e class $CLASS || fail=1
  else fail=1; fi
}
adb logcat -d -s ReaderTest Reader AndroidRuntime | tail -150
adb pull /data/local/tmp/shots . >/dev/null 2>&1 && for f in shots/*.png; do show "$f"; done
if [ "$1" != car ]; then
  # A headphone button when the app is not running at all: it must start by itself and go on with the book.
  state() { adb shell dumpsys media_session | grep -A14 '^ *BooksToVoice ' | grep -m1 -oE 'state=PlaybackState .state=[A-Z0-9_()]*|error=[^}]*' | tr '\n' ' '; }
  button() { adb shell cmd media_session dispatch $1; sleep ${2:-6}; echo "after $1: $(state)"; }
  adb shell am start -W -n $PKG/.MainActivity >/dev/null; sleep 8; button play; button pause 3
  adb shell input keyevent HOME; sleep 2; adb logcat -c
  for n in 1 2 3 4 5; do
    adb shell "kill -9 \$(pidof $PKG)"; sleep 2; echo "after kill $n: pid=$(adb shell pidof $PKG)"
    button play 7
    case "$(state)" in *PLAYING*|*state=3*) ;; *) echo "BUTTON FAILED: the book did not start, time $n"; fail=1;; esac
    button pause 2
  done
  # Closed by the system in the middle of a sentence: goes on by itself, without a button.
  playing() { case "$(state)" in *PLAYING*|*state=3*) true;; *) false;; esac; }
  waits() { for i in $(seq 1 45); do playing && { echo "$1: reading again after ${i}s"; return; }; sleep 1; done; echo "BUTTON FAILED: $1: still silent"; fail=1; }
  button play 5; adb shell "kill -9 \$(pidof $PKG)"; sleep 1; waits "app closed while reading"
  sleep 5; adb shell 'kill -9 $(pidof com.google.android.gms.persistent)'; sleep 4; waits "Google Play services restarted"
  # Paused on purpose and then closed: must stay silent.
  button pause 2; adb shell "kill -9 \$(pidof $PKG)"; sleep 25
  if playing; then echo "BUTTON FAILED: started talking by itself"; fail=1; else echo "stays silent after a pause: $(state)"; fi
  [ $fail = 0 ] || adb logcat -d | grep -E " Reader *:|TextToSpeech|TTS|booksvoice" | cut -c1-220 | tail -50
  if adb logcat -d | grep -E "ForegroundServiceDidNotStartInTime|FATAL EXCEPTION.*|ForegroundServiceStartNotAllowed"; then echo "BUTTON FAILED"; fail=1; else echo "BUTTON OK"; fi
fi
exit $fail
