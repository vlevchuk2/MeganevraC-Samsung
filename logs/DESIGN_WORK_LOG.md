# Meganevra — Design Justifications & Engineering Work Log

**Repository:** `vlevchuk2/Meganevra` (`com.meganevra.dragonfly`)  
**Target Hardware Baseline:** Samsung `SM-A336B`, Android 16 (SDK 35), ARM `Mali-G68` (8 cores), `88.46 FPS` (`p95: 11.3 ms`)  
**Current Version:** `v2.3.0` (`versionCode = 7`)

---

## 1. 3D FOV Geometry & Gimbal-Lock-Free 360° Orbit (`v2.1.1`)
- **Decision:** Rotate the Three.js `SphereGeometry` shell (`rotation.y = Math.PI / 2`) and replace pole-clamped spherical orbit (`phi`/`theta`) with quaternion-based 360° orbit (`camQuat`) + two-finger pinch zoom (`touch-action: none`) + `4. Ззаду` rear projection.
- **Justification:** Three.js `SphereGeometry` places its UV seam/start angle along `-X` by default, which previously created a false front dead zone in the dragonfly FOV visualization. Quaternion orbit eliminates gimbal lock at the dorsal zenith (`+90°`) and ventral nadir (`-90°`), matching real *Anisoptera* spherical awareness.

## 2. Unobstructed Camera HUD & Continuous 360° Video-Sweep (`v2.2.0`)
- **Decision:** Collapse camera telemetry into a single-row top strip (`#premium-top-strip`) with a toggleable `Фільтри` drawer, add `BINO ~40°` and `DORSAL FOVEA Δφ 0.24° (<520nm)` optical reticles, and integrate continuous video-sweep frames (`integrateVideoFrameToPano`) with `AndroidBridge.savePngBase64`.
- **Justification:** On `384×854` mobile viewports, multi-card overlays obscured the live camera feed. Continuous yaw/pitch integration avoids discrete-photo gaps and produces a seamless equirectangular panorama exportable directly to `Downloads/MeganevraLogs/`.

## 3. Panorama Stitching, Local Attention Transformer & Bio-Optics (`v2.2.1`)
- **Gallery Photo Import (`WebChromeClient.onShowFileChooser`):** Supports both horizontal (`360°`) and vertical (`ground → sky`) panoramas from the device gallery.
- **Cross-Correlation Alignment & Exposure Gain (`registerOverlapAndGain`):**
  - **Decision:** Search horizontal shifts `[-5..+5]` px via Sum of Absolute Differences (SAD) against accumulated panorama pixels, clamp exposure gain to `0.75–1.35×`, and blend with a `cos^2.5` center-weighted two-band feathering curve.
  - **Justification:** Hand-held phone sweeps suffer from gyroscope drift and auto-exposure jumps between bright snow/sky and shaded walls; SAD alignment + gain normalization removes ghosting and brightness steps offline.
- **3×3 Local-Window Spatial Attention Transformer (`localPatchAttentionRefine`):**
  - **Decision:** Partition the panorama into `8×8` pixel patches `[R_mean, G_mean, B_mean, EdgeEnergy]` and run a 3×3 neighborhood $Q K^T$ attention pass with edge-adaptive temperature (`0.15` for high-detail edges, `0.45` for smooth regions).
  - **Justification:** Inspired by window-attention efficiency in mobile vision transformers (`VueBuds`, arXiv `2603.29095v1`), smooth sky/snow seams are harmonized without blurring sharp architectural or foliage edges, running 100% in-browser with zero cloud inference.
- **Reinhard Highlight Compression:**
  - **Decision:** Apply `(n / (1 + n * 0.45)) * 1.38 * 255` luminance roll-off before spectral filtering.
  - **Justification:** Prevents white clipping on bright winter snow and overcast sky so dorsal contrast remains preserved.
