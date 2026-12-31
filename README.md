# Ultra Panorama — Android panorama camera

Takes full-resolution photos while you turn on the spot and joins them into one panorama, entirely on the phone. The app has no internet permission.

## Using it
1. Hold the phone upright for a taller panorama, or sideways to need fewer photos, and tap **KARE ÇEK**. The app then stays that way up until the next panorama.
2. Turn left or right until the yellow dot, where the level and plumb lines cross, sits in the ring, and hold still. When everything is green and the white ring has filled up, the photo is taken by itself. Repeat as far as you like, up to a full circle.
3. Tap **BİRLEŞTİR**. The panorama is saved to `Pictures/UltraPanorama`, the single photos to `Pictures/UltraPanorama/Frames`.
4. **YENİ** starts another panorama. The photos already taken stay in the gallery.

Switch off **Otomatik çekim** to take every photo with the button instead.

### On-screen guidance
| Element | Meaning |
|---|---|
| Hint at the top | What to do next, such as *Sağa dönün: 13°* |
| Level and plumb lines | Fixed to the scene. They cross at the centre of the next photo, half a picture further on and at the height of the first. |
| Strip at the bottom | Photos taken so far, at their true angles. The arrow shows where the camera points; it leaves the line if the phone is too high or too low. |
| White ring filling up | The phone is on target and still; the photo follows after 0.4 seconds |
| Red | Turned too far: less than a third of the last photo is still in view |

Leaving the app restarts the guidance from the next photo, because the motion sensor may lose its zero direction. Phones without a gyroscope work without guidance; keep at least a third of the previous photo in view.

Turn around the phone rather than around yourself where you can: nearby objects shift between photos when the lens moves, and no stitcher can fully hide that.

## How it works
| Step | Method |
|---|---|
| Capture | Camera2, largest size offered across HEIC and JPEG (HEIC only if equally large). Exposure and white balance lock after the first photo. |
| Guidance | Android's game rotation vector (gyroscope and accelerometer, no compass) and the lens's field of view |
| Automatic capture | Within 3° of the target, turning slower than 4° per second for 0.4 seconds. The first photo is always taken by hand. |
| Matching | SIFT features, every photo against every other, so the order does not matter |
| Alignment | Rotation-only camera model: RANSAC per pair, then a joint refinement of all angles and the focal length |
| Lens distortion | Corrected from Camera2 calibration when the camera exposes it; other cameras keep their normal correction |
| Horizon | Levelled from the way the camera turned |
| Projection | Cylindrical |
| Exposure | One gain per photo and colour channel |
| Seams | The path of least difference through each overlap, which goes around people who moved; full circles use one shared source across the join |
| Blending | Multi-band, 5 levels |
| Memory | Rendered in vertical strips. Only the photos touching the current strip are in memory. |

The code is in `app/src/main/java/com/ultrapanorama/app/stitch`. It uses OpenCV 4.9.0 but nothing from Android, so it also runs in tests on a computer.

## Limitations
- One horizontal row of photos, up to a full circle. Vertical sweeps and several rows are not supported. A seamless 360° join requires enough overlap between the first and last views.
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

Pushing a `v*` tag builds the installable debug-signed APK and publishes it as a GitHub Release asset. For example, tag `v0.5.0` produces `ultra-panorama-v0.5.0-debug.apk`.

## Tests
```
./gradlew testDebugUnitTest
```

The tests photograph a made-up 360° scene from known angles, with tilt, exposure differences and noise, compare the stitched result with the scene itself, and check that a full-circle seam has no visible jump. The guidance is tested by following it around a full circle and stitching the photos it asked for.
