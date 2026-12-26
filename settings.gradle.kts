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

rootProject.name = "CamLink"

include(":app")
include(":uvc-kotlin")
project(":uvc-kotlin").projectDir = file("third_party/kotlin-uvc-camera/lib")
include(":usb-iso")
project(":usb-iso").projectDir = file("third_party/android-usb-iso/android/lib")
