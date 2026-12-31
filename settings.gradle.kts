pluginManagement {
    repositories {
        google()
        // 实测本地/共享出口直连 Maven Central 速度稳定；Google 镜像仅作回退（镜像大文件易长时间无响应）
        mavenCentral()
        maven("https://maven-central.storage-download.googleapis.com/maven2/") {
            name = "MavenCentralGoogleMirror"
        }
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // 实测本地/共享出口直连 Maven Central 速度稳定；Google 镜像仅作回退（镜像大文件易长时间无响应）
        mavenCentral()
        maven("https://maven-central.storage-download.googleapis.com/maven2/") {
            name = "MavenCentralGoogleMirror"
        }
    }
}

rootProject.name = "milanime"
include(":app")