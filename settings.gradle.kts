pluginManagement {
    repositories {
        google()
        // Google's mirror of Maven Central, tried first: Maven Central rate-limits (HTTP 429)
        // the shared IP addresses of GitHub's runners. mavenCentral() stays as a fallback.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Google's mirror of Maven Central, tried first: Maven Central rate-limits (HTTP 429)
        // the shared IP addresses of GitHub's runners. mavenCentral() stays as a fallback.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

rootProject.name = "mega-client"
include(":app", ":mega-sdk")