- **Staggered Hexagonal Ommatidia:**
  - **Decision:** Sample with anisotropic hexagonal cells (`3×3` in the dorsal acute fovea `0.24–0.3°`, `4×4` in the dorsal zone, `8×7` in the ventral zone `1.5–2°`) and mask the `~32°` rear blind sector (`blindStart`).
  - **Justification:** Accurately reflects the regional acuity gradient of *Anisoptera* compound eyes.
- **GBU False-Color Spectral Mapping (`Green → Red, Blue → Green, UV-proxy → Blue`):**
  - **Decision:** Map dorsal pixels (`<520 nm`) to a high-contrast blue/UV sky-background channel (`uvProxy`), and map ventral pixels using `R ← Green (g * 0.92 + r * 0.18)`, `G ← Blue (g * 0.58 + b * 0.52)`, `B ← UV-proxy (b * 1.05)`.
  - **Justification:** Dragonflies have peak photoreceptor sensitivity in **Green (`~518–550 nm`)**, **Blue (`~420–460 nm`)**, and **UV (`~350–380 nm`)**, with minimal sensitivity to long-wavelength red (`>620 nm`). Because human RGB displays cannot emit UV, shifting the spectrum up by one channel (`GBU → RGB`) makes short-wave UV contrast visible while attenuating human red. Standard smartphone cameras include a physical UV/IR-cut filter, so short-wave blue (`b` and `b - r` contrast) serves as a physically grounded **UV-proxy**.

## 4. 100% Offline Hardening, Silicon Profiling, LGMD & Debug Export (`v2.3.0`)
- **LGMD Looming Collision Detector (arXiv `2501.02982v1`):**
  - **Decision:** Compute frame-to-frame motion-blob expansion (`cellHits[i] - prevCellHits[i]`) alongside `STMD ~200 Hz` lateral target tracking and render red `LGMD LOOM` warning reticles.
  - **Justification:** Complementary to STMD small-target tracking, Lobula Giant Movement Detectors (LGMDs) detect rapidly expanding approaching obstacles using minimal compute.
- **Modular Silicon & Thermal Guard (`HardwareSiliconProfiler.kt`, `local-ai-mobile` Apache-2.0 + `Atom` arXiv `2512.17108v1`):**
  - **Decision:** Profile `Build.SOC_MODEL`, CPU cores, `ActivityManager.MemoryInfo`, and `PowerManager.getCurrentThermalStatus()` (`THERMAL_STATUS_SEVERE` throttle flag), enable `setSustainedPerformanceMode(true)` + `FLAG_KEEP_SCREEN_ON`, and produce ~300-char distilled telemetry summaries.
  - **Justification:** Prevents silent thermal throttling during sustained WebGL2 + camera + stitching workloads while keeping telemetry lightweight.
- **Security Hardening & Box Assist Offline Voice (`OfflineSecurityPolicy.kt` & `OfflineAssistSpeaker.kt`, `jegly/Box` Apache-2.0):**
  - **Decision:** Enforce `filterTouchesWhenObscured = true`, `View.ACCESSIBILITY_DATA_SENSITIVE_YES`, optional `FLAG_SECURE`, **Hard Offline Mode** (blocks `uploadToGitHub` network calls), `sanitizePromptOrText`, an append-only `SecurityAuditLog`, and offline `TextToSpeech` (`KEY_FEATURE_NETWORK_SYNTHESIS = "false"`) triggered by live LGMD alerts or physical `KEYCODE_VOLUME_DOWN`.
  - **Justification:** Guarantees tap-jacking resistance, strict offline operation when requested, and hands-free spoken obstacle/telemetry feedback.
- **Unified Debug Logging & Export:**
  - **Decision:** Maintain a 500-entry chronological `debug_trace` across Kotlin and JS (`MainActivity`, `OfflineSecurityPolicy`, `HardwareSiliconProfiler`, `OfflineAssistSpeaker`, `LGMD_Detector`, `FOV_SiliconPoll`) and export complete JSON bundles (`meganevra_v230_debug_<ts>.json`) via **Debug Лог**, **Debug Експорт**, and **Експорт Debug JSON**.
  - **Justification:** Enables end-to-end verification of every security, thermal, TTS, and vision-pipeline event directly from `Downloads/MeganevraLogs/`.

