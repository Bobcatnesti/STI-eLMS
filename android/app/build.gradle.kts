plugins {
    id("com.android.application")
}

// The desktop-JVM store check (tools/storecheck) runs on a full JVM, so it
// needs the complete zstd-jni jar (which ships the host's native library);
// the app itself uses the Android AAR with the device ABIs.
val storeCheckRuntime by configurations.creating

// 1.5.7-12 is the newest release whose AAR still supports compileSdk 35
// (later ones require 37, which this AGP 8.7.3 project cannot target).
val zstdJniVersion = "1.5.7-12"

dependencies {
    implementation("com.github.luben:zstd-jni:$zstdJniVersion@aar")
    storeCheckRuntime("com.github.luben:zstd-jni:$zstdJniVersion")
}

/**
 * Stages the trained dictionary from the repo root into a per-variant assets
 * directory, so the APK ships it without a second copy in the source tree.
 */
abstract class StageElmsDictionary : DefaultTask() {
    @get:InputFile
    abstract val dictionary: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun stage() {
        val output = outputDirectory.get().asFile
        output.mkdirs()
        dictionary.get().asFile.copyTo(File(output, "elms-dict.zstd"), overwrite = true)
    }
}

androidComponents {
    onVariants { variant ->
        val stage = tasks.register<StageElmsDictionary>(
            "stage${variant.name.replaceFirstChar { it.uppercase() }}ElmsDictionary") {
            dictionary.set(rootProject.layout.projectDirectory.file("../assets/elms-dict.zstd"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(
            stage, StageElmsDictionary::outputDirectory)
    }
}

val copyStoreCheckRuntime by tasks.registering(Copy::class) {
    from(storeCheckRuntime)
    into(layout.buildDirectory.dir("storecheck-libs"))
}

android {
    buildFeatures {
        buildConfig = true
    }

    namespace = "ph.sti.elmscache"
    compileSdk = 35

    defaultConfig {
        applicationId = "ph.sti.elmscache"
        minSdk = 21
        targetSdk = 34
        // CI injects the release version so the update checker compares against
        // the exact version published in GitHub Releases.
        versionCode = (project.findProperty("appVersionCode") as String?)?.toInt() ?: 1
        versionName = project.findProperty("appVersionName") as String? ?: "0.0.0-dev"
        buildConfigField("String", "UPDATE_REPOSITORY", "\"Bobcatnesti/STI-eLMS\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Personal-use APK: sign the release build with the debug key so it installs directly.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }
}
