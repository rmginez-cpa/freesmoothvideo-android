# Merged plan: Android player that turns 30 fps video into smooth 60 fps (90/120 where the phone can hold it)

**Labels:** [ran] = I executed it now. [src] = I read it in Media3 1.11.2 or Android API sources. [earlier] = run by a previous stage, not repeated by me. [inf] = my inference. [guess] = starting number to tune on a phone.

"Design 1" and "Design 2" are the two earlier drafts this plan was merged from.

**Status:** approved. The target phone is a Samsung Galaxy Z Fold 8. Progress and changes to the plan are at the end.

## 1. What I checked before merging

| Check | Result |
|---|---|
| The exact shader setup chosen below, 8-bit luma, 4 real 1080p clips | [ran] Holds up; numbers in section 5 |
| Release build with R8, NDK, Media3 exoplayer + ui + session | [ran] **Works.** 1.8 MB APK, zipalign 16 KB check passed, debug-signed, not installed. Neither design had a release build. Maven Central returned HTTP 429 many times first |
| "Playback kept flipping to BUFFERING" (Design 1 blamed its sink) | [ran] The log shows the **audio** renderer going not-ready, with audio underruns, on a very slow emulator. Outside seeks I saw no video not-ready events in the stretch I read. Not a sink bug |
| Changing playback speed by 0.1% mid-play (Design 2's "smooth sync") | [src] Media3 drains the audio pipeline on each change. Speed is not applied to passthrough or float audio. Rejected |
| MKV frame rate | [src] `MatroskaExtractor` reads the default frame duration but never sets `Format.frameRate`. A 60 fps MKV would slip past both designs' routing rule |
| Live switching between the two renderers | [src] Needs a track-selector option that is **off by default**. Neither design mentions it |
| Real present times from Kotlin | [ran] `EGLExt` in the SDK 37.2 `android.jar` has no method for them. A small native file is required |
| 29.97 fps "glide" simulation | [ran] Reproduces: 36 glides in 10 minutes, at most 8.4 ms sync error, no repeated frames |

## 2. Decisions

| Topic | Choice | Why |
|---|---|---|
| Player core | ExoPlayer 1.11.2 with our own `VideoSink` | Both designs ran one end to end in the emulator; the effects route officially excludes timestamp changes |
| Unsupported content | Two video renderers in one player: ours first, stock second (Design 1) | Design 1 ran 30→60→30 fps clip switching without errors [earlier] |
| Engine language | Kotlin, plus one small C file (about 100 lines) for present times | Avoids Design 2's full C++ engine and weak-API build flags, but keeps its one real advantage |
| "Off" button | Handled **inside our sink** (real frames only). The next open uses the stock renderer | Switching renderers live restarts the decoder |
| Motion search | One symmetric search per frame pair, diamond refinement | Same quality as the full 3x3 refinement for about a third less work |
| Final warp | Fragment shader straight to the window (Design 2) | Compute shaders cannot write to the window, so Design 1 needs an extra full-screen pass |
| 29.97 on a 60 Hz screen | Glide (Design 1) | Leaves audio alone |
| Controls | Media3 `PlayerView` with small overlays (Design 1) | Seek bar, track pickers and subtitles already exist |
| First thing built | A **phone probe APK** (new) | GPU speed is the largest unknown. Both designs only learned it at M4 |

## 3. Architecture

```
file -> ExoPlayer (demux, audio, clock, seek, subtitles)
          |- StockRenderer ------------------------------> SurfaceView
          '- SmoothRenderer + SmoothSink
               decoder -> SurfaceTexture -> 6-frame ring -> luma pyramid
                 -> motion field (once per pair) -> warp (once per output)
                 -> EGL window ---------------------------> SurfaceView
Subtitles and controls: separate views above the video, never warped
```

**Threads**
- Main: UI.
- ExoPlayer playback thread: sink calls only. It waits on GL only for init, surface change and flush, each with a timeout.
- `smooth-gl`: owns all GL work, its own Choreographer and the buffer swap.

**Routing to the stock renderer**
- HDR, Dolby Vision, 10-bit or DRM.
- More than 1920x1088 **pixels in total**, so portrait 1080x1920 still qualifies.
- Known frame rate above 48.
- GLES below 3.1, or a failed shader self-test.

**When the file does not declare its properties**
- *Unknown frame rate:* the sink measures timestamps and shows real frames only if the rate is above 48.
- *Hidden HDR:* override `onOutputFormatChanged` and read the decoder's colour transfer. If it is HDR, reroute the item to stock.
- Rerouting needs `setAllowInvalidateSelectionsOnRendererCapabilitiesChange(true)`.

**Sink rules**
1. `setOutputSurfaceInfo`, `flush`, `setPlaybackSpeed` and the timestamp adjustment can arrive before `initialize`. Store them.
2. `signalEndOfCurrentInputStream` repeats and can arrive before any frame. `signalEndOfInput` did not arrive in the emulator run. Playback has ended when the last received frame has been shown.
3. The renderer does not tell the sink when it is disabled. Override `onDisabled` (flush) and `onReset` (release the EGL window).
4. Call the frame handler's `render()` or `skip()` **inside** `handleInputFrame`. It touches the codec on the playback thread.
5. Allow up to 2 decoder frames in flight. With 1 and Media3's 10 ms loop, intake is capped near 100 fps.
6. If an input frame is already more than about 50 ms late [guess], `skip()` it so playback catches up.
7. `isReady` returns Media3's own value once the first frame is shown.
8. Tag every frame with a flush number. Discard frames from before a seek.

**Output size:** `SurfaceHolder.setFixedSize` to the video size, capped at the screen size. Otherwise the final pass runs at full 1440p on some phones. Reset with `setSizeFromLayout` for the stock path.

## 4. Pacing

- **Clock:** (media time, system time) pairs from `render()`, smoothed by a slow filter. Re-anchor on seek, speed change or an error above 40 ms [guess].
- **Vsync:** `postVsyncCallback` on API 33+. On API 29-32, use the frame callback **minus `Display.getAppVsyncOffsetNanos()`**. Without that correction, timestamps can be off by part of a refresh ([Display docs](https://developer.android.com/reference/android/view/Display)).
- **Targeting:** aim 2 refreshes ahead and stamp each buffer half a refresh early. Skip an in-between frame that is predicted to miss. Real frames take priority.
- **Locked mode:** used when screen rate / video rate is within 0.5% of a whole number. Phases come from a counter (0, 1/2). When drift reaches half a step, glide over 1 s.
- **Free mode:** used for 24/25 fps on 60 Hz and for variable frame rate. Compute the phase from real timestamps at every refresh.
- **Rate request:** ask for the *output* rate (60/90/120), never 30, and only when the state changes. Do this on our path only. Leave ExoPlayer's own strategy at its default, because the setting applies to both renderers. The **measured** rate is the truth.

## 5. Interpolation settings

**Per source pair**
1. Copy the frame to RGBA8. Make R8 luma and a 5-level pyramid (1/1 to 1/16) with fragment passes. R8 is not a legal compute-image format in core GLES 3.1.
2. `search.comp`:
   - Block 8, window 16 (12 on the coarsest level). The middle counts three times as much as the rim, except on the finest level.
   - Coarsest level: 0, 1, 2, 4 ... 12 texels each way (±192 px at 1080p), then refine by 1 and 1/2. A vector must beat "no motion" by 7.5% per texel.
   - Finer levels: 9 parent-neighbour vectors plus zero, and the 4 nearest from before the median at an extra cost. Then a diamond at 1 and 1/2, plus 1/4 at the finest level.
   - Smoothness 0.0025 on 0-1 luma, capped at 4 texels.
   - Videos up to 960x540 pixels are searched one level finer.
3. 3x3 vector median at every level. The centre counts twice.
4. Verdict (normal / cut) in a tiny texture the warp reads directly.

**Per output frame**
- Sample A at `x - t*v` and B at `x + (1-t)*v`, weighted (1-t) and t.
- One motion field serves every phase.
- At t = 0, draw the real frame untouched.
- As block error rises from 16 to 32 grey levels, fade softly to a plain blend.
- No hard occlusion mask in v1.

**Measured quality [ran]:** PSNR in dB, luma, 11 held-out frames per clip, gaps about twice as long as real 30 fps.

| Tier | crowd | old_town | riverbed | tractor | Search reads per pair |
|---|---|---|---|---|---|
| Plain blend [earlier] | 19.32 | 26.65 | 20.64 | 22.98 | - |
| **Quality**: half-res, 64 samples, overlapped warp | 23.35 | 36.31 | 21.28 | 29.13 | ~39M |
| **Balanced** (default): half-res, 16 samples, simple warp | 23.05 | 36.29 | 21.05 | 29.11 | ~10M |
| **Light**: quarter-res, 16 samples, simple warp | 22.55 | 35.78 | 21.06 | 28.77 | ~3M |

- Turbulent water gains nothing over blending. Do not promise it.
- These are the numbers since M4 (section 12). The first search was up to 0.4 dB lower and lost small moving objects.

**Fallback ladders.** Totals are approximate reads per 33 ms, and each step down costs less.
- Target 60: Quality (~71M) → **Balanced (~23M, start here)** → Light (~17M) → real frames only (~5M)
- Match screen: 120 Balanced (~36M) → 90 Balanced (~29M) → 60 Balanced → 60 Light → real frames only

**Governor [guess]**
- *Down:* more than 2% late frames in 2 s, GPU time above 80% of budget, or moderate heat. Severe heat goes straight to real frames.
- *Up:* after 10 clean seconds at under 60% of budget. After a step down, wait 30 s and double the wait after each failure.
- Battery saver caps output at 60.
- GPU timing uses `EXT_disjoint_timer_query` through the Java GLES30 calls, with a fence-based estimate where it is missing.

**Scene cut:** more than 25% of blocks badly matched (error above 12/255) AND regional histogram distance above 0.30. What is black in both pictures does not count.
- The first limits (75% and 0.18) came from too few clips. They caught only 17 of 71 cuts in real footage, and 0 of 31 in a clip with black bars (section 12, M4).
- On a cut, hold the nearest real frame.

**Special cases**

| Case | Behaviour |
|---|---|
| Seek | Flush, show the first real frame at once, resume when a pair exists |
| Pause | Settle on the nearest real frame |
| Speed | Interpolate only if screen rate / (video rate x speed) is above 1.2 |
| Timestamp gap over 100 ms | Hold the frame |
| Rotated clip | Use the SurfaceTexture transform; the decoder applies the rotation [src] |
| Engine error | Reopen at the same position on stock and say why |
| 24 fps stored in a 30 fps file | After v1 |

## 6. Files and versions

```
gradlew, gradle/libs.versions.toml, .github/workflows/ci.yml
:core    (pure Kotlin)  VsyncPlanner ClockFilter Cadence QualityGovernor SceneCutRule
:engine  (pure Kotlin + shaders)  Gles MotionPipeline FrameRing
         shaders/ import.frag pyramid.frag search.comp median.comp verdict.comp warp.frag
         src/test: same code on headless desktop GL
:app     video/  SmoothRenderersFactory SmoothRenderer SmoothSink GlThread PresentFeedback
         cpp/    present_feedback.c
         player/ PlayerActivity CompareOverlay StatsOverlay StatsLog
         home/   HomeActivity RecentStore Settings
         probe/  ProbeActivity
tools/   make-clips.sh check-apk.sh emulator-smoke.sh
```

| Item | Version |
|---|---|
| Gradle wrapper / AGP / JDK | 9.9.4 / 9.5.3 / 21 |
| Kotlin and Compose plugin | 2.5.0 |
| Media3 exoplayer, ui, session | 1.11.2, pinned |
| Compose BOM / activity-compose | 2026.12.00 / 1.13.1 |
| compileSdk / targetSdk / minSdk | 37.2 / 36 / 29 |
| NDK / CMake | 29.0.14206865 / 3.31.6 |
| ABIs | arm64-v8a; x86_64 for emulator tests |
| LWJGL (tests only) | 3.4.3 |

- The release build above used this set, without Compose and LWJGL.
- Desktop tests run the shipping Kotlin through LWJGL. So far LWJGL has compiled the shaders but not run them. If that fails, use the C test harness, which works.
- CI must cache dependencies and retry on HTTP 429.

**v1 screens**
- *Home:* Photo Picker and file picker, "Open with", recent list with resume. No storage permission.
- *Player:* standard controls, double-tap skip, rotate, fit/fill, picture-in-picture, embedded and external subtitles.
- *Smoothing:* Off / 60 / Match screen (experimental), a status chip with the reason, hold-to-compare, split view, and a stats overlay with file export.
- *Media session:* included, for headset buttons.

**Later:** library, background audio, HDR or 4K smoothing, brightness/volume gestures, streaming, casting.

## 7. Milestones

| # | Build | Acceptance check here | Only a phone can prove |
|---|---|---|---|
| **M1** | Project, CI, **probe APK**: runs all three tiers on built-in 1080p frames, cold and sustained; tests 60/90/120; reports GPU features, swap blocking and present-time support; exports a text report | Debug and release build; 16 KB check; the emulator **runs** (not just compiles) the shaders and matches desktop output within tolerance | **Go/no-go:** tier cost, heat, granted refresh rate |
| M2 | Player, both renderers, sink showing real frames only | Emulator script: 20 seeks, pause, speed, track off/on, rotate, surface loss, clip switching, end of file, injected GL failure, 60 fps MKV, HDR MKV, 90° clip. No crash or hang | MediaTek seeking, colour match with stock |
| M3 | Pacing core | Fake-clock tests: 23.976/24/25/29.97/30/variable on 59.94/60/90/120 with jitter. In locked mode no repeats and sync within half a step | Real vsync and audio-clock steadiness |
| M4 | Interpolation at 60 inside the player. **First APK to watch** | PSNR within 0.2 dB of section 5; all test cuts caught, none inside clips; real frames byte-identical | Does it look smoother? Halos? 20 minutes of heat |
| M5 | Governor, status chip, compare, stats, full v1 screens | Simulated overload and heat traces step correctly without bouncing; screenshots of each state | Battery and feel |
| M6 | 90/120, polish, signed release | Release APK passes the M2 script | Whether 90/120 is granted and sustained |

M1's probe can go to the phone while M2 and M3 proceed.

**v1 passes on the user's phone when** a 20-minute 1080p30 clip at 60 shows under 1% late frames, there is no sync complaint, and "Off" looks like normal playback. Late frames come from the in-app present-time log. If the phone does not support it, the log says "estimated".

## 8. Cannot be verified without a phone
- GPU time, heat and battery use.
- Whether 90/120 Hz is granted during video.
- Real smoothness, halos and flicker between sharp real frames and softer in-between frames.
- Adreno, Mali and Xclipse driver behaviour.
- MediaTek decoder flushing.
- Colour match with stock playback.

The emulator dropped 80-90% of frames, so it can never judge smoothness.

## 9. Risks

| Risk | Response |
|---|---|
| GPU too slow or hot | Probe first; cheap default; real-frames-only floor |
| Phone refuses 90/120 | Promise 60; show the measured rate |
| Artefacts on hands, thin objects, repeating patterns | Soft fallback, compare view, more real clips; PSNR misses these |
| Buffer swap blocks the GL thread | Measured in the probe; queue 1 frame ahead if needed |
| `VideoSink` is marked unstable | Exact pin, one adapter file, rerun the M2 script on every upgrade |
| Provenance and patents | Own shaders only; nothing copied from SVPflow, smoothmotion-android, MVTools or ffmpeg. Patents not reviewed |

## 10. Decisions made

| Question | Answer |
|---|---|
| Phone | Samsung Galaxy Z Fold 8: Snapdragon 8 Elite Gen 5, Adreno 840, 120 Hz, Android 17. It is very fast but reviewers measured strong slowdown when hot, so long runs matter more than peak speed |
| Personal or Google Play | Personal use first, Google Play later |
| Smoothing by default | On |
| App name | FreeSmoothVideo, `com.freesmoothvideo.app` |

## 11. Defects found

**Both designs**
1. Routing trusts `Format.frameRate`, which MKV files leave unset.
2. Their fallback ladders include a step "down" that **costs more**. Design 1: 90 Lite (~36M) → 60 Full (~72M). Design 2: 120 Balanced (~34M) → 60 Quality (~79M).
3. No rule for input frames that arrive already late.
4. The API 29-32 path ignores the Choreographer offset.
5. The governor relies on GPU timers with no fallback if a driver lacks them.
6. Phone GPU cost, the largest risk, is measured only at M4.

**Design 1**
1. Live Off/On depends on `onRendererCapabilitiesChanged` but omits the track-selector option that makes it work.
2. The compute warp cannot draw to the window; the extra pass is not counted.
3. No output size set, so high-resolution screens cost more.
4. Acceptance relies on `adb`, which is unrealistic for a user.
5. One decoder frame in flight limits catch-up and fast playback.
6. The buffering flips were blamed on `isReady`; the log points to audio starvation.

**Design 2**
1. "Smooth sync" drains the audio pipeline and does not work with passthrough or float audio.
2. Setting ExoPlayer's frame-rate strategy to OFF also removes the stock path's rate request.
3. A full C++ engine for one missing binding is more code and risk than needed.
4. Splitting motion search across refreshes is premature. Add it only if the probe shows a need.
5. Its Quality tier uses the full 3x3 refinement; the diamond gives the same quality for about a third less.
6. Too many v1 gestures.

## 12. Progress and changes

**M1**
- The fade to a plain blend starts at block error 24 and ends at 48 grey levels, not 16 and 32. The planned values cost 0.5 dB on the crowd clip. With the new ones every clip is within 0.1 dB of section 5.
- The scene-cut histogram is taken from the 1/8 size brightness image instead of every fourth pixel. In the real clips it stays at or below 0.074.
- The speed test draws its own moving test picture, so no third-party footage ships with the app. The real clips are only used in an optional test (`tools/make-clips.sh`).
- The repository is public, so no signing key is stored in it.
- The long run covers Balanced only. Quality and Light are measured cold.
- Pictures the system drops never get a present time. They are counted through the gap they leave, and M3's governor must do the same.
- A window-level refresh-rate request overrides the one of the surface inside it, so only one may be active at a time.

**M2**
- With a custom sink Media3 reports neither the video size nor a size change halfway. `SmoothRenderer` does both.
- Decoded pictures carry a unique stamp instead of being matched by order, so a picture from before a seek can never be taken for a new one.
- After a graphics failure the sink must let go of the window at once. Otherwise the normal renderer cannot use it.
- Any error in the smoothing renderer, not only a graphics one, is tried again on the normal path.
- No refresh rate is requested yet. That comes with the pacing in M3.
- The screens are basic: gallery, files, "Open with", standard controls, a status line. The rest of the v1 screens stays in M5.
- 10-bit SDR video also takes the normal path.
- The emulator converts HD colours with the SD formula on both paths (red 255 becomes 232), and its normal path also gets grey wrong (128 becomes 139). So the colour match can only be judged on a phone.
- The player test runs in CI, which has hardware acceleration. A local emulator without it is too slow for the full list.
- To look at on the phone: if its decoder pads the picture (1088 rows for 1080), Android may cut off a row or two and stretch the rest a little. Media3 corrects that in its own GPU path, and `FrameRing` should too if the phone shows it.
- The emulator's own video decoder does not announce a size change, so that one test uses Android's software decoder.

**M3**
- The timing design was chosen from simulations of several candidates. It has four parts: the even spacing behind noisy refresh and frame times (`EvenGrid`), a steady clock behind the player's position reports (`SteadyClock`), one evenly moving playhead (`Pacer`), and the refresh rate we ask for (`ScreenRates`, `RateWish`).
- In locked mode the playhead stops at even places between two frames. When it is off it glides there instead of jumping: one place takes about a second.
- We ask for the lowest rate from 59 Hz up that every frame fits evenly, otherwise for the highest up to 120. So 30 fps gets 60 Hz and 24 fps gets 120 Hz. A change of mind waits 2 s before going up and 30 s before going down, because every switch can cost a picture.
- The rate is requested on the surface, only on Android 11 and later, and only if the switch is seamless. Media3's idle normal renderer resets each new surface first, so we ask from `SmoothSink.render()`. The wish ends after 2 s of pause, at the end, and before the surface goes to another owner.
- Measured refresh times are used, not the rate the system states. The two differ a little, and the system can call us less often than the screen refreshes.
- The player still shows real frames only. The place between two frames is already worked out for M4.
- The player has a "Timing report" button: refresh rate, missed refreshes, how long each picture stayed, picture against sound, and the clock's start. It holds nothing about the video's name or the owner.
- To look at on the phone: whether 120 Hz is granted, how evenly present times come, and how the position moves in the first second, with the speaker and with Bluetooth. The simulations assume values for these.
- With an error of 5 ms on every single position report the clock would be up to 4 ms off. The report shows whether phones do that.

**M4**
- The ring's slots are frames of the interpolation pipeline. The motion for the next picture is found right after a picture has been sent, so one refresh rarely has to do both. A simulation of the player showed that this covers 99 % of the frame pairs at normal speed.
- A pause settles on the next real frame. The one before it would be a visible step back. The same happens when the sound gets stuck without a pause.
- `SmoothingRule` decides when to compute pictures: frame rate up to 49 (many 48 fps files state a little more), at most 49 frame pairs per second, and at least 1.22 pictures per frame. It stops after 2 s without room for them and then waits 10 s, 20 s and so on before trying again, so a phone that is too slow does not switch back and forth. Only right after a start it tries again after half a second, because the screen's rate may have been measured badly while shaders were compiling.
- On a 90 Hz screen the output is 90 pictures per second, because 60 does not divide it.
- The shaders are compiled one by one while the decoder starts, followed by one picture nobody sees. Smoothing begins after that.
- The tier is fixed to Balanced. Choosing it by speed and heat is M5's governor.
- The switch for smoothing sits in the player instead of a settings screen. Off still uses our own path, with real frames only.
- GPU timers run for one frame per second, and never on Mali GPUs, where older drivers can crash. Every phone that supports present times also tells when the GPU had finished a picture; the report shows how much time that left. The governor should build on this.
- An analysis can overwrite the motion field that an earlier draw still reads, so it starts with a barrier.
- Scene cuts were checked on public test clips with 71 cuts marked by eye. A missed cut shows a torn mix of both scenes. The first limits caught 17 of them, the new ones all 71. Of 500 random shot pairs at 640x360, 97 % are caught (60 % before), 99 % with wide-screen bars (5 % before) and 88 % when dimmed to 30 % brightness (11 % before). The price is a few moments without smoothing: 2 of 1957 frame pairs in a film, more in fireworks, strobe light and flashes.
- The first search did not see a small object that moves in front of a still background: on the coarsest level the background outvoted it, and the median erased the rest. The picture was then only a blend. Three repairs were compared on moving boxes, real pictures, pans, credits, fences, noise and cuts. With the chosen one, an object of 120 px at 1080p gains 6 dB or more, and no real 1080p clip lost more than 0.05 dB.
  - Price: the search reads about 20 % more at 1080p, and about 4.5 times as much for small videos, which is then like 1080p.
  - Still weak: fences and other repeating patterns that move, text that scrolls over a still picture, small objects with a repeating texture, and very fast pans in dark scenes (worse than before, but still 8 dB better than blending).
- To look at on the phone: whether it looks smoother, halos around moving things, flicker, pictures per refresh, spare GPU time, and heat after 20 minutes. The timing report has a line for every minute.
