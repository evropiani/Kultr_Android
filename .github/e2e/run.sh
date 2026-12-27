#!/usr/bin/env bash
# Konnekt in the emulator, over the real messenger: with a second device in
# the room of a pretend Navidrome account (peer.mjs), then with Kultr in a
# browser, connected with a code (visit.mjs). Needs a running emulator, a debug
# build, and the web player built into the folder $WEB; pictures and logs go
# to shots/.
set -u
cd "$(dirname "$0")/../.."
mkdir -p shots
APP=app.kultr.android
TEST=$APP/.e2e.KonnektTest
read_mark() { adb shell "run-as $APP cat files/kultr-ready-$1 2>/dev/null"; }
# From inside the emulator the runner is 10.0.2.2.
node .github/e2e/navidrome.mjs 4533 > shots/connect-navidrome.txt 2>&1 &
NAVIDROME=$!

adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb shell cmd uimode night yes
# A slow emulator complains about its own System UI, over the pictures.
adb shell settings put global hide_error_dialogs 1
adb shell am broadcast -n "$TEST" --es server http://10.0.2.2:4533
for _ in $(seq 1 100); do SIGNED=$(read_mark signed-in); [ -n "$SIGNED" ] && break; sleep 0.3; done
echo "Signed in: ${SIGNED:-timed out}"
adb shell am start -W -n "$APP/.KultrActivity"

node .github/e2e/peer.mjs http://127.0.0.1:4533 android > shots/connect-peer.txt 2>&1 &
PEER=$!
adb shell am broadcast -n "$TEST"
RESULT="timed out"
END=$((SECONDS + 420))
while [ $SECONDS -lt $END ]; do
  MARKS=$(adb shell "run-as $APP ls files" | tr -d '\r')
  for shot in ask sheet player mini settings; do
    if grep -qx "kultr-ready-$shot" <<< "$MARKS"; then
      adb exec-out screencap -p > "shots/connect-$shot.png"
      adb shell "run-as $APP rm files/kultr-ready-$shot"
    fi
  done
  if grep -qx kultr-ready-connect <<< "$MARKS"; then RESULT=$(read_mark connect); break; fi
  sleep 0.3
done
[ "$RESULT" = ok ] || adb exec-out screencap -p > shots/connect-end.png
PEER_RESULT=ok
if kill "$PEER" 2>/dev/null; then PEER_RESULT="still waiting"; else wait "$PEER" || PEER_RESULT=failed; fi
cat shots/connect-peer.txt

VISIT_RESULT=ok
timeout 1200 node .github/e2e/visit.mjs "$WEB" shots 2>&1 | tee shots/visit.txt
[ "${PIPESTATUS[0]}" = 0 ] || VISIT_RESULT=failed

kill "$NAVIDROME" 2>/dev/null
adb logcat -d > shots/connect-log.txt
echo "Phone: $RESULT, laptop: $PEER_RESULT, shared devices: $VISIT_RESULT" | tee shots/connect.txt
[ "$RESULT" = ok ] && [ "$PEER_RESULT" = ok ] && [ "$VISIT_RESULT" = ok ]
