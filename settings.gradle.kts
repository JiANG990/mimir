import org.gradle.api.initialization.resolve.RepositoriesMode

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    // 依赖仓库只在根工程声明，子工程不允许私自添加
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // libsu（Root 后端）发布在 JitPack
        maven("https://jitpack.io")
    }
}

rootProject.name = "mcp-gateway"
include(":app")
