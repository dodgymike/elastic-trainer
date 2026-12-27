# Release build

The release build is shrunk and obfuscated by R8 (`isMinifyEnabled`, `isShrinkResources`; rules in
`android/app/proguard-rules.pro`) and is about a tenth the size of the debug APK. See D27 in DECISIONS.md.

## Read this first: your own key deletes the app's data

Android only updates an app with an APK signed by the same key. The debug build on your phone is signed
with the debug key. Switching to a build signed with **your own key** means uninstalling first, and that
**deletes the app's data** (progress, settings, logs). Android backup does **not** restore it across a key
change. Switching back later deletes it again.

Until the app has an export/import path, stay on the debug build, or use the optimised release build signed
with the same debug key, which installs over the debug build with `adb install -r` and keeps the data:

```
GRADLE_ARGS=-Prelease.debugSign=true scripts/release.sh /path/to/design/handover/index.html
adb install -r android/app/build/outputs/apk/release/app-release.apk
```

To go back from that to a debug build, use `adb install -r -d android/app/build/outputs/apk/debug/app-debug.apk`:
debug builds are always versionCode 1, so `-d` (allow downgrade) is needed.

### Keep a private copy of the data first

The plain debug build allows `run-as`, so you can copy its files (all the app keeps is in `files/`) to your
computer. This works only while that debuggable debug build is installed, not the debug-signed release or a
build signed with your own key. Keep the copy OUTSIDE the repo (the repo is public):

```
mkdir -p ~/trainer-backup
adb shell am force-stop com.elasticninja.trainer
adb exec-out run-as com.elasticninja.trainer tar cf - files > ~/trainer-backup/files-$(date +%F).tar
```

Restoring also needs the plain debug build installed. Stop the app first; the tar streams in, nothing is left
on the phone's shared storage:

```
adb shell am force-stop com.elasticninja.trainer
adb exec-in run-as com.elasticninja.trainer tar xf - < ~/trainer-backup/files-YYYY-MM-DD.tar
```

## 1. Create a keystore (once, outside the repo)

```
mkdir -p ~/keys
keytool -genkeypair -v -keystore ~/keys/elastic-trainer.jks -alias elastic-trainer \
  -keyalg RSA -keysize 4096 -validity 10000
```

keytool asks for the passwords and a name. Back up the `.jks` file and its passwords: every later update must
be signed with the same key. Never put the keystore in the repo; the build refuses a `storeFile` inside it.

## 2. Fill in keystore.properties

```
cp android/keystore.properties.example android/keystore.properties   # gitignored
```

Set `storeFile` (an absolute path outside the repo), `storePassword`, `keyAlias` and `keyPassword`. A build
from a git worktree also finds the file in the main checkout's `android/`. A missing key or a bad `storeFile` fails the
release build with the key's name (never its value). Without the file the release APK is unsigned
(`app-release-unsigned.apk`) and cannot be installed.

## 3. Build

```
scripts/release.sh /path/to/design/handover/index.html     # or HANDOVER_PAGE=... scripts/release.sh
```

It prints the APK path, its size, the R8 mapping file and the signing state (the certificate name and
SHA-256, never a password). The release build needs the handover page: without one it fails rather than ship
without the 28-day programme.

Keep a copy of `android/app/build/outputs/mapping/release/mapping.txt` for each build you install (outside the repo,
next to the backup): it is the only way to read a crash stack trace from that build.

Versions: release `versionCode` is the number of commits in `HEAD`, so a build from a newer commit updates the
last. A shallow clone or missing git fails the release build unless you pass `-PversionCode=N`
(a positive integer; anything else fails too). `versionName`
is `0.2.<versionCode>` (override with `-PversionName=...`). Debug builds are always versionCode 1, `0.2-debug`.

## 4. Install on the phone with your own key

Only after reading the section at the top and keeping a copy of the data:

```
adb devices
adb uninstall com.elasticninja.trainer        # first switch only: DELETES the app's data
adb install android/app/build/outputs/apk/release/app-release.apk
```

After that, `adb install -r` with the same key keeps the data.
