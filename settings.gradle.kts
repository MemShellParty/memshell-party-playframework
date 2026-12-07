pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // Released host SDK, shelltools and third-party dependencies.
        mavenCentral {
            mavenContent { releasesOnly() }
        }
    }
}

rootProject.name = "memshell-party-playframework"

include("plugin")
include("range-playframework2")
include("range-playframework3")
include("range-playframework2-netty")
include("range-playframework3-netty")
include("integration-test")
