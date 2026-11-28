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
        // 本机离线补包：外网极慢，只有这几个 artifact 不在主缓存里，
        // 从本地 Maven 目录读，避免 Gradle 反复走网络解析。
        maven { url = uri(".local-maven") }
        google()
        mavenCentral()
    }
}
rootProject.name = "dsh-android"
include(":app")
