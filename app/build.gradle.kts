plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "dev.pocketlinux"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.pocketlinux"
        minSdk = 24
        targetSdk = 34
        versionCode = 2
        versionName = "1.0.0-alpha"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // The app only ships en + zh-rCN; strip the ~80 other locales that
        // Compose/material3/a11y libraries bundle into resources.arsc.
        resConfigs("en", "zh", "zh-rCN")

        ndk {
            // All published rootfs images are arm64-only: armeabi-v7a devices
            // can't run them and the x86_64 lib only served x86 emulators.
            // Debug keeps all three ABIs for emulator/UI work; release ships
            // arm64-v8a only (~6MB of dead .so weight avoided per APK).
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    signingConfigs {
        // Release signing is opt-in via environment (CI secrets); without it
        // assembleRelease stays unsigned and the release workflow refuses to
        // publish — an unsigned APK cannot be installed.
        val keystorePath = System.getenv("ANDROID_KEYSTORE_FILE")
        if (!keystorePath.isNullOrBlank() && file(keystorePath).exists()) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
            isDebuggable = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        // JVM unit tests exercise code that logs via android.util.Log;
        // return defaults instead of throwing "not mocked".
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            // kotlin_module metadata only feeds kotlin-reflect, which this
            // app doesn't use (serialization is codegen-based).
            excludes += "META-INF/*.kotlin_module"
            // kotlin_builtins feed kotlin-reflect's metadata reader;
            // DebugProbesKt.bin only feeds the coroutines debug agent.
            excludes += "kotlin/**.kotlin_builtins"
            excludes += "DebugProbesKt.bin"
        }
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        // Release ships arm64-only: every published rootfs image is arm64,
        // so armeabi-v7a/x86_64 .so files (~6MB of libXlorie + proot) are
        // dead weight. (buildType-level ndk.abiFilters merges with
        // defaultConfig instead of overriding, hence packaging excludes.)
        // The ddvm backend is frozen (PLAN_A: regression-only) and lazily
        // loaded — dropping its interpreter .so saves ~4.8MB while the VM
        // entry point fails gracefully, the same way it already does on
        // the non-arm64 ABIs ddvm never built for.
        variant.packaging.jniLibs.excludes.addAll(
            setOf(
                "lib/armeabi-v7a/**",
                "lib/x86_64/**",
                "**/libpocketddvm.so"
            )
        )
    }
}

dependencies {
    implementation(project(":x11-server"))
    implementation(project(":ddvm"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    // ui-tooling-preview dropped: no @Preview annotations exist in the app.
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.okhttp)

    implementation(libs.commons.compress)
    // commons-codec removed: SHA-256 uses java.security.MessageDigest and
    // hex() is a local helper — nothing imported it.
    implementation("com.github.luben:zstd-jni:1.5.5-11@aar")
    implementation(libs.xz.java)

    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    // commons-compress tar writing references commons-codec Charsets; the
    // app only reads archives (no codec needed at runtime), tests write them.
    testImplementation(libs.commons.codec)

    androidTestImplementation(libs.androidx.test.ext)
    androidTestImplementation(libs.androidx.test.runner)

    testImplementation(libs.okhttp.mockwebserver)
}
