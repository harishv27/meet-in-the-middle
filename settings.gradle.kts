// From the official Android quick start: https://developers.mappls.world/docs/sdk/android-quickstart
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository {
                maven {
                    name = "mappls"
                    url = uri("https://developers.mappls.world/maven/")
                }
            }
            filter {
                includeGroup("world.mappls")
            }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "meet-in-the-middle"
include(":app")