## 5. Mobile & Landscape Interface Positioning Fix (`v2.3.1`)
- **Issue Identified from Device Screenshots (`SM-A336B`):** The static pre-built `tailwind.css` subset lacked `bg-amber-500`, `bg-rose-500`, `top-2`, `top-12`, `bottom-2`, and `z-20`. As a result, `360° Пано` rendered as dark text on a dark background, and `#premium-top-strip`, `#premium-hud-panel`, and `#live-fov-legend` collapsed into the center of the flex viewport and overlapped in both portrait and landscape orientations.
- **Decision:** Replace all missing utility classes on interactive buttons and overlay strips (`#btn-pano-mode`, `#btn-pano-rec`, `#btn-export-debug`, `#premium-top-strip`, `#premium-hud-panel`, `#pano-capture-bar`, `#live-fov-legend`) with explicit inline CSS (`#f59e0b` amber, `#e11d48` rose, pinned `top`/`bottom`/`z-index` offsets, and `max-height: calc(100% - 96px)` scrollable filter drawer).
- **Justification:** Guarantees high-contrast button visibility and zero HUD overlap across portrait and landscape phone orientations without depending on Tailwind CSS purge coverage.

## 6. High-Resolution Crisp Panorama Pipeline (`v2.3.2`)
- **Issue:** At `720 × 240` (`2 px/deg`), `Огляд (свайп)` cropped a `201 × 240` window and upscaled it ~5× with bilinear smoothing (`imageSmoothingEnabled = true`), producing soft edges alongside 1D-only overlap alignment.
- **Decision:** Upgraded `PANO_W × PANO_H` to **`1440 × 480`** (`4×` pixel area), added 2D horizontal (`[-8..+8]` px) + vertical (`[-4..+4]` px) SAD alignment in `registerOverlapAndGain`, tightened `localPatchAttentionRefine` (`12×12` patches, `0.22` blend factor), refined hexagonal ommatidia cells (`4×4` fovea, `6×6` dorsal, `10×9` ventral), and disabled bilinear smoothing (`panoOutCtx.imageSmoothingEnabled = false`) in the panorama viewer.
- **Justification:** Preserves sharp compound-eye facets and eliminates hand-shake blur during both 360° video sweeps and gallery panorama conversions while keeping accumulation buffers (~2.7 MB each) fast on ARM `Mali-G68`.

## 7. Fast-Shutter Raw Sweep & Deferred Insect-Vision Processing (`v2.3.3`)
- **Decision:** Added the **`Швидкий затвор (сирі кадри → зір бабки після зшивки)`** option (`#chk-fast-shutter`, enabled by default) in `#pano-capture-bar`. When active during 360° recording, the camera requests high-frame-rate / short-exposure constraints (`frameRate: 60`, `exposureTime: 100` where supported), skips live insect-vision shaders and per-frame stitching, and buffers sharp raw RGB keyframes (`rawSweepFrames`, spaced by `>= 3°` yaw). Tapping **`Конвертувати`** then runs 2D SAD alignment (`integrateVideoFrameToPano`), `localPatchAttentionRefine`, and `convertPanoramaToDragonflyVision()` in a single offline pass.
- **Justification:** Running heavy pixel-level UV/ommatidia shaders and 2D SAD stitching mid-sweep drops frame rate and causes motion blur during fast camera pans. Deferring assembly and bio-optical conversion until after capture preserves sharp raw keyframes and full sensor responsiveness.

