import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val playbackVersion = providers.gradleProperty("playbackSdkVersion").getOrElse("0.1.1")
val sessionCacheProbe = providers.gradleProperty("sampleSessionCacheProbe").map(String::toBoolean).getOrElse(false)
android {
    namespace = "com.ai.playback.sample"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.ai.playback.sample"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "com.ai.playback.sample.test.SampleInstrumentation"
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            // This installable verification example uses the local debug key, never a production key.
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            if (sessionCacheProbe) proguardFiles("session-cache-probe.pro")
        }
    }
    testBuildType = providers.gradleProperty("sampleTestBuildType").getOrElse("debug")
    sourceSets["androidTest"].assets.srcDir(layout.buildDirectory.dir("generated/smokeAssets"))
    if (sessionCacheProbe) sourceSets["main"].java.srcDir("src/sessionCacheProbe/java")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation("com.ai.media:playback-android:$playbackVersion")
}

// Write the resolver's actual artifacts, rather than inferring consumption from build success.
tasks.register("verifySdkDistribution") {
    doLast {
        val report = layout.buildDirectory.dir("reports/sdk-distribution").get().asFile
        report.mkdirs()
        for (variant in listOf("debug", "release")) {
            val configuration = configurations.getByName("${variant}RuntimeClasspath")
            val components = configuration.incoming.resolutionResult.allComponents
            val root = configuration.incoming.resolutionResult.rootComponent.get().id
            check(components.none { it.id is ProjectComponentIdentifier && it.id != root }) {
                "Sample dependencies must be published modules, not other projects."
            }
            val artifacts = configuration.incoming.artifacts.artifacts
            val sdk = artifacts.single { artifact ->
                (artifact.id.componentIdentifier as? ModuleComponentIdentifier)?.let {
                    it.group == "com.ai.media" && it.module == "playback-android" && it.version == playbackVersion
                } == true
            }
            check(sdk.file.extension == "aar") { "Expected the Maven AAR" }
            val lines = artifacts.sortedBy { it.id.componentIdentifier.displayName }.map {
                "${it.id.componentIdentifier.displayName}\t${it.file.absolutePath}"
            }
            report.resolve("$variant.tsv").writeText(lines.joinToString("\n", postfix = "\n"))
            println("$variant consumes ${sdk.id.componentIdentifier}: ${sdk.file}")
        }
    }
}
