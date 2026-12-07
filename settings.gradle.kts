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
        mavenCentral()
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/central")
        google()
    }
}

rootProject.name = "KuaishouTV"
include(":app")

// Always build the playback SDK from its source checkout. Override the path with
// -PplaybackSdkDir when the two repositories are not siblings.
val playbackSdkDir = file(providers.gradleProperty("playbackSdkDir").orElse("../PlaybackSDK").get())
require(playbackSdkDir.resolve("settings.gradle.kts").isFile) {
    "PlaybackSDK source not found at $playbackSdkDir; set -PplaybackSdkDir to its checkout"
}
includeBuild(playbackSdkDir) {
    dependencySubstitution {
        substitute(module("com.ai.media:playback-android")).using(project(":android"))
    }
}
