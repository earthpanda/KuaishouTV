plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("maven-publish")
}

group = "com.ai.media"
version = providers.gradleProperty("sdkPublicationVersion").getOrElse("0.1.1")
val upstream = rootProject.layout.projectDirectory.dir(".upstream")
val gstreamerRoot = providers.gradleProperty("gstreamerAndroidRoot").orNull?.let { rootProject.file(it) }
    ?: upstream.dir("android").asFile
val smbEnabled = providers.gradleProperty("playbackSmbEnabled").map { it.equals("true", ignoreCase = true) }.orElse(true)
require(smbEnabled.get()) { "SMB support is required in every PlaybackSDK build." }

android {
    namespace = "com.ai.playback"
    compileSdk = 35
    ndkVersion = "29.0.14206865"
    defaultConfig {
        minSdk = 26
        buildConfigField("boolean", "SMB_ENABLED", smbEnabled.get().toString())
        consumerProguardFiles("consumer-rules.pro")
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        externalNativeBuild {
            ndkBuild {
                arguments += listOf(
                    "PLAYBACK_SMB_ENABLED=${if (smbEnabled.get()) 1 else 0}",
                    "GSTREAMER_ROOT_ANDROID=${gstreamerRoot.invariantSeparatorsPath}",
                    // Clang writes forward-slash targets in .d files. AGP's Windows
                    // defaults use backslashes, creating different Make targets and
                    // silently ignoring changes to included upstream C/header files.
                    // Supply matching paths before ndk-build creates its module graph.
                    "NDK_OUT=${layout.buildDirectory.dir("intermediates/playback-ndk/${if (smbEnabled.get()) "smb" else "standard"}/obj").get().asFile.invariantSeparatorsPath}/$(NDK_DEBUG)",
                    "NDK_LIBS_OUT=${layout.buildDirectory.dir("intermediates/playback-ndk/${if (smbEnabled.get()) "smb" else "standard"}/lib").get().asFile.invariantSeparatorsPath}/$(NDK_DEBUG)",
                    // Upstream defaults to a relative output path, which AGP cannot resolve.
                    // A make command-line override is retained by its := assignment and keeps
                    // debug/release and ABI outputs separate without modifying upstream files.
                    "GSTREAMER_BUILD_DIR=${layout.buildDirectory.dir("generated/gstreamer").get().asFile.invariantSeparatorsPath}/$(NDK_DEBUG)/$(TARGET_ARCH_ABI)",
                    // Debug/release native tasks may run together; their upstream copy targets
                    // must not overwrite the same Java/certificate file on Windows.
                    "GSTREAMER_JAVA_SRC_DIR=${layout.buildDirectory.dir("generated/ndkJava").get().asFile.invariantSeparatorsPath}/$(NDK_DEBUG)/$(TARGET_ARCH_ABI)",
                    "GSTREAMER_ASSETS_DIR=${layout.buildDirectory.dir("generated/ndkAssets").get().asFile.invariantSeparatorsPath}/$(NDK_DEBUG)/$(TARGET_ARCH_ABI)"
                )
            }
        }
    }
    buildFeatures { buildConfig = true }
    sourceSets["main"].java.srcDir(upstream.dir("java"))
    sourceSets["main"].assets.srcDir(upstream.dir("assets"))
    if (smbEnabled.get()) sourceSets["main"].assets.srcDir("src/smb/assets")
    externalNativeBuild { ndkBuild { path = file("src/main/cpp/Android.mk") } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    publishing { singleVariant("release") { withSourcesJar() } }
}
kotlin { jvmToolchain(17) }
dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    testImplementation("junit:junit:4.13.2")
}
afterEvaluate {
    publishing {
        publications {
            register<MavenPublication>("release") {
                from(components["release"])
                artifactId = "playback-android"
                pom {
                    name.set("Playback Android SDK")
                    description.set("Source-controlled GStreamer playback and native frame processing")
                }
            }
        }
        repositories { maven { name = "localSdk"; url = rootProject.layout.buildDirectory.dir("repository").get().asFile.toURI() } }
    }
}
