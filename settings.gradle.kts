pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "VoxFigura-Android"

include(":app")
include(":core:domain")
include(":core:design")
include(":core:assets")
include(":core:g2p")
include(":core:native-dsp")
include(":core:engine")
include(":core:server")
include(":core:tract2d")
include(":feature:synth")
include(":feature:ipa")
include(":feature:lexicon")
include(":feature:mirror")
