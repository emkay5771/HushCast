plugins {
    alias(libs.plugins.aboutLibraries)
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.jetbrains.kotlin.serialization)
    id("kotlin-parcelize")
    id("com.google.devtools.ksp")
}

android {
    namespace = "app.hushpod"
    compileSdk {
        version = release(37)
    }

    ndkVersion = "27.2.12479018"

    dependenciesInfo {
        // Disables dependency metadata when building APKs.
        includeInApk = false
        // Disables dependency metadata when building Android App Bundles.
        includeInBundle = false
    }

    defaultConfig {
        applicationId = "app.hushpod"
        minSdk = 34
        targetSdk = 36
        versionCode = 7
        versionName = "1.0.6"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += listOf("arm64-v8a")
            debugSymbolLevel = "FULL"
        }

        val localProps = org.jetbrains.kotlin.konan.properties.Properties().apply {
            val f = rootProject.file("local.properties")
            if (f.exists()) f.inputStream().use { load(it) }
        }
        val piKey = localProps.getProperty("PODCAST_INDEX_API_KEY", "").ifBlank {
            System.getenv("PODCAST_INDEX_API_KEY") ?: ""
        }
        val piSecret = localProps.getProperty("PODCAST_INDEX_API_SECRET", "").ifBlank {
            System.getenv("PODCAST_INDEX_API_SECRET") ?: ""
        }
        val hushcastCloudUrl = localProps.getProperty("HUSHCAST_CLOUD_URL", "").ifBlank {
            System.getenv("HUSHCAST_CLOUD_URL") ?: "https://api.hushpod.app"
        }
        buildConfigField("String", "PODCAST_INDEX_API_KEY", "\"$piKey\"")
        buildConfigField("String", "PODCAST_INDEX_API_SECRET", "\"$piSecret\"")
        buildConfigField("String", "HUSHCAST_CLOUD_URL", "\"$hushcastCloudUrl\"")
        // HushCast Cloud stays hidden until its server is fixed (see the release review).
        // Build with -PhushcastCloudEnabled=true to test it.
        val hushcastCloudEnabled = (project.findProperty("hushcastCloudEnabled") as String?)
            ?.toBooleanStrictOrNull() ?: false
        buildConfigField("boolean", "HUSHCAST_CLOUD_ENABLED", hushcastCloudEnabled.toString())
        androidResources {
            localeFilters += listOf("en", "de", "es", "fr", "it", "tr")
            noCompress += listOf("ttf")
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("play") {
            dimension = "distribution"
            applicationId = "app.hushpod"
            buildConfigField("boolean", "IS_PLAY_STORE", "true")
            buildConfigField("boolean", "ALLOW_DONATIONS", "false")
        }
        create("foss") {
            dimension = "distribution"
            buildConfigField("boolean", "IS_PLAY_STORE", "false")
            buildConfigField("boolean", "ALLOW_DONATIONS", "true")
        }
    }

    signingConfigs {
        getByName("debug") {
            val ciKeystore = file("ci-debug.keystore")
            if (ciKeystore.exists()) {
                storeFile = ciKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        create("release") {
            storeFile = file("keystore.jks")
            storePassword = System.getenv("SIGNING_STORE_PASSWORD")
            keyAlias = System.getenv("SIGNING_KEY_ALIAS")
            keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            ndk {
                debugSymbolLevel = "SYMBOL_TABLE"
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            buildConfigField("boolean", "DEV_TOOLS", "false")
            signingConfig = signingConfigs["release"]
        }
        debug {
            applicationIdSuffix = ".debug"
            buildConfigField("boolean", "DEV_TOOLS", "true")
        }
        create("publish") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            applicationIdSuffix = ".debug"
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            buildConfigField("boolean", "DEV_TOOLS", "false")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    lint {
        error += "MissingTranslation"
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

aboutLibraries {
    export.excludeFields.add("generated")
}

dependencies {
    implementation(libs.coroutines.guava)
    implementation(libs.concurrent.futures)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation("androidx.lifecycle:lifecycle-process:2.10.0")
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))

    // Third party licenses for settings
    implementation(libs.aboutlibraries.core)
    implementation(libs.aboutlibraries.compose.m3)

    // UI stuff
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)

    implementation(libs.androidx.core.splashscreen)
    implementation(libs.material)

    // Navigation 3
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.material3.adaptive.navigation3)
    implementation(libs.kotlinx.serialization.core)

    // Misc
    implementation(libs.compose.shimmer)

    // Adaptive
    implementation(libs.androidx.compose.material3.adaptive.navigation.suite)
    implementation(libs.androidx.compose.adaptive)
    implementation(libs.androidx.compose.adaptive.layout)
    implementation(libs.androidx.compose.adaptive.navigation)

    // Icons
    implementation(libs.androidx.compose.material.icons.extended)

    // Dynamic theming
    implementation(libs.material.kolor)

    // Paging 3
    implementation(libs.androidx.paging.compose)
    implementation(libs.androidx.paging.runtime.ktx)

    // Reorderable
    implementation(libs.reorderable)

    // ---

    // Networking & Content Loading
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.client.serialization)
    implementation(libs.ktor.client.serialization.json)

    implementation(libs.ktor.client.okhttp)

    implementation(libs.coil.compose)
    implementation(libs.coil.network.ktor3)

    // Chrome Custom Tabs for Nextcloud login flow
    implementation(libs.androidx.browser)

    implementation(project(":core:automute-engine"))

    implementation(libs.androidx.media3.exoplayer)
    implementation("androidx.media3:media3-extractor:${libs.versions.media3.get()}")
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.session)
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")

    implementation(libs.rssparser)

    // XML parsing (opml)
    implementation(libs.xmlutil.core)
    implementation(libs.xmlutil.serialization)

    // Database
    implementation(libs.room.runtime)
    implementation(libs.room.paging)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.androidx.datastore.preferences)

    // Background tasks
    implementation(libs.androidx.work.runtime.ktx)

    implementation("androidx.concurrent:concurrent-futures-ktx:1.1.0")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")

    implementation(libs.kotlinx.serialization.json)
    // Google Play Billing ships only in the Play build; the GitHub APK uses web checkout and
    // must work without Play services.
    "playImplementation"(libs.billing.ktx)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}