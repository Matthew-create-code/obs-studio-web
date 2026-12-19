import os, re, shutil

PKG = "android/app/src/main/java/com/obsstudioweb/app"
os.makedirs(PKG, exist_ok=True)
for f in ("MainActivity.java", "ScreenRecorderPlugin.java", "ScreenRecordService.java"):
    shutil.copy(os.path.join("android-native", f), os.path.join(PKG, f))

RES_SRC = "assets/android-res"
for root, _, fs in os.walk(RES_SRC):
    for f in fs:
        sp = os.path.join(root, f)
        dp = os.path.join("android/app/src/main/res", os.path.relpath(sp, RES_SRC))
        os.makedirs(os.path.dirname(dp), exist_ok=True)
        shutil.copy(sp, dp)

M = "android/app/src/main/AndroidManifest.xml"
s = open(M, encoding="utf-8").read()
PERMS = ["RECORD_AUDIO", "CAMERA", "MODIFY_AUDIO_SETTINGS", "FOREGROUND_SERVICE",
         "FOREGROUND_SERVICE_MEDIA_PROJECTION", "FOREGROUND_SERVICE_MICROPHONE",
         "POST_NOTIFICATIONS", "WAKE_LOCK"]
extra = "".join('    <uses-permission android:name="android.permission.%s" />\n' % p for p in PERMS)
extra += '    <uses-feature android:name="android.hardware.camera" android:required="false" />\n'
INTENT = ('        <intent-filter>\n'
          '            <action android:name="android.intent.action.VIEW" />\n'
          '            <category android:name="android.intent.category.DEFAULT" />\n'
          '            <category android:name="android.intent.category.BROWSABLE" />\n'
          '            <data android:scheme="obsstudio" android:host="auth" />\n'
          '        </intent-filter>\n')
if "FOREGROUND_SERVICE_MEDIA_PROJECTION" not in s:
    s = s.replace("</manifest>", extra + "</manifest>")
    s = s.replace("</application>",
        '        <service android:name=".ScreenRecordService" android:exported="false" '
        'android:foregroundServiceType="mediaProjection|microphone" />\n    </application>')
    s = re.sub(r"<activity\b", '<activity android:screenOrientation="sensorLandscape"', s, count=1)
    s = s.replace("</activity>", INTENT + "        </activity>", 1)
open(M, "w", encoding="utf-8").write(s)
print(s)

# Embed the build number so the app's "Check For Updates" can compare versions.
G = "android/app/build.gradle"
g = open(G, encoding="utf-8").read()
n = max(int(os.environ.get("GITHUB_RUN_NUMBER", "1") or "1"), 1)
g = re.sub(r"versionCode\s+\d+", "versionCode %d" % n, g, count=1)
g = re.sub(r'versionName\s+"[^"]*"', 'versionName "apk-%d"' % n, g, count=1)
open(G, "w", encoding="utf-8").write(g)
