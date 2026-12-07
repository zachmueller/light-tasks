pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven {
            name = "JitPack"
            url = uri("https://jitpack.io")
        }
    }
}

rootProject.name = "light-tasks"

includeBuild("plugin")

include(":lint-rules")

include(":sdk:shared")

include(":sdk:ui")

include(":sdk:client")

include(":tool")
