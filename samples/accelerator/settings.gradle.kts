pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

val kapkVersion = providers.gradleProperty("kapkVersion")
val localCheck = providers.gradleProperty("kapkLocalCheck").isPresent

dependencyResolutionManagement {
    repositories {
        if (kapkVersion.isPresent) {
            exclusiveContent {
                forRepository {
                    if (localCheck) {
                        mavenLocal()
                    } else {
                        maven("https://maven.pkg.github.com/libchecker/kapk") {
                            name = "githubPackages"
                            credentials(PasswordCredentials::class)
                        }
                    }
                }
                filter { includeGroup("io.github.libchecker") }
            }
        }
        google()
        mavenCentral()
    }
}

if (!kapkVersion.isPresent) includeBuild("../..")
rootProject.name = "accelerator-check"
