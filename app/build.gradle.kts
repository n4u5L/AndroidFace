import java.util.Properties

plugins {
    id("com.android.application") version "9.4.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
}

val localEdgeFaceAssets = rootProject.file("local-edgeface/debug")
val licensedEdgeFaceAssets = providers.gradleProperty("licensedEdgeFaceAssets").orNull
val includeLocalReleaseAssets = licensedEdgeFaceAssets == null &&
    providers.gradleProperty("includeLocalEdgeFace").map(String::toBooleanStrict).getOrElse(true)

android {
    namespace = "com.androidface"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.androidface"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        debug {
            buildConfigField("boolean", "ALLOW_EDGEFACE_EVALUATION", "true")
        }
        release {
            ndk {
                abiFilters.add("arm64-v8a")
            }
            buildConfigField("boolean", "ALLOW_EDGEFACE_EVALUATION", includeLocalReleaseAssets.toString())
        }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
        compose = true
    }

    sourceSets.getByName("debug").assets.directories.add(localEdgeFaceAssets.absolutePath)
    if (licensedEdgeFaceAssets != null) {
        val approved = rootProject.file(licensedEdgeFaceAssets).canonicalFile
        check(approved != localEdgeFaceAssets.canonicalFile) { "Licensed assets must not be the local evaluation directory" }
        val profile = Properties().apply { approved.resolve("edgeface.properties").inputStream().use(::load) }
        check(profile.getProperty("status") == "calibrated" &&
            profile.getProperty("evaluationReport")?.isNotBlank() == true) { "Release requires a calibrated profile and evaluation report" }
        check(approved.resolve("edgeface_xxs.onnx").isFile && approved.resolve("edgeface_xxs.sha256").isFile) {
            "The approved release directory must contain the model and its SHA-256 manifest"
        }
        sourceSets.getByName("release").assets.directories.add(approved.absolutePath)
    } else if (includeLocalReleaseAssets) {
        sourceSets.getByName("release").assets.directories.add(localEdgeFaceAssets.absolutePath)
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.camera:camera-camera2:1.6.2")
    implementation("androidx.camera:camera-lifecycle:1.6.2")
    implementation("androidx.camera:camera-view:1.6.2")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
}
