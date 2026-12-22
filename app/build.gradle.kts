import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.smackanoodle.airpodscover"
    compileSdk = 36
    compileSdkMinor = 1 // Android 16 QPR2: promoted (Live Update) notification APIs

    defaultConfig {
        applicationId = "com.smackanoodle.airpodscover"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += "arm64-v8a" } // Galaxy Z Flip 7 is arm64 only
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // Side-loaded personal app: sign release with the debug key.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Apache-2.0. Lets AapClient reach BluetoothSocket's hidden L2CAP constructor.
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

// Build the Rust core into jniLibs before every Android build.
val cargoBuild by tasks.registering(Exec::class) {
    workingDir = rootProject.file("core")
    commandLine(
        "cargo", "ndk", "-t", "arm64-v8a", "--platform", "31",
        "-o", project.file("src/main/jniLibs").absolutePath,
        "build", "--release",
    )
}
tasks.named("preBuild") { dependsOn(cargoBuild) }
