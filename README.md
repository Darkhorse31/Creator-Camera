<p align="center">
  <img src="icons/I-Studio.png" alt="Creator Camera icon" width="96" height="96">
</p>

<h1 align="center">Creator Camera</h1>

<p align="center">
  An open-source Android video camera and Windows monitor for solo filmmakers, educators and creators.
</p>

<p align="center">
  <a href="https://github.com/Darkhorse31/Creator-Camera/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/Darkhorse31/Creator-Camera?color=ffbf29&label=Download"></a>
  <a href="LICENSE"><img alt="MIT license" src="https://img.shields.io/badge/license-MIT-ffbf29"></a>
</p>

Set your phone on a tripod, frame the shot on your PC and start recording from your desk. Creator Camera saves original MP4s on Android, groups takes by video project and copies them to Windows over a local Wi-Fi network or phone hotspot. No account or cloud storage is required.

- **Android capture** includes on-device background blur, focus and exposure locks, a timer, audio levels and clip review.
- **Windows Monitor** lets you click the live picture to focus, start and stop a take, review it on the phone and copy selected takes or the entire project.
- **Local processing** keeps the camera effects on the phone. You approve the encrypted monitor connection on Android.

## Downloads

| Platform | Direct download | With licenses and notices |
| --- | --- | --- |
| Android 11+ | [Creator Camera APK](https://github.com/Darkhorse31/Creator-Camera/releases/download/v0.7.2/CreatorCamera-v0.7.2.apk) | [Android ZIP](https://github.com/Darkhorse31/Creator-Camera/releases/download/v0.7.2/CreatorCamera-v0.7.2.zip) |
| Windows 10 or 11 | [Creator Monitor EXE](https://github.com/Darkhorse31/Creator-Camera/releases/download/v0.7.2/CreatorMonitor-v0.7.2.exe) | [Windows ZIP](https://github.com/Darkhorse31/Creator-Camera/releases/download/v0.7.2/CreatorMonitor-Windows-v0.7.2.zip) |

**Android upgrade from v0.7.1 or earlier:** v0.7.2 uses a new signing certificate. Before uninstalling, copy every project to your PC, including any takes in Creator Camera Test. Check the file counts and play the copies. Uninstalling removes the project list and settings. Android may prevent the new installation from listing older takes. Uninstall the old regular app, install the v0.7.2 APK and create a new project. Creator Camera Test is a separate installation. You can keep it alongside the stable app.

**Windows background blur:** Download the Windows ZIP for the editor and setup scripts. If you already have a working blur installation, close the editor and copy the new EXE and both Python files beside your existing blur folder.

[Release notes and checksums](https://github.com/Darkhorse31/Creator-Camera/releases/latest) · [Third-party notices](THIRD_PARTY_NOTICES.md)

The v0.7.2 Android signing certificate has SHA-256 fingerprint `493bd4234cc8f0b4580c13084640d68cecdd53961e93af7188af2e2f7e194f30`.

## Android recording workspace

![Four mockups showing live capture, camera controls, scene selection and PC copy](docs/design/studio-flow.png)

*Design concept for the landscape workspace. Resolution and frame rate depend on the camera.*

[Live capture](docs/design/01-capture.png) · [Camera tools](docs/design/02-tools.png) · [Projects and scenes](docs/design/03-scenes.png) · [Clip transfer](docs/design/04-transfer.png)

## Record a scene

1. Grant camera access and allow the microphone for sound. Tap the project pill at the top left, then **+ Create Project**. Each project starts with **Scene 01: Setup**.
2. Tap the scene and take number to add or switch scenes. Tap the project name in that panel to switch projects. The take number shows what the next recording will be called.
3. Tap the **gear** for grid, focus and exposure locks, timer, snapshot, resolution and software blur. Tap outside a panel or press Back to close it.
4. Press the red shutter to start and stop recording. The phone groups each take in the current scene. The MP4s stay in the project's folder under `Movies/Creator Camera`. Older clips appear in Scene 01. **Snapshot** saves a JPEG under `Pictures/Creator Camera`.
5. Swipe up on the preview or tap the thumbnail below the shutter. Tap large thumbnails to select or deselect takes. Amber outlines mark the selection. Tap a small **Review Takes** thumbnail to play it. Tap **Live camera** to return.

### Send selected takes to Windows

To choose one take from Windows, update both apps, select the project on Android and finish recording. On the paired Windows monitor, click **Copy a clip**, select a filename and choose a destination folder. Windows saves just that take in a new project subfolder.

To choose takes on Android, pair the phone and PC using the steps below. With the updated viewer connected, select takes on Android and tap **Send Selected to PC**. On Windows, click **Copy selected** and choose a folder. Progress reaches 100% when Windows confirms the folder is saved.

Choose **Cancel request** on Android to clear a pending selection before copying. To copy every take, use the Windows project copy button with no selection request pending. Older versions of the viewer support whole-project copies only.

## Windows monitor

1. Enable Personal Hotspot on the Android phone and join that network from Windows. Open the viewer and click **Hotspot** to fill the Wi-Fi gateway address. This uses the local network and requires no external router. Alternatively, join both devices to the same non-isolated Wi-Fi network and skip the hotspot button.
2. On the phone, tap **PC monitor**. If prompted on hotspot, choose the IP matching the Windows gateway. Confirm the displayed IPv4 address in the Windows 10 or 11 viewer, correcting it manually if needed. Select **Connect**. Keep Creator Camera open in landscape.
3. Compare the pairing codes. Tap **Allow** on the phone only when they match. You can now frame your shot before pressing **Record** on the phone. The PC shows **REC** and elapsed time after recording starts.
4. Press **F11** for full screen or **Esc** to leave it. **Mirror** flips the monitor image only. Tap **PC live · Stop** on the phone to turn off sharing. Closing the PC viewer leaves the phone available to approve another connection.

Use the [latest Android and Windows builds](https://github.com/Darkhorse31/Creator-Camera/releases/latest) for project transfer and local playback. Use **Shared Wi-Fi** for a router and **Hotspot** for a phone-hosted network. If setup fails, use **Copy connection details**. E01 means the address was unreachable, E02 means the secure handshake failed, E03 means approval or the first frame was interrupted, and E04 means a running preview stopped. A new RSA certificate is created in memory each time PC monitor starts. Never approve mismatched codes.

The viewer uses .NET Framework 4.8 and a local TLS connection on TCP port 49531. The displayed pairing code ties the phone certificate to a fresh challenge from the viewer. Approval expires after 45 seconds. If the PC cannot connect, check the address and avoid guest networks that isolate devices.

The PC receives a reduced-size JPEG preview up to 800 pixels wide, camera status, and audio levels. The phone records the original MP4. A Wi-Fi disconnect ends monitoring and the phone can continue recording. Leaving the Android camera app stops recording and turns off sharing.

### Control and transfer

- After pairing, use **Record**, **Stop**, or **Center focus**. Click a point in the PC preview to focus there. A remote start uses the countdown and audio settings on Android.
- Use **Pause preview** to suspend video on Windows while retaining the connection. **Review on phone** plays the active project's latest clip on Android. **Live camera on phone** returns to capture.
- Stop recording and wait for saving to finish. On Windows, choose **Copy active project** and pick a destination. The Windows app copies all saved clips from the project currently selected on Android. **Open folder** opens the completed folder for playback or Premiere import. Preview pauses during the transfer and resumes afterward. The original clips stay on the phone.
- After copying a project, choose **Play on PC** to select an MP4 for the Windows video player.

### Background blur on Windows

Record in Clean mode. After copying the MP4, open **Background blur** in the Windows viewer. You can also open a local recording while disconnected. Scrub to a section with movement, press **Play preview**, and adjust the slider. Zero shows the original. Try 15–25% first and check your hands and hair. The editor matches nearby patches between frames, stabilizes stationary edges and reduces blur where the person's outline is uncertain. Preview is silent and scaled down. GPU speed determines playback speed.

**Export MP4** writes a new H.264 file at the recording's resolution (including 4K), copies the audio and retains frame timestamps. Choose a fresh filename. Cancelling discards the partial render. Use SDR footage. The effect separates people from the background and can soften objects held in front of you. It uses one blur strength across the background.

For first-time setup, extract the Windows ZIP into a writable folder, install 64-bit Python 3.12 with Tk, and run `py -3.12 setup_blur.py` in that folder. Allow 10 GB for setup and use a current NVIDIA RTX driver with CUDA 12.8 and H.264 NVENC support. Keep the resulting `blur` folder and `blur_editor.py` beside the EXE. The standalone EXE needs the same companion files from the ZIP. Setup downloads PyTorch, PyAV, Pillow, NumPy and the [Robust Video Matting MobileNetV3 model](https://github.com/PeterL1n/RobustVideoMatting) separately. Processing runs locally. When building from source, place both Python scripts next to the compiled EXE before running setup.

## Build from source

Open the Android project in Android Studio with Android SDK 35 and JDK 17 or 21, or run `./gradlew assembleDebug`. The APK is in `app/build/outputs/apk/debug/`. Run `./gradlew testDebugUnitTest lintDebug` for Android tests and lint.

For a separate **Creator Camera Test** installation, run `./gradlew -PmonitorTest assembleRelease` and sign the APK with a test key. This build uses `com.creatorcamera.test`. Record two takes in the test app, then use **Copy a clip** on Windows and verify that the destination contains only the chosen take. Use `--monitor-test` as the third argument to `tools/publish.sh` to publish the pair as a prerelease with the `-test` suffix.

To compile the Windows viewer on a PC with .NET Framework 4.8, run this command in Command Prompt from the project root.

```bat
%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\csc.exe /target:winexe /resource:icons\I-Studio.png,Studio.png /resource:app\src\main\res\font\inter_regular.ttf,Inter-Regular.ttf /resource:app\src\main\res\font\inter_semibold.ttf,Inter-Semibold.ttf /resource:LICENSE,LICENSE /resource:THIRD_PARTY_NOTICES.md,THIRD_PARTY_NOTICES.md /win32icon:icons\I-Studio.ico /optimize+ /r:System.Drawing.dll /r:System.Windows.Forms.dll /out:CreatorMonitor.exe windows\CreatorMonitor.cs
```

## Capture controls

- **Bokeh OFF / Bokeh ON** selects whether the background blur is baked into the take. Open the gear and adjust **Software Blur**. Tap **Compare** to view the clean preview. Tap **Show bokeh** to return to the effect. The bokeh effect falls back to the clean frame when tracking is unavailable.
- When the phone reports face detection and supports autofocus regions, the largest detected face guides focus. The focus label reflects the camera’s reported state. Tap the preview to focus. **Lock focus** uses your last tap within five seconds, otherwise the center, and a preview tap can move a locked focus point. **Lock AE/WB** holds the available exposure and white-balance settings.
- Set a 3-second or 10-second countdown to get in position. Blur, grid, countdown, and microphone settings persist locally. The app remembers the selected bokeh mode.
- Grant microphone access and press Record again, or choose **Mic off** to capture silent video. The microphone meter reads CameraX peak amplitude during the take. The recording uses Android's active audio route. The app does not choose an input device.
- CameraX prefers Full HD and requests 30 fps when advertised. In Clean mode, tap the resolution to switch to 4K when available. The app targets 18 Mbps for Full HD and 50 Mbps for 4K. Bokeh uses a Full HD target. If the preview fails, the app retries with simpler settings. Inspect the actual frame rate, codecs, and color tags from the encoded file on the target device.

For a tripod shot, start with a chest-up frame in soft light and several feet between you and the wall. Tap **Bokeh OFF** to enable the effect, set blur to 35–45, and confirm **Bokeh tracking** before recording. Leave focus unlocked while moving. When no person is tracked the PC shows **Clean · looking for person**.

The blur runs locally. ML Kit identifies people, then the app keeps the primary connected subject across successive frames. OpenGL ES applies a resolution-scaled separable Gaussian blur with an edge-aware composite. The effect fades toward the clean frame if tracking is briefly lost. The same rendered effect feeds preview and recording.

## Camera acceptance check

Film the same framing and lighting with the stock camera, Creator Camera in Clean, and Creator Camera in Bokeh. Watch head turns, hair, glasses, hand gestures, and objects held toward the lens at full size in Premiere. Then record a 20-minute bokeh take. Check that the clip saves, that audio stays in sync at both ends, and that sustained use does not cause unacceptable frame drops or heat. Check the microphone routing with each accessory you intend to use.

## Contributing

Creator Camera is available under the [MIT license](LICENSE). The [Android app](app/src/main/java/com/creatorcamera) uses Kotlin, CameraX, ML Kit and OpenGL ES. The [Windows viewer](windows/CreatorMonitor.cs) uses C# and Windows Forms.

[Report a bug](https://github.com/Darkhorse31/Creator-Camera/issues) with the app versions, phone model, Android version, steps to reproduce and the result you expected. For monitor issues, include the Windows version and connection mode. Remove private addresses and filenames from diagnostics before posting.

To contribute code, fork the repository, create a branch and open a pull request with the change and how you tested it. Run the Android tests and lint for camera changes. For monitor changes, follow the [pairing and transfer tests](tests/monitor/README.md). Include landscape screenshots for layout changes.

## Publishing a version

Increment versionName and versionCode, test the build and commit the changes on main. Place the signed CreatorCamera-vX.Y.Z.apk and CreatorMonitor-vX.Y.Z.exe in a separate directory. Run `tools/publish.sh /absolute/build/directory "Release notes"` with GitHub CLI authenticated. This pushes main, creates a version draft and sends only the packages, notices, checksums and publication workflow to a separate builds/vX.Y.Z branch. GitHub Actions checks the Android layout at two landscape sizes, tests the packaged viewer on Windows, verifies the checksums and publishes the draft. For an Android-only update, append `--android-only` to the publishing command. Keep signing keys outside Git. Ordinary source pushes do not publish builds.
