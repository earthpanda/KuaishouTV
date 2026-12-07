pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository {
                maven {
                    name = "playbackDistribution"
                    url = uri(providers.gradleProperty("playbackMavenRepository").getOrElse("../build/repository"))
                }
            }
            filter { includeModule("com.ai.media", "playback-android") }
        }
        google()
        mavenCentral()
    }
}
rootProject.name = "PlaybackMavenSample"
include(":app")
