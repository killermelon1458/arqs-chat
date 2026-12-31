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
        providers.gradleProperty("arqsMaven").orNull?.let { path ->
            exclusiveContent {
                forRepository { maven { url = uri(path) } }
                filter {
                    includeGroup("us.voidpoint.arqs")
                    includeGroup("tacr")
                }
            }
        }
        google()
        mavenCentral()
    }
}
rootProject.name = "arqs-chat"
include(":contract", ":core", ":files", ":android-runtime", ":app")
