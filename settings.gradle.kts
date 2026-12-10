pluginManagement {
    repositories {
        mavenCentral()
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/central")
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        google()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository {
                maven {
                    name = "playbackSdkBundled"
                    url = uri("sdk-maven")
                }
            }
            filter { includeGroup("com.ai.media") }
        }
        mavenCentral()
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/central")
        google()
    }
}

rootProject.name = "KuaishouTV"
include(":app", ":player", ":player-host")

// Use the local source checkout when available; otherwise use the bundled SDK publication.
val playbackSdkDir = file(providers.gradleProperty("playbackSdkDir").orElse("../PlaybackSDK").get())
if (playbackSdkDir.resolve("settings.gradle.kts").isFile) {
    includeBuild(playbackSdkDir) {
        dependencySubstitution {
            substitute(module("com.ai.media:playback-android")).using(project(":android"))
        }
    }
}
