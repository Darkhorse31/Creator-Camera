# Monitor tests

Run `windows\build\blur\Scripts\python.exe -I tests\monitor\first_cut_test.py` on the NVIDIA PC with the editor installed under windows/build. A generated clip has three coloured sections with distinct tones. The test checks the selected PCM samples across the join, saved edit recovery, frame order, output timestamps and decoded AAC.

## Pairing

Compile ViewerTest.cs and windows/CreatorMonitor.cs together with the C# compiler, referencing System.Drawing and System.Windows.Forms and choosing ViewerTest as the entry point. Build the Android app with Gradle. Set CP to app/build/tmp/kotlin-classes/release and the resolved OkHttp, okhttp-tls, Okio JVM and Kotlin stdlib JARs on the desktop JVM classpath.

Run from the project root with JDK 17 or 21 and port 49531 free.

```sh
java -cp "$CP" tests/monitor/PairingTest.java mono ViewerTest.exe
```

On Windows omit mono. To exercise Conscrypt on a desktop JVM, add conscrypt-openjdk-uber to CP and pass `--add-opens java.base/java.net=ALL-UNNAMED -Dconscrypt=true` before -cp.

The test binds loopback, compares both pairing codes, exchanges preview and recording labels with JPEG header fixtures, reconnects and checks freshness. Physical device testing is still required for hotspot routing, Windows Schannel and camera frame delivery.

For remote control and transfer, compile `ProjectWireTest.cs` with `windows/CreatorMonitor.cs` and choose `ProjectWireTest` as the entry point. Run the Java fixture with the same classpath.

```sh
java -cp "$CP" tests/monitor/ProjectWireTest.java mono ProjectWireTest.exe /path/to/empty/test-output
```

The fixture checks recording commands, phone review, returning to the live camera, focus coordinates and status updates with preview paused. It also verifies empty-project refusal, byte-for-byte transfer of a project and a selected take, Windows save confirmation, progress reporting and cleanup after interruption.

For the optional RTX editor, run `windows\build\blur\Scripts\python.exe tests\monitor\blur_test.py "take.mp4"` from the project root, pointing to the Python environment installed beside the viewer. Use a short SDR clip of a person with a detailed background and audio. The test compares zero and strong blur, cancels a render, checks export timing, dimensions and audio packets, and verifies overwrite protection.
