# Paused video frame stepping

`AndroidPlayer.stepForward()` advances one decoded output video frame and stays paused.
It requires a prepared, seekable, non-live video and an attached output. Audio-only and
live sources are rejected. There is no fixed-time seek, frame-rate assumption, pixel callback,
new clock, decoder restart or fallback to software decoding.

`Accepted` means admitted to the bounded mailbox. `state.frameStep` distinguishes IDLE,
STEPPING, COMPLETE and END_OF_MEDIA. `framePositionNs` is the actual sink sample's media
time: its PTS converted through its own segment. Raw MP4 PTS can be rebased by edit lists
and B-frame timestamps, so it must not be reported directly as the playhead. This is a sink
preroll acknowledgment, not a measurement of physical screen scanout.

Only one request may be in progress. Play, seek, speed, loop reconfiguration and another
step are rejected while stepping; stop, load, real Surface replacement and release cancel
the operation. A source generation plus the native step event sequence isolate late results.
The control loop checks completion every 20ms only while an operation is active. After
3 seconds without a completed preroll, the pipeline fails explicitly and releases resources;
there is no automatic retry or invented successful frame.

The native `frame_step.h/.cpp` sends `STEP(BUFFERS,1,1.0,true,false)` through playbin.
playsink routes it to video and translates the completed duration into an audio TIME step.
It skips the corresponding audio while PAUSED. STEP's flush flag skips stepped content;
it does not send a pipeline FLUSH seek. Completion requires both the matching video
STEP_DONE and a settled PAUSED state with a new last-sample. A video EOS step retains
the last visible picture and marks END_OF_MEDIA; subsequent stepping is disabled and Play
seeks to zero. Existing whole-video/A–B segments continue across boundaries while paused.

The page owns the Next frame buttons and localized labels; native owns completion, frame
time and the retained loop. Normal/fullscreen UI shares this state and the original Surface.

## Verification

Explicitly authorized checks:

```powershell
.\gradlew.bat :android:testDebugUnitTest :android:assembleDebug --no-build-cache --console=plain
python -X utf8 -u tools/run_native_rate_test.py --headless --steps-only --device DEVICE --ndk NDK_PATH
python -X utf8 -u tools/run_native_rate_test.py --headless --sdk-steps-only --device DEVICE --ndk NDK_PATH
```

The first native mode compares every prerolled frame with FFprobe's 40-frame H.264 VFR
fixture containing B frames, verifies no audio device writes, EOF/replay and paused loop
wraps at 2×. It uses silent capture sinks and software fixture decoders, not a real screen.
The second exercises the production JNI session with hardware-only decoding, its GPU
shader chain and an invisible ImageReader output. Readback is confined to this test to
detect blank output; production keeps textures on the GPU. Neither mode installs or drives
the business app. Keep the device awake; the runner does not alter power/system log settings.

2026-11-03: decoded-frame mode passed all 39 next-frame comparisons, final-frame handling,
EOF replay, two A–B and two whole-video wraps, paused audio-write checks and 2× resume.
The first fixture run caught an incorrect test sink ownership; a subsequent run exposed the
raw PTS/media-time distinction. Both were corrected before the passing run. JVM status
tests separately cover cancellation, terminal states and stale completions. Production JNI/GPU,
build results and user screen/AAudio listening acceptance must be recorded separately.

Production JNI/GPU mode subsequently passed all 39 VFR/B-frame steps against FFprobe,
retained EOF/replay, two A–B and two whole-video wraps while paused at 2×, and release.
The output used the hardware AVC decoder, the actual shader chain and ImageReader;
no intervening blank output was observed in the captured step/loop frames. This does not
replace SurfaceView/UI or audible output acceptance. The isolated host needed a live
Android main Looper for texture callbacks, and a 320×240 Main/Level 3.1 hardware fixture.
The earlier 128×96 High/Level 1 fixture did not produce a picture in this hardware-only
configuration, even after adding the Looper; it is retained as an uncovered compatibility
case, not counted as a successful hardware test. Software VFR coverage uses that fixture.

The full continuous-loop regression also passed in `build/frame-step-loop-regression.log`
(run `a304d9f4aae9478083fbc22a4ef42046`), covering real file descriptors, repeated whole-video
and A–B loops, mute/unmute, speed changes, pause/seek/disable, natural EOS and release.
Real playbin queues recovered about 440.37Hz in the first window 350ms after 2×→1× at
both base rates, without continuation FLUSH or invalid timeline values. Measured short
quiet gaps were about 98–106ms, so this is not a claim of gapless audible playback.
The device was Awake before and after the run; earlier sleep-affected failures remain
historical evidence. Business SurfaceView interaction and speaker listening remain pending.
