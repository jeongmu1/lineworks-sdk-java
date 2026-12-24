// Build conventions shared by all library modules (auth, client, webhook, starter)
plugins {
    `java-library`
    groovy // Compiles Spock tests (src/test/groovy)
    id("com.diffplug.spotless")
    jacoco
}

group = "io.github.jeongmu1"
version = "0.1.0-SNAPSHOT"

java {
    withSourcesJar()
    withJavadocJar()
}

// Build may run on JDK 21+, but output targets Java 17 consumers
tasks.withType<JavaCompile>().configureEach {
    options.release = 17
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-serial"))
}

tasks.withType<GroovyCompile>().configureEach {
    options.encoding = "UTF-8"
}

// Apache-2.0 section 4(a): every redistributed jar (classes, sources, javadoc) carries a copy of the license
val licenseFile = rootProject.layout.projectDirectory.file("LICENSE")
tasks.withType<Jar>().configureEach {
    from(licenseFile) {
        into("META-INF")
    }
}

val libs = the<VersionCatalogsExtension>().named("libs")

spotless {
    java {
        palantirJavaFormat(libs.findVersion("palantir-java-format").get().requiredVersion)
    }
}

dependencies {
    testImplementation(platform(libs.findLibrary("spock-bom").get()))
    testImplementation(libs.findLibrary("spock-core").get())
    testRuntimeOnly(platform(libs.findLibrary("junit-bom").get()))
    testRuntimeOnly(libs.findLibrary("junit-platform-launcher").get())
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    finalizedBy(tasks.jacocoTestReport)
}

tasks.jacocoTestReport {
    reports {
        xml.required = true
        html.required = true
    }
}
