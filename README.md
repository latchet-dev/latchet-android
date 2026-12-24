# Latchet for Android

[中文](README.zh.md)

Connect Android 10 or later to a Latchet network. The system VPN routes Latchet addresses and private IPv4 routes. Apps using Android DNS can look up private names.

## Install

Download `latchet-arm64-v8a.apk` from [Releases](https://github.com/latchet-dev/latchet-android/releases) for a 64-bit ARM device. Choose `latchet-universal.apk` if unsure. Open the APK and follow Android’s installation prompts.

Sign in with Latchet, scan a QR code or paste a join key. Allow the VPN when prompted. Disconnect to keep the identity for later or choose “Forget this network” to delete it from the device.

## Build from source

The Git submodule pins the SDK, native library and test network to one commit. Local builds and GitHub Actions use the same sources. After switching revisions, run `git submodule update --init`.

On Linux x86_64, install Git, curl, unzip and a C compiler, then run the commands below in Bash. `toolchain.sh` downloads the Android SDK and NDK into `.tools/` and accepts the [Android SDK terms](https://developer.android.com/studio/terms) for you.

```bash
git clone --recurse-submodules https://github.com/latchet-dev/latchet-android.git
cd latchet-android
source ./toolchain.sh
./build.sh
```

`./build.sh` runs unit tests, Android Lint (`:app:lintDebug`), and builds the unsigned release APKs in `app/build/outputs/apk/release/`. For a local debug install, connect a device with USB debugging enabled and run `gradle :app:installDebug`.

[Apache-2.0](LICENSE) · [Name and icon usage](TRADEMARKS.md)
