plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.jetbrains.kotlin.serialization)
    id("com.google.devtools.ksp")
}

android {
    namespace = "app.hushpod.automute"
    compileSdk = 37
    ndkVersion = "27.2.12479018"

    defaultConfig {
        minSdk = 34
        consumerProguardFiles("consumer-rules.pro")
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    // 16 KB page alignment for whisper/llama .so files: Google Play requires
                    // it for apps targeting Android 15+ (updates without it are blocked from
                    // Feb 1, 2027).  NDK r28+ does this by default.
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    // Keep debug symbols in the library's .so files so :app's debugSymbolLevel = "FULL"
    // can extract and embed them into the Play AAB (while still stripping the shipped .so).
    packaging {
        jniLibs {
            keepDebugSymbols += "**/*.so"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

configurations.configureEach {
    if (name.endsWith("UnitTestRuntimeClasspath")) {
        exclude(group = "com.microsoft.onnxruntime", module = "onnxruntime-android")
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.work.runtime.ktx)

    // Media3 for AudioProcessor, DefaultAudioProcessorChain, and ExoPlayer boundary observer
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.exoplayer)

    // Room for word-index blobs, mute/ad segments, rules, and checkpoints
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // ONNX Runtime for ad_tagger.onnx (1.22.0+ ships 16 KB-aligned libonnxruntime4j_jni.so)
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")

    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.22.0")
    testImplementation("androidx.room:room-testing:${libs.versions.room.get()}")
}
