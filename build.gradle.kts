plugins {
    alias(libs.plugins.sonarqube)
}

sonar {
    properties {
        property("sonar.host.url", "https://sonarcloud.io")
        property("sonar.organization", "jeongmu1")
        property("sonar.projectKey", "jeongmu1_lineworks-sdk-java")
    }
}
