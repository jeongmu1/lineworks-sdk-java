rootProject.name = "lineworks-sdk-java"

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
    }
}

include("lineworks-auth")
// 2주차 이후 순서대로 추가
// include("lineworks-client")
// include("lineworks-webhook")
// include("lineworks-spring-boot-starter")
// include("samples:demo-bot")
