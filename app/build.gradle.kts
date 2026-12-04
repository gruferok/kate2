plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.dagger.hilt.android")
    id("com.google.devtools.ksp")
    id("org.jetbrains.kotlin.plugin.compose")
}

// K-11: the Go uTLS spoofer ships OFF the APK by default. Its prebuilt
// libvk_tls_spoof.so (app/src/main/jniLibs/, 23-31 MB across three ABIs) is
// dead weight — NativeVkClient has zero call sites — and made up ~51% of the
// shipped APK. The sources and .so files stay in git (a VK TLS-fingerprint
// crackdown would revive this code); only the packaging is switched. Opt in
// with `-PincludeTlsSpoof=true` to put the library back into the APK.
val includeTlsSpoof: Boolean =
    (project.findProperty("includeTlsSpoof") as? String)?.toBoolean() ?: false

android {
    namespace = "com.vkontakte.music"
    compileSdk = 34
    // libmp3lame (src/main/cpp) is the MP3 encoder — Android has no platform
    // MP3 encoder, MediaCodec only decodes it.
    ndkVersion = "30.0.14904198"

    defaultConfig {
        applicationId = "com.vkontakte.music"
        minSdk = 24
        targetSdk = 34
        val gitCommitCount = runCatching {
            providers.exec { commandLine("git", "rev-list", "--count", "HEAD") }
                .standardOutput.asText.get().trim().toInt()
        }.getOrDefault(1)
        val buildNumber = maxOf(19, gitCommitCount)
        versionCode = buildNumber
        versionName = "1.0.$buildNumber"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        manifestPlaceholders["client_id"] = "2274003"
        // `redirect_scheme` was only consumed by the `katplus-auth://` intent
        // filter; that filter is gone (K-03), so the placeholder is gone too.
        // K-42: the dev leftover BASE_URL=http://10.0.2.2:8000/ is gone too —
        // no code ever read it, it just shipped as a string in the dex.
        // The bootstrap URL serves GDrive OAuth creds, so it lives OUTSIDE the repo in
        // ~/.gradle/gradle.properties: EMO_BOOTSTRAP_URL=https://drive.google.com/uc?export=download&id=<FILE_ID>
        // Absent (e.g. cloud checkout) -> empty string -> GDrive bootstrap is simply skipped.
        buildConfigField(
            "String",
            "EMO_BOOTSTRAP_URL",
            "\"${(project.findProperty("EMO_BOOTSTRAP_URL") as? String) ?: ""}\""
        )
        // K-11: mirrored for NativeVkClient — it must not call
        // System.loadLibrary("vk_tls_spoof") when the .so is not packaged.
        buildConfigField("Boolean", "INCLUDE_TLS_SPOOF", includeTlsSpoof.toString())

        // Real devices in use are arm64; armeabi-v7a covers older ARM phones and
        // x86_64 keeps the emulator usable for perf/QA runs. Dropping x86 (32-bit)
        // keeps the APK ~300 KB smaller — no such device is targeted.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                // Pure C, no C++ runtime needed.
                arguments += listOf("-DANDROID_STL=none")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        create("releaseLocal") {
            // K-24: a real release keystore can be injected via gradle.properties
            // or the environment (see docs/RELEASE_SIGNING.md):
            //   EMO_RELEASE_STORE_FILE / EMO_RELEASE_STORE_PASSWORD /
            //   EMO_RELEASE_KEY_ALIAS  / EMO_RELEASE_KEY_PASSWORD
            // All four must be present to be used. Without them the build falls
            // back to the DEBUG keystore below — deliberately. The phone already
            // carries a debug-signed install of com.vkontakte.music; Android only
            // lets an update replace it if the signature matches. Signing release
            // with the same key is therefore what makes `adb install -r` an
            // in-place upgrade instead of an uninstall — and an uninstall would
            // take the Room DB and every downloaded file in /sdcard/EMO with it.
            fun signingValue(name: String): String? =
                (project.findProperty(name) as? String)?.takeIf { it.isNotBlank() }
                    ?: System.getenv(name)?.takeIf { it.isNotBlank() }

            val storePath = signingValue("EMO_RELEASE_STORE_FILE")
            val storePass = signingValue("EMO_RELEASE_STORE_PASSWORD")
            val alias = signingValue("EMO_RELEASE_KEY_ALIAS")
            val keyPass = signingValue("EMO_RELEASE_KEY_PASSWORD")
            if (storePath != null && storePass != null && alias != null && keyPass != null) {
                storeFile = file(storePath)
                storePassword = storePass
                keyAlias = alias
                keyPassword = keyPass
            } else {
                storeFile = File(System.getProperty("user.home"), ".android/debug.keystore")
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            // R8 stays OFF. The VK API layer is Gson reflection over data classes
            // whose field names ARE the wire format, so shrinking without a full
            // set of keep rules silently renames them and every response parses
            // to nulls. The point of this build type is `debuggable=false` (ART
            // gets to optimise properly, Compose drops its source-info tracking),
            // which needs no shrinking at all.
            isMinifyEnabled = false
            // K-41: spell the flag out. The shipped `delivery/` APK came from the
            // debug type (debuggable=true, so `adb run-as` reads the app's
            // private prefs); the whole reason this build type exists is this
            // one line, and it should never be an implicit default again.
            isDebuggable = false
            signingConfig = signingConfigs.getByName("releaseLocal")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlinOptions {
        jvmTarget = "21"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }


    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // K-11: keep the dormant uTLS spoofer out of the APK unless the build
        // explicitly opts in (-PincludeTlsSpoof=true). The .so files remain in
        // the tree; only packaging is affected.
        if (!includeTlsSpoof) {
            jniLibs {
                excludes += "**/libvk_tls_spoof.so"
            }
        }
    }
}

composeCompiler {
    // Kotlin 2.0.0 ships strong skipping OFF (default from 2.0.20). Without it
    // TrackCard is unskippable (List<> params + lambdas capturing the VM), so
    // every download-progress tick recomposed EVERY visible track row — felt
    // as scroll jank in Library/Liked while the queue was active. With strong
    // skipping, unstable params compare by instance and lambdas are memoized,
    // so unaffected rows skip.
    enableStrongSkippingMode.set(true)
}

// K-30: Room exports each schema JSON here; app/schemas/.../14.json is
// committed (invariant 6) and CI byte-compares it against the processor output.
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    // Compose BOM
    val composeBom = platform("androidx.compose:compose-bom:2024.05.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.navigation:navigation-compose:2.7.7")
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.palette:palette:1.0.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-process:2.7.0")
    implementation("androidx.browser:browser:1.8.0")


    // Media3
    val media3Version = "1.2.1"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    implementation("androidx.media3:media3-session:$media3Version")
    implementation("androidx.media3:media3-ui:$media3Version")
    implementation("androidx.media3:media3-datasource:$media3Version")

    // Hilt
    implementation("com.google.dagger:hilt-android:2.51.1")
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")
    implementation("androidx.hilt:hilt-work:1.2.0")
    implementation("androidx.work:work-runtime-ktx:2.9.0")
    ksp("com.google.dagger:hilt-android-compiler:2.51.1")
    ksp("androidx.hilt:hilt-compiler:1.2.0")

    // Room
    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // Retrofit & OkHttp
    implementation("com.squareup.retrofit2:retrofit:2.9.0")
    implementation("com.squareup.retrofit2:converter-gson:2.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:logging-interceptor:4.12.0")

    // Coil
    implementation("io.coil-kt:coil-compose:2.5.0")

    // Reorderable lists (drag-and-drop in LazyColumn).
    // 2.2.0 is pinned to androidx.compose 1.6.4 — matches our BOM 2024.05.00
    // (Compose 1.6.7). Newer 2.4.x/2.5.x require Compose 1.7.0, which would
    // force a BOM upgrade we don't need for this feature.
    implementation("sh.calvin.reorderable:reorderable:2.2.0")

    // Test
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.mockito:mockito-core:5.14.2")
    androidTestImplementation("androidx.test.ext:junit:4.13.2")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")
}
