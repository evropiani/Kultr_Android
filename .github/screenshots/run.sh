#!/usr/bin/env bash
# The store screenshots in the emulator, against the made-up library on the
# demo server from Kultr's scripts/demo (port 4533 on the runner, which the
# emulator reaches as 10.0.2.2). Needs a running emulator and a debug build;
# the pictures go to shots/.
set -u
cd "$(dirname "$0")/../.."
mkdir -p shots
APP=app.kultr.android
DRIVER=$APP/.e2e.ScreenshotDriver

step() {
  adb shell "run-as $APP rm -f files/kultr-shot-done"
  adb shell am broadcast -n "$DRIVER" --es step "$1" --es arg "'${2:-}'" > /dev/null
  DONE=""
  for _ in $(seq 1 600); do
    DONE=$(adb shell "run-as $APP cat files/kultr-shot-done 2>/dev/null" | tr -d '\r')
    [ -n "$DONE" ] && break
    sleep 0.3
  done
  echo "$1 ${2:-}: ${DONE:-timed out}" | tee -a shots/log.txt
}
shot() {
  sleep "${2:-3}"
  adb exec-out screencap -p > "shots/$1.png"
}

adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb shell settings put global hide_error_dialogs 1
adb shell settings put global window_animation_scale 0
# A tidy status bar: 9:41, full battery, no notifications.
adb shell settings put global sysui_demo_allowed 1
demo() { adb shell am broadcast -a com.android.systemui.demo -e command "$@" > /dev/null; }
demo enter
demo clock -e hhmm 0941
demo battery -e level 100 -e plugged false
demo network -e wifi show -e level 4 -e mobile show -e datatype none -e level 4
demo notifications -e visible false
adb shell cmd uimode night no

step signin http://10.0.2.2:4533
adb shell am start -W -n "$APP/.KultrActivity" > /dev/null
sleep 6
step crate "Paper Suns|Northern Glass"
# Something in the player bar, paused.
step play "Quartz"
sleep 4
step pause
step route home; shot home 5
step route library/ALBUMS; shot albums
step route library/ARTISTS; shot artists
step route crate/late-night; shot crate
step route studio; shot studio
step route settings; shot settings
step play "Northern Glass"
step album "Northern Glass"; shot album 5
step route player; shot player 4

adb shell cmd uimode night yes
sleep 3
step route home; shot dark-home 5
step route library/ALBUMS; shot dark-albums
step route player; shot dark-player 4

adb logcat -d -s KultrShots:* AndroidRuntime:E > shots/logcat.txt 2>&1 || true
