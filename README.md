# Creator Camera

[Download Android and Windows builds](https://github.com/Darkhorse31/videocameraapp/releases/latest) · [MIT license](LICENSE) · [Third-party notices](THIRD_PARTY_NOTICES.md)

Creator Camera is a native Kotlin video camera for solo creators. It uses the default rear camera and records a landscape 16:9 clip to `Movies/Creator Camera`.

## Build and install

Open the project in Android Studio with Android SDK 35 and JDK 17 or 21, or run `./gradlew assembleDebug` with a configured Android SDK. The APK is in `app/build/outputs/apk/debug/`. Run `./gradlew testDebugUnitTest lintDebug` for the orientation test and Android lint.

Install the debug APK on an Android 11 or later device and grant camera and microphone permissions. Tap **Last clip** to open the most recent take. Use the Android file manager or USB file transfer to copy the MP4 to the computer running Premiere Pro.

## Windows monitor

1. Enable Personal Hotspot on the Android phone and join that network from Windows. Open the viewer and click **Hotspot** to fill the Wi-Fi gateway address. This uses the local network and requires no external router. Alternatively, join both devices to the same non-isolated Wi-Fi network and skip the hotspot button.
2. On the phone, tap **PC monitor**. If prompted on hotspot, choose the IP matching the Windows gateway. Confirm the displayed IPv4 address in the Windows 10 or 11 viewer, correcting it manually if needed. Select **Connect**. Keep Creator Camera open in landscape.
3. Compare the pairing codes. Tap **Allow** on the phone only when they match. You can now frame your shot before pressing **Record** on the phone. The PC shows **REC** and elapsed time after recording starts.
4. Press **F11** for full screen or **Esc** to leave it. **Mirror** flips the monitor image only. Tap **PC live · Stop** on the phone to turn off sharing. Closing the PC viewer leaves the phone available to approve another connection.

Install **both** 0.4.1 apps. Use **Shared Wi-Fi** for a router and **Hotspot** for a phone-hosted network. If setup fails, use **Copy connection details**. E01 means the address was unreachable, E02 means the secure handshake failed, E03 means approval or the first frame was interrupted, and E04 means a running preview stopped. A new RSA certificate is created in memory each time PC monitor starts. Never approve mismatched codes.

The viewer uses .NET Framework 4.8 and a local TLS connection on TCP port 49531. The displayed pairing code ties the phone certificate to a fresh challenge from the viewer. Approval expires after 45 seconds. If the PC cannot connect, check the address and avoid guest networks that isolate devices.

The PC receives a reduced-size JPEG preview up to 800 pixels wide, camera status, and audio levels. The phone records the original MP4. A Wi-Fi disconnect ends monitoring and the phone can continue recording. Leaving the Android camera app stops recording and turns off sharing.

To compile the Windows viewer on a PC with .NET Framework 4.8, run this command in Command Prompt from the project root.

```bat
%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\csc.exe /target:winexe /resource:icons\I-Studio.png,Studio.png /resource:LICENSE,LICENSE /resource:THIRD_PARTY_NOTICES.md,THIRD_PARTY_NOTICES.md /win32icon:icons\I-Studio.ico /optimize+ /r:System.Drawing.dll /r:System.Windows.Forms.dll /out:CreatorMonitor.exe windows\CreatorMonitor.cs
```

## Capture controls

- **Bokeh OFF / Bokeh ON** selects whether the background blur is baked into the take. Hold **Hold clean** to compare the preview before recording. The bokeh effect falls back to the clean frame when tracking is unavailable.
- When the phone reports face detection and supports autofocus regions, the largest detected face guides focus. The focus label reflects the camera’s reported state. Tap the preview to focus. **Lock focus** uses your last tap within five seconds, otherwise the center, and a preview tap can move a locked focus point. **Lock AE/WB** holds the available exposure and white-balance settings.
- Set a 3-second or 10-second countdown to get in position. Blur, grid, countdown, and microphone settings persist locally. Each launch starts in Clean mode.
- Grant microphone access and press Record again, or choose **Mic off** to capture silent video. The microphone meter reads CameraX peak amplitude during the take. The recording uses Android's active audio route. The app does not choose an input device.
- CameraX prefers Full HD and requests 30 fps when advertised. In Clean mode, tap the resolution to switch to 4K when available. The app targets 18 Mbps for Full HD and 50 Mbps for 4K. Bokeh uses a Full HD target. If the preview fails, the app retries with simpler settings. Inspect the actual frame rate, codecs, and color tags from the encoded file on the target device.

For a tripod shot, start with a chest-up frame in soft light and several feet between you and the wall. Tap **Bokeh OFF** to enable the effect, set blur to 35–45, and confirm **Bokeh tracking** before recording. Leave focus unlocked while moving. When no person is tracked the PC shows **Clean · looking for person**.

The blur runs locally. A low-resolution frame supplies an ML Kit person mask, and OpenGL ES uses the mask to keep the subject sharp and reduce foreground color spill into the background blur. The same processing pipeline supplies the preview and the encoder.

## Camera acceptance check

Film the same framing and lighting with the stock camera, Creator Camera in Clean, and Creator Camera in Bokeh. Watch head turns, hair, glasses, hand gestures, and objects held toward the lens at full size in Premiere. Then record a 20-minute bokeh take. Check that the clip saves, that audio stays in sync at both ends, and that sustained use does not cause unacceptable frame drops or heat. Check the microphone routing with each accessory you intend to use.

## Publishing a version

Increment versionName and versionCode, test the build and commit the changes on main. Place the signed CreatorCamera-vX.Y.Z.apk and CreatorMonitor-vX.Y.Z.exe in a separate directory. Run `tools/publish.sh /absolute/build/directory "Release notes"` with GitHub CLI authenticated. This pushes main, creates a version draft and sends only the packages, notices, checksums and publication workflow to a separate builds/vX.Y.Z branch. GitHub Actions verifies the checksums and publishes the draft. Keep signing keys outside Git. Ordinary source pushes do not publish builds.
