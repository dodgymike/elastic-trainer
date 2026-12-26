# Source me: toolchain env for elastic-trainer (JDK 17 + Android SDK in ~/Library/Android/sdk).
export JAVA_HOME="${JAVA_HOME_17:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
ANDROID_CLI=/opt/homebrew/share/android-commandlinetools/cmdline-tools/latest/bin/android
