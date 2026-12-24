#!/bin/sh
# A real car screen (Android Automotive): the system's own media app shows and controls our player.
. android/ci/lib.sh
ready
adb install -g $APK && adb install -g $TEST || exit 1
U=$(adb shell am get-current-user | tr -d '\r'); echo "user $U"
adb shell settings --user $U put secure tts_default_synth $PKG.test
run_tests --user $U -e class $PKG.CarSeed || exit 1
adb logcat -c
dump() { adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb shell cat /sdcard/u.xml > ui.xml; python3 android/ci/ui.py list; }
tap() { dump >/dev/null; xy=$(python3 android/ci/ui.py find "$1"); echo "tap $1 -> $xy"; [ -n "$xy" ] && adb shell input tap $xy; sleep "${2:-3}"; }
open() { adb shell am start --user $U -a android.car.intent.action.MEDIA_TEMPLATE -e android.car.intent.extra.MEDIA_COMPONENT $PKG/$PKG.ReaderService; sleep 8; }
state() { adb shell dumpsys media_session | grep -A14 BooksToVoice | grep -E 'state=|description=' ; }
open; shot car-1-home 800x; dump
tap "פרקים"; shot car-2-chapters 800x
tap "מקומות"; shot car-3-places 800x
tap "ספרים"; shot car-4-books 800x
source() { echo "== source $1"; adb shell dumpsys car_service --services CarMediaService | tr -d '\r' | head -40; }
source before; tap "המשך"; tap "מבוא לניצחון" 8; source after; sleep 6; shot car-5-playing 800x; dump; state
fail=0
grep -q "בסיס האימונים" ui.xml || { echo "CAR FAILED: the player screen does not show the chapter"; fail=1; }
adb shell input keyevent 87; sleep 5; dump; shot car-6-next 800x
grep -q "קצין" ui.xml || { echo "CAR FAILED: the next chapter is not shown"; fail=1; }
adb logcat -d | grep -E "CAR\.MEDIA|CarMedia|MediaActivity|MediaSource|PlaybackView|PlaybackFrag|MediaBrowser" | cut -c1-240 | tail -60
adb shell pidof $PKG; adb logcat -d -s AndroidRuntime Reader | tail -40
exit $fail
