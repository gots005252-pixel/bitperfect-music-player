# ニュース番組の実機相当の確認（program-check.yml から動かす）：合成と再生のテスト → 縮小版を上書きして画面を撮る
set -x
mkdir -p shots
adb push /tmp/song.mp3 /sdcard/Music/song.mp3
for n in $(seq 15); do adb shell content call --method scan_volume --uri content://media --arg external_primary; sleep 4; adb shell content query --uri content://media/external/audio/media --projection title | grep -q 坂道 && break; done
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb install -r -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -c
adb shell am instrument -w jp.tokan.bitperfect.test/androidx.test.runner.AndroidJUnitRunner | tee test.txt
adb logcat -d -s PGTEST AndroidRuntime:E | sed 's/^/L|/' | tail -80
adb install -r -g app/build/outputs/apk/release/app-release.apk
adb shell settings put global hide_error_dialogs 1
adb logcat -c
adb shell am start -n jp.tokan.bitperfect/.MainActivity
sleep 12
shot() { adb exec-out screencap -p > shots/$1.png; }
tap() { for n in 1 2 3 4; do adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb pull /sdcard/u.xml u.xml >/dev/null 2>&1
  P=$(python3 -c "
import re,sys
for m in re.finditer(r'<node [^>]*?text=\"([^\"]*)\"[^>]*?content-desc=\"([^\"]*)\"[^>]*?bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"',open('u.xml').read()):
    if sys.argv[1] in m[1]+m[2]: print((int(m[3])+int(m[5]))//2,(int(m[4])+int(m[6]))//2); break" "$1"); test -n "$P" && { adb shell input tap $P; sleep 3; return; }; sleep 3; done; echo "L|見つからない $1"; }
shot 0start
tap キャンセル; tap ラジオ; shot 1radio
tap ニュース＆ミュージック; shot 2program
tap 図書館の返却; adb shell input swipe 500 1500 500 600; sleep 2; shot 4open
adb shell input swipe 500 600 500 1900; sleep 1; tap Menu; shot 6menu; tap 番組の設定; shot 7settings; adb shell input swipe 500 1700 500 300; sleep 2; shot 8settings2
tap 保存; tap 新しい番組; sleep 25; shot 5error
tap 番組を聴く; sleep 4; tap スピーカーで; sleep 3; shot 3playing
adb logcat -d -s AndroidRuntime:E | sed 's/^/L|/' | tail -40
grep -q 'OK (' test.txt
