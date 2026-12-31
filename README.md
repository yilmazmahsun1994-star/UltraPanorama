# Ultra Panorama — Android panorama camera

Takes full-resolution photos while you turn on the spot and joins them into one panorama, entirely on the phone. The app has no internet permission.

## Using it
1. Hold the phone sideways and tap **KARE ÇEK**.
2. Turn a little and tap again. At least a third of the previous photo should still be in view; half is safer. Either direction works.
3. Tap **BİRLEŞTİR**. The panorama is saved to `Pictures/UltraPanorama`, the single photos to `Pictures/UltraPanorama/Frames`.
4. **YENİ** starts another panorama. The photos already taken stay in the gallery.

Turn around the phone rather than around yourself where you can: nearby objects shift between photos when the lens moves, and no stitcher can fully hide that.

## How it works
| Step | Method |
|---|---|
| Capture | Camera2, largest size offered across HEIC and JPEG (HEIC only if equally large). Exposure and white balance lock after the first photo. |
| Matching | SIFT features, every photo against every other, so the order does not matter |
| Alignment | Rotation-only camera model: RANSAC per pair, then a joint refinement of all angles and the focal length |
| Horizon | Levelled from the way the camera turned |
| Projection | Cylindrical |
| Exposure | One gain per photo and colour channel |
| Seams | The path of least difference through each overlap, which goes around people who moved |
| Blending | Multi-band, 5 levels |
| Memory | Rendered in vertical strips. Only the photos touching the current strip are in memory. |

The code is in `app/src/main/java/com/ultrapanorama/app/stitch`. It uses OpenCV 4.9.0 but nothing from Android, so it also runs in tests on a computer.

## Limitations
- One horizontal row of photos, up to a full circle. Vertical sweeps and several rows are not supported. A full circle is not made to join seamlessly end to end.
- Plain walls, clear sky and similar scenes may have too little detail to align.
- The panorama is reduced in size if the phone is short of memory, and never exceeds 150 megapixels.
- Keep the app open while it works; Android may stop it in the background.
- The size a camera offers to other apps can be smaller than in the phone's own camera app.
- Built for 64-bit ARM phones only (`arm64-v8a`).

## Build
1. Open this folder in Android Studio (a current stable version with Android SDK 35 support).
2. Let Gradle download the plugins and OpenCV (about 110 MB) once.
3. Connect the phone with USB debugging enabled, or choose Build > Build APK(s).
4. Install the debug APK and grant camera permission.

To build from the command line instead (JDK 17 or later and the Android SDK are required):

```
./gradlew assembleDebug
```

On Windows, use `gradlew.bat assembleDebug`. The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Tests
```
./gradlew testDebugUnitTest
```

The tests photograph a made-up 360° scene from known angles, with tilt, exposure differences and noise, and compare the stitched result with the scene itself.

## Next steps
- On-screen guidance from the gyroscope for even overlaps
- Correction of lens distortion
- Joining the two ends of a full circle