## 8. Snow/Indoor Panorama Quality, Collapsible HUD Tile, Auto B&W Capture & Trainable Voice Control (`v2.3.4`)
- **Dorsal Sigmoid Contrast & Gap-Free 640×400 Fast Shutter:** Replaced the discontinuous `skyLum < 92 ? 0.22 : 1.18` threshold with a smooth sigmoid (`0.55 + 0.65 / (1 + exp(-(skyLum - 92) / 24))`) to eliminate black posterization (`25850.png`). Upgraded fast-shutter raw keyframe capture from `240×150` to `640×400` (`240` max frames, `32°` half-span, proportional preview strip) and added `fillPanoGaps()` column interpolation before conversion.
- **Compact Collapsible HUD Tile:** Reduced `#premium-top-strip` font/padding and added a `—` collapse button turning it into a translucent `#premium-top-tile` pill (`rgba(15,23,42,0.48)` + blur); shifted `#premium-hud-panel` to `top: 64px` so it never overlaps telemetry.
- **Auto B&W Photo on LGMD/STMD:** Added `#chk-auto-bw` in the new **Налаштування** drawer (`#settings-panel`), silently saving `640×400` grayscale PNGs (`AndroidBridge.saveBwPngSilent`) to `Downloads/MeganevraLogs/` with a 3.5s cooldown.
- **Offline Voice Control & 3-Sample Keyword Training (`OfflineVoiceCommander.kt`):** Added `RECORD_AUDIO` + offline `SpeechRecognizer` (`EXTRA_PREFER_OFFLINE = true`) supporting built-in commands (`фото`/`знімок`, `пано`, `старт`, `стоп`, `конвертуй`) and 3-sample voice keyword training (`Тренувати голос (3×)`) for custom B&W photo triggers.

## 9. Operator Voice Training Mode & Command Button Highlighting (`v2.3.5`)
- **Operator Training Wizard (`Навчання оператора (6 кроків)`):** Added a 6-step guided voice calibration mode (`keyword`, `pano`, `start`, `stop`, `convert`, `photo`) with spoken TTS instructions (`OfflineAssistSpeaker`), progress bar (`#operator-train-bar`), and local persistence of custom command aliases (`meganevra_op_aliases`) alongside the 3-sample keyword trainer.
- **Command Processing Button Highlighting (`.cmd-active-glow`):** Added `flashCommandButton(btnId, durationMs)` to highlight target UI buttons (`#btn-pano-mode`, `#btn-pano-rec`, `#btn-pano-convert`, `#btn-bw-snap`, `#btn-settings-toggle`, `#btn-train-keyword`, `#btn-operator-train`) with a high-contrast cyan/amber glow during voice command execution, operator training prompts, and async processing.

## 10. v2.3.6 — Native C Core (`dragonfly_core.c`), Full IMU Stream & Biological Ego-Motion Cancellation
- **Problem Diagnosed (Field Tests `25864`–`25903`):**
  1. `LGMD • S:4 L:2` fired continuously every `3.5s` during normal walking in empty indoor corridors (`25873`–`25877`) and past snow-covered fences (`25884`–`25903`) because forward/rotational ego-motion and high-contrast periodic textures triggered global pixel differences.
  2. Converted snow panorama (`25894.png`) stretched the camera's `~65°` vertical FOV across the full `180°` equirectangular height (`PANO_H = 480`).
  3. `#inp-voice-keyword` rendered white text on a default white input background (`25866.png`) because `bg-slate-900` was missing from `tailwind.css`.
