// Build conventions shared by all library modules (auth, client, webhook, starter)
import com.vanniktech.maven.publish.JavaLibrary
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.SourcesJar

plugins {
    `java-library`
    groovy // Compiles Spock tests (src/test/groovy)
    id("com.diffplug.spotless")
    jacoco
    id("com.vanniktech.maven.publish")
}

group = "io.github.jeongmu1"
// Releases pass -Pversion=<tag without the leading v>; everything else builds a snapshot
if (version == Project.DEFAULT_VERSION) {
    version = "0.0.1-SNAPSHOT"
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
tasks.withType<org.gradle.jvm.tasks.Jar>().configureEach {
    from(licenseFile) {
        into("META-INF")
    }
}

mavenPublishing {
    configure(JavaLibrary(javadocJar = JavadocJar.Javadoc(), sourcesJar = SourcesJar.Sources()))
    // Uploads to the Central Portal; the deployment is published by hand after checking it there
    publishToMavenCentral(automaticRelease = false)
    // Signs only when a key is given (release job); local and PR builds stay unsigned
    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }
    pom {
        name = project.name
        description = provider { project.description }
        url = "https://github.com/jeongmu1/lineworks-sdk-java"
        inceptionYear = "2026"
        licenses {
            license {
                name = "Apache-2.0"
                url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
                distribution = "repo"
            }
        }
        developers {
            developer {
                id = "jeongmu1"
                name = "Jeongmu"
                url = "https://github.com/jeongmu1"
            }
        }
        scm {
            url = "https://github.com/jeongmu1/lineworks-sdk-java"
            connection = "scm:git:https://github.com/jeongmu1/lineworks-sdk-java.git"
            developerConnection = "scm:git:ssh://git@github.com/jeongmu1/lineworks-sdk-java.git"
        }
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
