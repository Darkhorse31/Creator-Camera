plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.creatorcamera"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.creatorcamera"
        minSdk = 30
        targetSdk = 34
        versionCode = 14
        versionName = "0.7.2"
        val monitorTest = providers.gradleProperty("monitorTest").isPresent
        if (monitorTest) {
            applicationIdSuffix = ".test"
            versionNameSuffix = "-test"
        }
        manifestPlaceholders["appLabel"] = if (monitorTest) "Creator Camera Test" else "Creator Camera"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    testImplementation("junit:junit:4.13.2")
    val cameraX = "1.5.0"
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-video:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
}

// Include the same legal notices in installed APKs and release archives.
val copyNotices by tasks.registering(Sync::class) {
    from(rootDir) { include("LICENSE", "THIRD_PARTY_NOTICES.md", "licenses/*.txt") }
    into(layout.buildDirectory.dir("generated/creatorNotices"))
}
android.sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/creatorNotices"))
tasks.named("preBuild") { dependsOn(copyNotices) }
