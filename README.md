# Creator Camera

Creator Camera is a native Kotlin video camera for solo creators. It uses the default rear camera and records a landscape 16:9 clip to `Movies/Creator Camera`.

## Build and install

Open the project in Android Studio with Android SDK 35 and JDK 17 or 21, or run `./gradlew assembleDebug` with a configured Android SDK. The APK is in `app/build/outputs/apk/debug/`. Run `./gradlew testDebugUnitTest lintDebug` for the orientation test and Android lint.

Install the debug APK on an Android 11 or later device and grant camera and microphone permissions. Tap **Last clip** to open the most recent take. Use the Android file manager or USB file transfer to copy the MP4 to the computer running Premiere Pro.

## Capture controls

- **Bokeh / Clean** selects whether the background blur is baked into the take. Hold **Hold clean** to compare the preview before recording. The bokeh effect falls back to the clean frame when tracking is unavailable.
- Tap the preview to focus. **Lock focus** holds a successful focus at the center, and a preview tap can move a locked focus point. **Lock AE/WB** holds the available exposure and white-balance settings.
- Set a 3-second or 10-second countdown to get in position. Blur, grid, countdown, and camera mode settings persist locally.
- The microphone meter reads CameraX peak amplitude during the take. The recording uses Android's active audio route. The app does not choose an input device.
- CameraX chooses a supported SDR recording profile, preferring FHD, and requests 30 fps when advertised. Inspect the actual frame rate, codecs, and color tags from the encoded file on the target device.

The blur runs locally. A low-resolution frame supplies an ML Kit person mask, and OpenGL ES uses the mask to keep the subject sharp and reduce foreground color spill into the background blur. The same processing pipeline supplies the preview and the encoder.

## OnePlus 12R acceptance check

Film the same framing and lighting with the stock camera, Creator Camera in Clean, and Creator Camera in Bokeh. Watch head turns, hair, glasses, hand gestures, and objects held toward the lens at full size in Premiere. Then record a 20-minute bokeh take. Check that the clip saves, that audio stays in sync at both ends, and that sustained use does not cause unacceptable frame drops or heat. Check the microphone routing with each accessory you intend to use.
