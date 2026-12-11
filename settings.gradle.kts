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
        // JitPack is trusted ONLY for the TDLib group (it is a third-party prebuilt native library).
        exclusiveContent {
            forRepository { maven { url = uri("https://jitpack.io") } }
            filter { includeGroup("com.github.tdlibx") }
        }
    }
}

rootProject.name = "DailyGroupMessenger"
include(":app")
include(":bot-runtime-api", ":bot-runtime")
project(":bot-runtime-api").projectDir = file("bot-hosting-runtime/bot-runtime-api")
project(":bot-runtime").projectDir = file("bot-hosting-runtime/bot-runtime")
