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
        // Google's mirror of Maven Central: not rate-limited like repo.maven.apache.org.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        // Onyx BOOX SDK (pen, device). Only the com.onyx group is fetched from here.
        maven("https://repo.boox.com/repository/maven-public/") {
            content {
                includeGroupByRegex("com\\.onyx.*")
                includeGroup("pub.devrel") // easypermissions, a transitive Onyx dependency gone from Maven Central
            }
        }
    }
}

rootProject.name = "boox-noter"
include(":core", ":app")
