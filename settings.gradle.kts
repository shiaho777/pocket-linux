pluginManagement {
    repositories {
        // 原始仓库优先（网络可用时更稳定）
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
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "PocketLinux"

include(":app")
include(":terminal")
include(":x11-server")
