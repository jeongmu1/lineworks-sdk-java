plugins {
    `kotlin-dsl`
}

repositories {
    gradlePluginPortal()
    mavenCentral()
}

dependencies {
    implementation(libs.spotless.gradle.plugin)
    implementation(libs.maven.publish.gradle.plugin)
}
