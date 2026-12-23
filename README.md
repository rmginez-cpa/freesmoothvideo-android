# FreeSmoothVideo

An Android video player that makes 30 fps video look smooth. It works out how things move
between two frames and draws the missing pictures in real time, for 60, 90 or 120 fps.

**Status: milestone 1 of 6.** The interpolation engine works, and the app is a speed test that
measures how well a phone can run it. The player comes next. See [docs/PLAN.md](docs/PLAN.md).

## Modules

| Module | What it is |
|---|---|
| `:engine` | The interpolation pipeline and its GLES 3.1 shaders. No Android code, so it is tested on a desktop driver |
| `:core` | Timing, statistics and report logic in plain Kotlin |
| `:app` | The Android app |

## Build

You need JDK 21 and the Android SDK with platform 37.2, NDK 29.0.14206865 and CMake 3.31.6.

```bash
./gradlew test                      # needs Mesa's EGL and GLES drivers on Linux
./gradlew :app:assemblePreview      # optimised APK, signed with your own debug key
tools/check-apk.sh app/build/outputs/apk/preview/app-preview.apk
tools/emulator-smoke.sh             # needs :app:assembleDebug and a running emulator
```

Release builds are not signed. Keep signing keys out of this repository.
