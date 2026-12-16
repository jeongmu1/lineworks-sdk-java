rootProject.name = "lineworks-sdk-java"

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
    }
}

include("lineworks-auth")
// Remaining modules are added in order from week 2
// include("lineworks-client")
// include("lineworks-webhook")
// include("lineworks-spring-boot-starter")
// include("samples:demo-bot")
