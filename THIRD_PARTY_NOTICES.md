# Third-party notices

Inter is distributed under the [SIL Open Font License 1.1](licenses/Inter-OFL.txt). The app bundles regular and semibold instances.

The MIT license covers the original Creator Camera Android and Windows code, documentation and artwork. Third-party components retain their own licenses and notices.

- [OkHttp and OkHttp TLS](https://github.com/square/okhttp) and [Okio](https://github.com/square/okio) are copyright Square, Inc. and contributors, distributed under the [Apache License 2.0](licenses/Apache-2.0.txt).
- [Gradle](https://github.com/gradle/gradle) wrapper and scripts, [AndroidX](https://developer.android.com/jetpack/androidx) including CameraX and Activity, and the [Kotlin standard library](https://github.com/JetBrains/kotlin) use the [Apache License 2.0](licenses/Apache-2.0.txt). Copyright belongs to the respective upstream authors. Existing upstream headers are retained.
- [Google ML Kit Selfie Segmentation](https://developers.google.com/ml-kit/vision/selfie-segmentation/android) and its bundled model are Google components subject to [ML Kit terms](https://developers.google.com/ml-kit/terms) and applicable [Google APIs terms](https://developers.google.com/terms). Google Play services components have their own [terms](https://developers.google.com/android/guides/terms). The MIT license does not grant rights to those components.
- [JUnit 4](https://github.com/junit-team/junit4) is a test dependency under the Eclipse Public License 1.0.
- Windows uses the separately installed Microsoft .NET Framework. Its license is independent of this project.

## Optional Windows background blur

The Windows ZIP includes the editor and setup scripts. Setup separately downloads the [Robust Video Matting](https://github.com/PeterL1n/RobustVideoMatting) MobileNetV3 model by Shanchuan Lin and collaborators, [PyTorch](https://pytorch.org/), [PyAV](https://pyav.org/), [NumPy](https://numpy.org/), [Pillow](https://python-pillow.org/) and their dependencies. The model and runtimes retain their upstream licenses. They are installed locally and are excluded from the release archives.

See app/build.gradle.kts for direct dependency versions. Run ./gradlew :app:dependencies --configuration releaseRuntimeClasspath for the resolved runtime dependency tree.
