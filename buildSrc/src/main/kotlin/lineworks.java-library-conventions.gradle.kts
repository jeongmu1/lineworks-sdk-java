// 모든 라이브러리 모듈(auth, client, webhook, starter)이 공유하는 빌드 규칙
plugins {
    `java-library`
    groovy // Spock 테스트(src/test/groovy) 컴파일용
    id("com.diffplug.spotless")
    jacoco
}

group = "io.github.jeongmu1"
version = "0.1.0-SNAPSHOT"

java {
    withSourcesJar()
    withJavadocJar()
}

// 빌드는 JDK 21 이상에서 해도 되지만, 산출물은 Java 17 사용자도 쓸 수 있게 맞춘다
tasks.withType<JavaCompile>().configureEach {
    options.release = 17
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-serial"))
}

tasks.withType<GroovyCompile>().configureEach {
    options.encoding = "UTF-8"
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
