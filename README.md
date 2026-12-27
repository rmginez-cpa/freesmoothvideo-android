# FreeSmoothVideo

An Android video player that makes 30 fps video look smooth. It works out how things move
between two frames and draws the missing pictures in real time, for 60, 90 or 120 fps.

**Status: milestone 3 of 6.** The app plays videos through its own drawing path, still without
smoothing them, and has a speed test that measures how well a phone can run the finished
interpolation engine. The two come together in milestone 4. See [docs/PLAN.md](docs/PLAN.md).

## Modules

| Module | What it is |
|---|---|
| `:engine` | The interpolation pipeline and its GLES 3.1 shaders. No Android code, so it is tested on a desktop driver |
| `:core` | Timing, bookkeeping, routing and report logic in plain Kotlin |
| `:app` | The Android app: home, player (Media3 with our own video sink) and speed test |

## Build

You need JDK 21 and the Android SDK with platform 37.2, NDK 29.0.14206865 and CMake 3.31.6.

```bash
./gradlew test                      # needs Mesa's EGL and GLES drivers on Linux
./gradlew :app:assemblePreview      # optimised APK, signed with your own debug key
tools/check-apk.sh app/build/outputs/apk/preview/app-preview.apk
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
tools/emulator-smoke.sh             # the shaders, on a running emulator
tools/emulator-player.sh            # the player, on a running emulator
```

Release builds are not signed. Keep signing keys out of this repository.
