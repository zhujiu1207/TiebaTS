pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
    plugins {
        // AGP 9 内置 Kotlin，编译器版本随 Android 插件管理。
        id("com.android.application") version "9.5.3"
        id("com.android.library") version "9.5.3"
        // KSP 插件声明已删(2026-12-07 审查清理): Room 移除后全工程无 ksp() 用法
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://api.xposed.info/") }
    }
}
// ASCII 项目名：与仓库名一致；GBK 控制台下中文项目名显示为乱码，
// 部分工具链日志路径拼接对非 ASCII 敏感（教训见 gradle.properties 顶部注释）
rootProject.name = "TiebaTS"
include(":app")
