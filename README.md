# Ultra Panorama — Android camera prototype

This is the first camera-validation milestone, not a finished panorama app.

## What this build currently does
- Opens the rear camera using Camera2.
- Queries the camera HAL's advertised still-image output sizes.
- Selects the largest advertised size across HEIC and JPEG; HEIC is preferred only when both offer the same largest size.
- Shows an undistorted preview (up to 1080p) in the same shape as the captured photo when the camera offers one.
- Displays the selected dimensions and format.
- Captures full-resolution individual frames into `Pictures/UltraPanorama/Frames`.
- Works offline after the Android build dependencies have been obtained.

## Important limitations
- This milestone does **not yet stitch** the captured frames into a panorama.
- The advertised maximum can depend on camera mode, stream combination, firmware and camera HAL. A successful camera session on the Poco X7 Pro must verify the actual selected size.
- HEIC can be selected only when the device advertises HEIC output (Android 10 or later). If JPEG offers a larger size, JPEG is used.
- The stock camera's 13 MP mode does not guarantee that third-party Camera2 access exposes the same size.

## Build
1. Open this folder in Android Studio (a current stable version with Android SDK 35 support).
2. Allow Gradle to download the Android Gradle Plugin/Kotlin plugin once. No runtime network permission or API key is used by the app.
3. Connect the Poco X7 Pro with USB debugging enabled, or choose Build > Build APK(s).
4. Install the debug APK and grant camera permission.

To build from the command line instead (JDK 17 or later and the Android SDK are required):

```
./gradlew assembleDebug
```

On Windows, use `gradlew.bat assembleDebug`. The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

The first build needs Gradle/Android SDK components. Runtime capture itself is offline.

## Next engineering milestone
Add frame metadata/gyro guidance, robust feature matching, cylindrical projection, seam finding and multiband blending. The stitcher must process tiles/strips and release intermediate bitmaps to avoid exhausting the 12 GB device memory. GPU acceleration should be enabled only for supported operations; forcing maximum CPU/GPU/RAM usage is not a performance guarantee and can cause thermal throttling.
