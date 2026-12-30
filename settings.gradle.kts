pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google(); mavenCentral()
        listOf("sesl-androidx", "sesl-material-components-android").forEach { registry ->
            maven {
                url = uri("https://maven.pkg.github.com/tribalfs/$registry")
                credentials {
                    username = System.getenv("GH_USERNAME") ?: "danielecamnasio"
                    password = System.getenv("GH_ACCESS_TOKEN")
                }
                content { includeGroupByRegex("sesl[.].*") }
            }
        }
    }
}
rootProject.name = "calendar-next"
include(":app")
