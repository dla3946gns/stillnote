pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "StillnoteMobile"
include(":shared", ":androidApp")

// Opt-in only: do not resolve experimental ML Kit dependencies for normal builds.
if (providers.gradleProperty("enableAiLab").orNull == "true") {
    include(":androidAiLab")
}