- **Biological Dragonfly Solution & Native C Kernel (`app/src/main/cpp/dragonfly_core.c`):**
  - Ported the hot IMU fusion and STMD/LGMD/LPTC decision kernel from HTML/JS to `-O3 -ffast-math` C11 (`libdragonfly_core.so` via CMake/NDK JNI for `arm64-v8a` and `armeabi-v7a`).
  - **Full Android IMU Stream (`MainActivity.kt` → `dragonfly_core.c`):** Registered `TYPE_GYROSCOPE`, `TYPE_MAGNETIC_FIELD`, `TYPE_LINEAR_ACCELERATION` (with `TYPE_ACCELEROMETER` fallback), and `TYPE_ROTATION_VECTOR` at `SENSOR_DELAY_GAME`, computing rotation matrix Euler angles (`yaw`, `pitch`, `roll`) and magnitudes (`gyroMag`, `accMag`, `magNorm`) directly in C.
  - **LPTC Wide-Field Subtraction & FFI Ego-Motion Gate:** Computes the 55th-percentile global motion baseline across the `12×8` grid and activates `FFI:HOLD` when `gyroMag > 0.35 rad/s`, `accMag > 1.35 m/s²`, `activeFrac > 0.36`, or `globalBaseline >= 5`.
  - **STMD Center-Surround Lateral Inhibition & 2-Frame LGMD Confirmation:** Penalizes wide-field textures (`>= 3` active 4-neighbors → `0.45×`) and requires higher localized net expansion + 2 consecutive frames under `FFI:HOLD`.
  - **Panorama & UI Fixes:** Mapped `vFOV = 66°` around `pitchDeg` with vertical cosine feathering in `integrateVideoFrameToPano`, extended `fillPanoGaps` to fill top/bottom margins, and applied explicit dark inline styling to `#inp-voice-keyword`.

## 11. v2.3.7 — Native `NativeHwTestLogger.kt`, Security Hardening & Copilot Diff Audit
- **Native Hardware Test & Telemetry Logger (`NativeHwTestLogger.kt`):**
  - Replaced `dragonfly_hw_test_logger.html` (`20 KB`) with a 100% native Android `ScrollView` + `Choreographer` 5-second FPS benchmark reading live `dragonfly_core.c` IMU telemetry, `CameraManager` hardware capabilities, and `HardwareSiliconProfiler` directly without WebView or `AndroidBridge`.
  - Removed `app/src/main/assets/dragonfly_hw_test_logger.html` while keeping `dragonfly_fov_3d.html` intact for staged migration.
