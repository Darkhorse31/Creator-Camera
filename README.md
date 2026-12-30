<p align="center">
  <img src="icons/I-Studio.svg" alt="Creator Camera Studio logo" width="88" height="88">
</p>

# Creator Camera

Record on Android, frame and control the camera from Windows, and copy a project's original MP4 clips over the local network.

[Download Android and Windows builds](https://github.com/Darkhorse31/Creator-Camera/releases/latest) · [MIT license](LICENSE) · [Third-party notices](THIRD_PARTY_NOTICES.md)

## Start a project

1. Install the APK on Android 11 or later and grant camera access. Grant microphone access for recorded audio.
2. Tap **Create project** in the landscape viewfinder. Name the project and use the red shutter to record as many takes as needed.
3. Open **Clips** to review recent takes. Tap the clip count for the full list. **Tools** and **Clips** each open one collapsible tray. Tap the active button again to return to the larger viewfinder.
4. Tap the project name to switch between shoots. Recordings saved before project support are available in **Previous takes**. New recordings are grouped in project folders under `Movies/Creator Camera`.

## Windows monitor

1. Enable Personal Hotspot on the Android phone and join that network from Windows. Open the viewer and click **Hotspot** to fill the Wi-Fi gateway address. This uses the local network and requires no external router. Alternatively, join both devices to the same non-isolated Wi-Fi network and skip the hotspot button.
2. On the phone, tap **PC monitor**. If prompted on hotspot, choose the IP matching the Windows gateway. Confirm the displayed IPv4 address in the Windows 10 or 11 viewer, correcting it manually if needed. Select **Connect**. Keep Creator Camera open in landscape.
3. Compare the pairing codes. Tap **Allow** on the phone only when they match. You can now frame your shot before pressing **Record** on the phone. The PC shows **REC** and elapsed time after recording starts.
4. Press **F11** for full screen or **Esc** to leave it. **Mirror** flips the monitor image only. Tap **PC live · Stop** on the phone to turn off sharing. Closing the PC viewer leaves the phone available to approve another connection.

Use Android 0.5.0 or later and [Windows Monitor 0.5.0](https://github.com/Darkhorse31/Creator-Camera/releases/tag/v0.5.0) for remote controls and project transfer. Use **Shared Wi-Fi** for a router and **Hotspot** for a phone-hosted network. If setup fails, use **Copy connection details**. E01 means the address was unreachable, E02 means the secure handshake failed, E03 means approval or the first frame was interrupted, and E04 means a running preview stopped. A new RSA certificate is created in memory each time PC monitor starts. Never approve mismatched codes.

The viewer uses .NET Framework 4.8 and a local TLS connection on TCP port 49531. The displayed pairing code ties the phone certificate to a fresh challenge from the viewer. Approval expires after 45 seconds. If the PC cannot connect, check the address and avoid guest networks that isolate devices.

The PC receives a reduced-size JPEG preview up to 800 pixels wide, camera status, and audio levels. The phone records the original MP4. A Wi-Fi disconnect ends monitoring and the phone can continue recording. Leaving the Android camera app stops recording and turns off sharing.

### Control and transfer

- After pairing, use **Record**, **Stop**, or **Center focus**. Click a point in the PC preview to focus there. A remote start uses the countdown and audio settings on Android.
- Use **Pause preview** to suspend video on Windows while retaining the connection. **Review on phone** plays the active project's latest clip on Android. **Live camera on phone** returns to capture.
- Stop recording and wait for saving to finish. On Windows, choose **Copy active project** and pick a destination. The Windows app copies all saved clips from the project currently selected on Android. **Open copied clips** opens the completed folder for playback or Premiere import. Preview pauses during the transfer and resumes afterward. The original clips stay on the phone.

## Build from source

Open the Android project in Android Studio with Android SDK 35 and JDK 17 or 21, or run `./gradlew assembleDebug`. The APK is in `app/build/outputs/apk/debug/`. Run `./gradlew testDebugUnitTest lintDebug` for Android tests and lint.

To compile the Windows viewer on a PC with .NET Framework 4.8, run this command in Command Prompt from the project root.

```bat
%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\csc.exe /target:winexe /resource:icons\I-Studio.png,Studio.png /resource:app\src\main\res\font\inter_regular.ttf,Inter-Regular.ttf /resource:app\src\main\res\font\inter_semibold.ttf,Inter-Semibold.ttf /resource:LICENSE,LICENSE /resource:THIRD_PARTY_NOTICES.md,THIRD_PARTY_NOTICES.md /win32icon:icons\I-Studio.ico /optimize+ /r:System.Drawing.dll /r:System.Windows.Forms.dll /out:CreatorMonitor.exe windows\CreatorMonitor.cs
```

## Capture controls

- **Bokeh OFF / Bokeh ON** selects whether the background blur is baked into the take. Open **Tools** and tap **Compare** to view the clean preview. Tap **Show bokeh** to return to the effect. The bokeh effect falls back to the clean frame when tracking is unavailable.
- When the phone reports face detection and supports autofocus regions, the largest detected face guides focus. The focus label reflects the camera’s reported state. Tap the preview to focus. **Lock focus** uses your last tap within five seconds, otherwise the center, and a preview tap can move a locked focus point. **Lock AE/WB** holds the available exposure and white-balance settings.
- Set a 3-second or 10-second countdown to get in position. Blur, grid, countdown, and microphone settings persist locally. Each launch starts in Clean mode.
- Grant microphone access and press Record again, or choose **Mic off** to capture silent video. The microphone meter reads CameraX peak amplitude during the take. The recording uses Android's active audio route. The app does not choose an input device.
- CameraX prefers Full HD and requests 30 fps when advertised. In Clean mode, tap the resolution to switch to 4K when available. The app targets 18 Mbps for Full HD and 50 Mbps for 4K. Bokeh uses a Full HD target. If the preview fails, the app retries with simpler settings. Inspect the actual frame rate, codecs, and color tags from the encoded file on the target device.

For a tripod shot, start with a chest-up frame in soft light and several feet between you and the wall. Tap **Bokeh OFF** to enable the effect, set blur to 35–45, and confirm **Bokeh tracking** before recording. Leave focus unlocked while moving. When no person is tracked the PC shows **Clean · looking for person**.

The blur runs locally. ML Kit identifies people, then the app keeps the primary connected subject across successive frames. OpenGL ES applies a separable Gaussian blur with an edge-aware composite. The effect fades toward the clean frame if tracking is briefly lost. The same rendered effect feeds preview and recording.

## Camera acceptance check

Film the same framing and lighting with the stock camera, Creator Camera in Clean, and Creator Camera in Bokeh. Watch head turns, hair, glasses, hand gestures, and objects held toward the lens at full size in Premiere. Then record a 20-minute bokeh take. Check that the clip saves, that audio stays in sync at both ends, and that sustained use does not cause unacceptable frame drops or heat. Check the microphone routing with each accessory you intend to use.

## Publishing a version

Increment versionName and versionCode, test the build and commit the changes on main. Place the signed CreatorCamera-vX.Y.Z.apk and CreatorMonitor-vX.Y.Z.exe in a separate directory. Run `tools/publish.sh /absolute/build/directory "Release notes"` with GitHub CLI authenticated. This pushes main, creates a version draft and sends only the packages, notices, checksums and publication workflow to a separate builds/vX.Y.Z branch. GitHub Actions checks the packaged viewer on Windows, verifies the checksums and publishes the draft. For an Android-only update, append `--android-only` to the publishing command. Keep signing keys outside Git. Ordinary source pushes do not publish builds.
