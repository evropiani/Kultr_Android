plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

/**
 * The release notes in .github/release-notes, copied into the app's assets,
 * so What's new and the update log read the same notes as the release page.
 */
abstract class BundleReleaseNotes : DefaultTask() {
    @get:InputDirectory
    abstract val notes: DirectoryProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun copy() {
        val target = output.get().asFile.resolve("release-notes")
        target.deleteRecursively()
        target.mkdirs()
        notes.get().asFile.listFiles { file -> file.name.endsWith(".md") }?.forEach { it.copyTo(target.resolve(it.name)) }
    }
}

val bundleReleaseNotes = tasks.register<BundleReleaseNotes>("bundleReleaseNotes") {
    notes.set(rootProject.layout.projectDirectory.dir(".github/release-notes"))
}

androidComponents {
    onVariants { variant -> variant.sources.assets?.addGeneratedSourceDirectory(bundleReleaseNotes, BundleReleaseNotes::output) }
}

// Release signing comes from the environment, so no key or password lives in
// the build: the release workflow takes the key from the repository secrets and
// points KULTR_KEYSTORE_FILE at it. Without it, release builds stay unsigned.
val releaseKeystore = System.getenv("KULTR_KEYSTORE_FILE")?.let { file(it) }?.takeIf { it.isFile }

android {
    namespace = "app.kultr.android"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.kultr.android"
        minSdk = 26
        targetSdk = 36
        versionCode = 25
        versionName = "2.7.0"
    }

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = releaseKeystore
                storeType = "PKCS12"
                storePassword = System.getenv("KULTR_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KULTR_KEY_ALIAS") ?: "kultr"
                keyPassword = System.getenv("KULTR_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            if (releaseKeystore != null) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // WebRTC is large and built for every processor: phones and tablets have one of these two.
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            // Java 9+ variants of library classes (JSch has many); Android never loads them.
            excludes += "/META-INF/versions/**"
        }
        // Compressed in the APK, which halves WebRTC's part of the download.
        jniLibs { useLegacyPackaging = true }
    }

    lint {
        // Media3 marks much of what a custom player needs as @UnstableApi.
        disable += "UnsafeOptInUsageError"
        abortOnError = true
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation(project(":core"))

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.guava)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.work.runtime.ktx)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.cast)
    // Cast brings in an old Fragment through AppCompat; the activity-result API wants 1.3 or later.
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.media3.datasource.okhttp)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    debugImplementation(libs.compose.ui.tooling)

    // Konnekt: music straight from one device to the other, and QR codes, drawn and scanned.
    implementation(libs.webrtc)
    implementation(libs.zxing)
    implementation(libs.zxing.android)

    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.junit)
    // Runs Media3 and the Android framework's media session on the JVM, so the
    // system player banner's buttons can be checked without a device.
    testImplementation(libs.robolectric)
}
