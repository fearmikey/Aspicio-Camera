plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21"
}

// Optional per-ABI builds (e.g. for F-Droid): ./gradlew assembleRelease -PabiFilter=arm64-v8a
// Each ABI gets a distinct versionCode (base * 10 + n) so they can be published side by side.
val baseVersionCode = 23
val abiVersionOffsets = mapOf("armeabi-v7a" to 1, "arm64-v8a" to 2, "x86" to 3, "x86_64" to 4)
val abiFilter: String? = providers.gradleProperty("abiFilter").orNull?.also {
    require(it in abiVersionOffsets) { "Unknown abiFilter '$it'. Use one of ${abiVersionOffsets.keys}" }
}

android {
    namespace = "com.fearmikey.camera"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.fearmikey.camera"
        minSdk = 31
        targetSdk = 35
        versionCode = abiFilter?.let { baseVersionCode * 10 + abiVersionOffsets.getValue(it) } ?: baseVersionCode
        versionName = "1.5.0"

        abiFilter?.let { ndk { abiFilters += it } }
        // The release without the ABI digit (WhatsNew.baseOf; checked by WhatsNewTest).
        buildConfigField("int", "BASE_VERSION_CODE", baseVersionCode.toString())

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        externalNativeBuild {
            cmake {
                // The OpenCV AAR ships libc++_shared, so our library must use the same STL.
                arguments("-DANDROID_STL=c++_shared")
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
        prefab = true
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // ONNX Runtime's native library, unpacked from its AAR (see unpackOnnxRuntime below).
    sourceSets {
        getByName("main") {
            jniLibs.srcDir(layout.buildDirectory.dir("onnxruntime/jni"))
        }
    }

    // Portrait's ONNX models are read through a file descriptor straight into native memory
    // (ImageProcessor.readAssetDirect), which needs them stored, not deflated; the weights
    // barely compress anyway.
    androidResources {
        noCompress += "onnx"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            // Both the OpenCV AAR and our CMake build provide libc++_shared.so.
            pickFirsts += "lib/*/libc++_shared.so"
        }
    }

    // F-Droid: don't embed the Google-signed dependency metadata blob in the APK/AAB.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

// Reproducible builds: AGP's compiled ART baseline profile (assets/dexopt/baseline.prof[m]) is not
// byte-stable across machines, so F-Droid's build never matched the signed GitHub APK. Don't
// generate or package it (the F-Droid-recommended workaround); costs a little first-launch speed.
tasks.whenTaskAdded {
    if (name.contains("ArtProfile")) enabled = false
}

// ONNX Runtime (MIT, Maven Central) runs Portrait's depth network (PortraitDepthNet.cpp). Its AAR
// has no prefab module, so its native library and C/C++ headers are unpacked into
// build/onnxruntime: CMake links against jni/<abi>/libonnxruntime.so and includes headers/ from
// there (inside the repo, so the reproducibility prefix map in CMakeLists.txt covers the path),
// and the library is packaged from there (sourceSets above). The AAR's Java API and its JNI
// wrapper (libonnxruntime4j_jni.so) are not used and not packaged.
val onnxRuntimeAar: Configuration by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val unpackOnnxRuntime by tasks.registering(Sync::class) {
    from({ zipTree(onnxRuntimeAar.singleFile) }) {
        include("headers/**", "jni/*/libonnxruntime.so")
    }
    into(layout.buildDirectory.dir("onnxruntime"))
}
tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake") ||
        (name.startsWith("merge") && name.endsWith("JniLibFolders"))
    ) {
        dependsOn(unpackOnnxRuntime)
    }
}

// "What's new" notification (WhatsNewNotifier): this version's fastlane changelog,
// fastlane/metadata/android/en-US/changelogs/<baseVersionCode>.txt, ships as the asset
// whatsnew/changelog.txt (WhatsNew.NOTES_ASSET) without a manual copy. Reproducible: the file's
// bytes are copied unchanged under a fixed name (no timestamps or paths), and AGP packages assets
// with fixed zip entry times. No file for this version = no asset (the app shows a generic line).
abstract class WhatsNewAssetTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val changelog: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        val source = changelog.files.firstOrNull { it.isFile } ?: return
        val target = File(out, "whatsnew/changelog.txt")
        target.parentFile.mkdirs()
        target.writeBytes(source.readBytes())
    }
}
val whatsNewAsset by tasks.registering(WhatsNewAssetTask::class) {
    changelog.from(rootProject.file("fastlane/metadata/android/en-US/changelogs/$baseVersionCode.txt"))
    outputDir.set(layout.buildDirectory.dir("generated/whatsnew"))
}
androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(whatsNewAsset, WhatsNewAssetTask::outputDir)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.datastore.preferences)

    // CameraX
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.video)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.camera.extensions)

    // OpenCV (Apache-2.0, Maven Central) - native code consumed via prefab
    implementation(libs.opencv)

    // ONNX Runtime (MIT, Maven Central) - only the AAR file, unpacked by unpackOnnxRuntime
    onnxRuntimeAar("${libs.onnxruntime.android.get()}@aar")

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}
