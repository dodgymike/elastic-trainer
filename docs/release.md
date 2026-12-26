# Release build

The release build is shrunk and obfuscated by R8 (`isMinifyEnabled`, `isShrinkResources`; rules in
`app/proguard-rules.pro`) and is about a tenth the size of the debug APK. See D27 in DECISIONS.md.

## 1. Create a keystore (once, outside the repo)

```
mkdir -p ~/keys
keytool -genkeypair -v -keystore ~/keys/elastic-trainer.jks -alias elastic-trainer \
  -keyalg RSA -keysize 4096 -validity 10000
```

keytool asks for the passwords and a name. Back up the `.jks` file and its passwords: updates to an
installed app must be signed with the same key. Never put the keystore in the repo (the repo is public).

## 2. Fill in keystore.properties

```
cp keystore.properties.example keystore.properties   # gitignored
```

Set `storeFile` (absolute, or relative to the repo root), `storePassword`, `keyAlias` and `keyPassword`.
Without this file the release APK is unsigned (`app-release-unsigned.apk`) and cannot be installed.
For local testing only, `-Prelease.debugSign=true` signs it with the debug key instead.

## 3. Build

```
scripts/release.sh /path/to/design/handover/index.html     # or HANDOVER_PAGE=... scripts/release.sh
GRADLE_ARGS=-Prelease.debugSign=true scripts/release.sh ... # debug-key signed, local testing
```

It prints the APK path, its size and its signing state (the certificate name and SHA-256, never a
password). The release build needs the handover page: without one it fails rather than ship without
the 28-day programme.

Versions: `versionCode` is the number of commits in `HEAD` (override with `-PversionCode=N`), so each
build from a newer commit can update the last; `versionName` is `0.2.<versionCode>` (override with
`-PversionName=...`).

## 4. Install on the phone

```
adb devices
adb install -r app/build/outputs/apk/release/app-release.apk
```

The first time you switch from the debug build to a build signed with your own key, Android refuses the
update (different signature). You must `adb uninstall com.elasticninja.trainer` first, and that **deletes
the app's data** (progress, settings, logs). Back it up first: the app has no export yet, so use Android
backup (`adb shell bmgr backupnow com.elasticninja.trainer`, or Settings, Google, Backup) and do not count
on it being restored. After that, `adb install -r` with the same key keeps the data.