- **Selective Merge of Security & Thread-Safety Fixes:**
  - Added `pthread_mutex_t` locking + `nativeResetMotionGrid()` in `dragonfly_core.c` while **retaining** `imuMotionHigh` (`gyroMag > 0.35 || accMag > 1.35`) in `ffiHold` (rejecting Copilot's regression that dropped IMU ego-motion gating and added a 117-pass JS pixel-shift loop).
  - Added `isTrustedOrigin` / `isTrustedAssetUri`, `isTrustedOriginLoaded` checks on `getImuStreamJson()` and `processMotionGridNative()` with `MOTION_GRID_SIZE` / `MAX_MOTION_CELL_HITS` bounds validation.
  - Simplified `writeLogFile` (`minSdk = 35`) to write `cacheDir/logs` first and treat `MediaStore.Downloads` as best-effort.
  - Hardened `OfflineVoiceCommander.kt` with generation tokens, `applicationContext`, and safe recognizer teardown.
  - Updated `.github/workflows/build_apk.yml` to `actions/checkout@v4` (`persist-credentials: false`) and explicit Android 35 SDK/NDK/CMake provisioning.

## 12. v2.4.0 — Stage 2: Native CameraX → C Core Live FOV & 360° Panorama
- **Stage 2 Native Migration (`NativeCameraPanoView.kt` + `dragonfly_core.c`):**
  - Moved Live FOV camera processing and 360° Panorama stitching from HTML/WebView into native Kotlin (`CameraX` `ImageAnalysis` `YUV_420_888`) + `-O3 -ffast-math` C11 (`dragonfly_core.c` linked with `-ljnigraphics`).
  - Added `nativeProcessCameraYuv(...)` for zero-copy `DirectByteBuffer` → `240×150` `ARGB_8888` `Bitmap` conversion (rotation-aware sampling, dorsal UV sigmoid, ventral green boost, 3×3 ommatidia mosaic, and shared LPTC/FFI/STMD/LGMD motion detection).
  - Added `nativePanoReset()`, `nativePanoCaptureYuvFrame(...)`, and `nativePanoAssembleAndConvert(...)` for native `1440×480` equirectangular stitching (`vFOV = 66°`, 2D SAD overlap alignment, `fillPanoGaps` horizontal + top/bottom margin fill, and Dragonfly spectral conversion).
  - Kept Stage 3 3D FOV Simulator (`dragonfly_fov_3d.html` + `three.min.js`) intentionally in HTML.
  - Documented on-device AI voice engines: `OfflineVoiceCommander.kt` (`android.speech.SpeechRecognizer`, `EXTRA_PREFER_OFFLINE = true`) and `OfflineAssistSpeaker.kt` (`android.speech.tts.TextToSpeech`, `KEY_FEATURE_NETWORK_SYNTHESIS = "false"`).

## 13. v2.4.1 — Native Voice AI Wiring, Background Pano/PNG Export & ByteBuffer Hardening
- **Offline Voice AI on Native Tab (`NativeCameraPanoView.kt` + `MainActivity.kt`):** Added `Голос: ON/OFF` toggle and native command routing (`запис`, `стоп`, `конвертувати`, `фото`, `авто`) using `OfflineVoiceCommander` (`SpeechRecognizer` offline) and `OfflineAssistSpeaker` (`TextToSpeech` offline).
- **Zero-Jank Background Export:** Offloaded `nativePanoAssembleAndConvert` and `Bitmap.compress(PNG)` + `MediaStore` writes onto worker threads (`MeganevraPanoAssemble`, `MeganevraPngSave`).
- **JNI & Stride Hardening (`dragonfly_core.c` + `NativeCameraPanoView.kt`):** Added `ensureDirectBuffer` fallback for non-direct `ByteBuffer` planes and `GetDirectBufferCapacity` + stride bounds checks in C.
- **Debug Export Naming:** Updated `exportDebugBundle` filename prefix to `meganevra_v241_debug_`.

## 14. v2.4.2 — Fix CameraX 9x Mosaic Over-Detection & Voice Permission Settings Fallback
- **Motion Over-Detection Fix (`dragonfly_core.c`):** Counted motion hits once per `3×3` ommatidium (`x % step == 0 && y % step == 0`) instead of `9×` per pixel, added previous-frame mean-centered luma subtraction (`g_cam_prev_mean_luma`) with `diff > 32.0f` to suppress CameraX AE flicker, and required strict 2-frame LGMD confirmation (`g_lgmd_streak[i] >= 2`).
- **Voice Permission Popup / Settings Fallback (`MainActivity.kt`):** Added an explicit `AlertDialog` directing to `Settings.ACTION_APPLICATION_DETAILS_SETTINGS` whenever Android suppresses the `RECORD_AUDIO` system prompt (`!shouldShowRequestPermissionRationale`).

## 15. v2.5.0 — Refactored UV Filtering, 5-Tap Ommatidium Sampling, Real-Time Tuning Screen & Synthetic World Verification
- **Ommatidium Sampling (`dragonfly_core.c`):** Replaced point sampling with 5-tap optical rhabdom integration (`0.40` center + `4 × 0.15` corners) per `3×3` ommatidium (`80×50`), eliminating aliasing and reducing per-frame sample count (`20k` vs `36k`).
- **Smooth Dorsal UV Filtering (`apply_dragonfly_spectral`):** Replaced hard horizon cut with smooth sigmoid feathering (`uvFeatherPx`, default `16 px` in live FOV / `20 px` in 360° pano) and luminance-preserving blue-opponent UV contrast so indoor scenes stay natural without dark cutoffs.
- **Dedicated Real-Time Tuning Screen (`NativeTuningView.kt`):** Added `Тюнінг` tab with 12 live `SeekBar` parameters (`Luma Diff`, `STMD/LGMD` thresholds, `FFI` IMU gates, `UV Horizon Feather`), `SharedPreferences` persistence (`detector_params_v1`), and instant C-core sync (`nativeSetDetectorParams` / `nativeGetDetectorParams`).
- **Local Synthetic World Verification:** Compiled `dragonfly_core.c` under `gcc -O2 -Wall -Wextra` with synthetic YUV scenarios (AE flicker `+26`, small target STMD, looming LGMD, IMU walking `FFI:HOLD`); all 4 scenarios passed with 0 glitches.
- **Torch, Stroboscope (`1–20 Hz`) & Automatic Night Red Monochrome (`v2.5.0` rev 19):** Added `Ліхтар: OFF / СВІТЛО / СТРОБ` via `CameraX` `CameraControl.enableTorch(...)`, a `1–20 Hz` stroboscope `SeekBar`, and automatic `Sensor.TYPE_LIGHT` + camera luma Night Mode (Red Monochrome across UI and `dragonfly_core.c` `flags & 64`) with a manual `Ніч: АВТО / НІЧ / ДЕНЬ` toggler.

## 16. v2.5.1 — Fix SpeechRecognizer Error 12 Fallback, Native TTS Alerts & Restored Voice/Debug Settings
- **Speech-to-Text (`OfflineVoiceCommander.kt`):** Diagnosed `recognition_error:12` (`ERROR_LANGUAGE_NOT_SUPPORTED`) from `meganevra_v241_debug_1797194232195.json` caused by forcing `EXTRA_PREFER_OFFLINE = true` on `uk-UA` when the offline Ukrainian pack isn't installed on `SM-A336B`. Added automatic fallback to hybrid `uk-UA` (when not in Hard Offline mode) and `en-US` offline fallback, plus live status updates on `tvVoiceEngine`.
- **Native Voice & Debug Controls (`NativeCameraPanoView.kt` + `NativeTuningView.kt`):** Added `TTS` LGMD audio-alert checkbox on `Камера`, restored `Ключове слово` (`бабка`) + `Debug Лог` export inside `Тюнінг`, and shortened `Конвертувати` → `Конверт` to prevent button wrapping.

## 11. Exynos 1280 (`s5e8825`) C-Core Timing Optimization & Stress Verification (`v2.5.2`)
- **Target Hardware Tuning (`CMakeLists.txt`):** Added `-march=armv8.2-a -mtune=cortex-a78 -fno-math-errno -fomit-frame-pointer` for `arm64-v8a` (`SM-A336B` Exynos 1280: 2× Cortex-A78 @ 2.4 GHz + 6× Cortex-A55 @ 2.0 GHz, NEON/ASIMD + FP16).
- **1D Coordinate LUTs & Q10 Integer YUV→RGB (`dragonfly_core.c`):** Replaced 20,000+ per-frame `sample_yuv_pixel()` float divisions and rotation branches with precomputed 1D `x`/`y` offset LUTs and Q10 fixed-point BT.601 YUV→RGB conversion (`yuv_to_rgb_q10`), plus integer 5-tap ommatidium accumulation (`8*center + 3*corners`).
- **Branchless `fast_sigmoid` & Loop Hoisting:** Replaced `expf()` calls in dorsal UV feathering, `apply_dragonfly_spectral`, and `nativePanoAssembleAndConvert` with `fast_sigmoid()`, hoisted row-invariant `cosR` and `PANO_H` vertical feathering/mapping outside inner loops (eliminating ~123k `sinf()` calls per pano frame), aligned `g_cam_prev_luma`/`g_prev_hits` to 64-byte cache lines, and moved 192 KB pano scratch buffers off the worker thread stack.
- **Sandbox Stress Benchmark (1,000 Live FOV frames `640×480→240×150` + 72-frame `1440×480` 360° Pano):**
  - Live FOV: `393.04 ms` (`0.393 ms/frame`) → `150.20 ms` (`0.150 ms/frame`) (**2.62× faster**, **-61.8%**).
  - Pano 72-frame capture: `83.43 ms` (`1.159 ms/frame`) → `60.03 ms` (`0.834 ms/frame`) (**1.39× faster**, **-28.0%**).
  - Synthetic STMD/LGMD/FFI, Night Red monochrome, and 100% 360° Pano coverage assertions all passed with zero `-Wall -Wextra` warnings.

## 12. MeganevraC-Samsung Refactored C-Core, Ping-Pong Luma & ASan/UBSan Fuzzing (`v2.5.3`)
- **Refactored Core (`dragonfly_core.c`):** Integrated `lock_rgba8888_bitmap` (`ANDROID_BITMAP_FORMAT_RGBA_8888` + `stridePx` row-stride safety), `validate_yuv_planes()`, persistent `g_pano_tmp_rgb` buffer, `CamLutCache`, lock-free pixel loop (snapshotting `g_imu`/`g_params` before processing), and `fast_sigmoid()` without `sqrtf()`.
- **Fixes Applied:** Restored escaped `"` quotes in `nativeGetImuJson` and replaced the 36 KB per-frame `memcpy(g_cam_prev_luma, g_cam_next_luma, ...)` with zero-copy ping-pong pointers.
- **Sandbox Verification:**
  - Live FOV (1,000 frames): `148.65 ms` (`0.149 ms/frame`) — **2.64× faster** than `v2.5.1` (`393.04 ms`).
  - Pano 72-frame capture: `54.63 ms` (`0.759 ms/frame`) — **1.53× faster** than `v2.5.1` (`83.43 ms`).
  - Passed 3,500+ randomized/adversarial ASan + UBSan fuzzer iterations and all STMD/LGMD/Night-Red/Pano functional assertions with zero `-Wall -Wextra` warnings.

## 13. Stroboscope >15 Hz Cadence & Native Panorama Quality/Freeze Fixes (`v2.5.4`)
- **Stroboscope Timing & Camera2 Backpressure (`NativeCameraPanoView.kt`):**
  - Moved stroboscope scheduling off `Looper.getMainLooper()` onto a dedicated high-priority `HandlerThread("MeganevraStrobe", THREAD_PRIORITY_URGENT_DISPLAY)`.
  - Replaced drifting `postDelayed` + integer truncation with fixed-cadence `postAtTime(uptimeMillis)` and `round(500.0 / hz)` (`1–20 Hz`).
  - Added an `AtomicBoolean` `torchInFlight` guard attached to `enableTorch().addListener(...)` on a dedicated `strobeExecutor` so Camera2 torch requests never pile up or stall above ~15 Hz.
- **Native Panorama Quality & Anti-Freeze (`NativeCameraPanoView.kt` + `dragonfly_core.c`):**
  - Configured CameraX `ImageAnalysis` with `ResolutionSelector` targeting `1280×960` (4:3) and upgraded internal C capture buffer `PANO_FW × PANO_FH` from `320×200` to `480×300` with cached `g_pano_lut_cache`.
  - Replaced nearest-neighbor splatting with **bilinear RGB interpolation** and sharper `cos^4` horizontal blending weights (`c^4 + 0.005f`) to eliminate multi-frame ghosting.
  - Added coarse-to-fine 2D SAD alignment (`±16 px` coarse, `±2 px` 1-px refinement, with `bestSad > 85.0f` fallback).
  - Prevented native freezes by throttling pano captures (`yawDiff >= 4.5f` and `>= 65 ms` interval), skipping captures while `panoConverting == true`, and clearing `ivPanoPreview` before locking `panoBitmap` in `MeganevraPanoAssemble`.
- **Sandbox Verification:**
  - Live FOV (1,000 frames): `145.69 ms` (`0.146 ms/frame`).
  - Pano 72-frame capture (`480×300` + bilinear + coarse-to-fine SAD): `68.72 ms` (`0.954 ms/frame`); Assemble `1440×480`: `13.84 ms`.
  - Passed 3,500+ ASan + UBSan fuzzer iterations and all STMD/LGMD/Pano functional assertions.
