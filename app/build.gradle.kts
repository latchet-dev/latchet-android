plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.latchet.app"
    compileSdk = 34
    defaultConfig {
        minSdk = 29
        targetSdk = 34
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toInt() ?: 1
        versionName = file("../latchet/Cargo.toml").readLines().first { it.startsWith("version = ") }.split('"')[1]
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    sourceSets["main"].apply {
        // Compile the SDK against the packet-enabled JNI library only in the app.
        java.srcDirs("../latchet/bindings/kotlin/shared/src/main/kotlin", "../latchet/bindings/kotlin/android/src/main/kotlin")
        jniLibs.srcDir("../latchet/bindings/kotlin/build/native-packet")
    }
    // GitHub distributes complete APKs, so compress the native library in transit.
    packaging.jniLibs.useLegacyPackaging = true
    // Compose ships 32-bit libraries but the SDK has none, so without them Android refuses the install instead of crashing.
    packaging.jniLibs.excludes += setOf("lib/armeabi-v7a/**", "lib/x86/**")
    splits.abi {
        isEnable = true
        reset()
        include("arm64-v8a", "x86_64")
        isUniversalApk = true
    }
    buildTypes["release"].apply {
        isMinifyEnabled = true
        isShrinkResources = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "../latchet/bindings/kotlin/android/consumer-rules.pro", "rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures.compose = true
    lint {
        abortOnError = true
        textReport = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}
