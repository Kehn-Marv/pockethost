import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.pockethost"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "dev.pockethost"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Base URL of this repository's docs folder for "Full guide" links in the app, for example
        // https://github.com/<owner>/pockethost/blob/main/docs. Set it in gradle.properties; when it
        // is empty the app shows its short in-app guides without links.
        val docsUrl = providers.gradleProperty("pockethost.docsUrl").orNull?.trim().orEmpty()
        require(docsUrl.isEmpty() || docsUrl.startsWith("https://")) { "pockethost.docsUrl must be an https:// URL" }
        buildConfigField("String", "DOCS_URL", "\"${docsUrl.trimEnd('/').replace("\"", "")}\"")

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=none"
            }
        }
    }

    ndkVersion = "26.1.10909125"

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // Release signing comes from the environment (CI secrets or a local shell), never from the
    // repository. Without POCKETHOST_KEYSTORE the release APK is left unsigned.
    val releaseKeystore = providers.environmentVariable("POCKETHOST_KEYSTORE").orNull?.takeIf { it.isNotBlank() }
    // A shared debug key (CI keeps it in a secret), so each debug build installs over the previous
    // one. Without POCKETHOST_DEBUG_KEYSTORE, debug builds use this machine's own debug key.
    val sharedDebugKeystore = providers.environmentVariable("POCKETHOST_DEBUG_KEYSTORE").orNull?.takeIf { it.isNotBlank() }
    signingConfigs {
        if (sharedDebugKeystore != null) {
            create("sharedDebug") {
                storeFile = file(sharedDebugKeystore)
                // Android's standard debug-key passwords: the protection is that the file is private.
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        if (releaseKeystore != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = providers.environmentVariable("POCKETHOST_KEYSTORE_PASSWORD").orNull
                keyAlias = providers.environmentVariable("POCKETHOST_KEY_ALIAS").orNull
                keyPassword = providers.environmentVariable("POCKETHOST_KEY_PASSWORD").orNull
            }
        }
    }
    buildTypes {
        debug {
            isMinifyEnabled = false
            if (sharedDebugKeystore != null) signingConfig = signingConfigs.getByName("sharedDebug")
        }
        release {
            // R8 is left off for the reference build so the open-source APK is trivially
            // reproducible; enable it downstream with an appropriate keep configuration.
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseKeystore != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        // Native libraries (including the Python interpreter and the launcher) must be extracted
        // to nativeLibraryDir so the launcher can be executed and libpython can be dlopened.
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/DEPENDENCIES",
                "/META-INF/*.kotlin_module",
            )
        }
    }

    androidResources {
        // The Python standard library asset is already compressed; keep it stored so extraction
        // at runtime is a straight copy and the on-disk size is predictable.
        noCompress += "phz"
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.work.runtime.ktx)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    implementation(libs.sqlcipher.android)
    implementation(libs.androidx.sqlite)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
