pluginManagement {
    repositories {
        google()
        // Maven Central 对部分共享 CI 出口会持续返回 429，优先使用 Google 官方 Maven Central 镜像
        maven("https://maven-central.storage-download.googleapis.com/maven2/") {
            name = "MavenCentralGoogleMirror"
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Maven Central 对部分共享 CI 出口会持续返回 429，优先使用 Google 官方 Maven Central 镜像
        maven("https://maven-central.storage-download.googleapis.com/maven2/") {
            name = "MavenCentralGoogleMirror"
        }
        mavenCentral()
    }
}

rootProject.name = "milanime"
include(":app")