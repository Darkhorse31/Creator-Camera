# Pairing interoperability test

Compile ViewerTest.cs and windows/CreatorMonitor.cs together with the C# compiler, referencing System.Drawing and System.Windows.Forms and choosing ViewerTest as the entry point. Build the Android app with Gradle. Set CP to app/build/tmp/kotlin-classes/release and the resolved OkHttp, okhttp-tls, Okio JVM and Kotlin stdlib JARs on the desktop JVM classpath.

Run from the project root with JDK 17 or 21 and port 49531 free.

```sh
java -cp "$CP" tests/monitor/PairingTest.java mono ViewerTest.exe
```

On Windows omit mono. To exercise Conscrypt on a desktop JVM, add conscrypt-openjdk-uber to CP and pass `--add-opens java.base/java.net=ALL-UNNAMED -Dconscrypt=true` before -cp.

The test binds loopback, compares both pairing codes, exchanges preview and recording labels with JPEG header fixtures, reconnects and checks freshness. Physical device testing is still required for hotspot routing, Windows Schannel and camera frame delivery.
