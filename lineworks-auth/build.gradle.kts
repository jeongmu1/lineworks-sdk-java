plugins {
    id("lineworks.java-library-conventions")
}

description = "LINE WORKS API 2.0 service account authentication (JWT, RS256, token cache)"

// 런타임 의존성 없음: JDK 표준 API(java.net.http, java.security)만 사용

tasks.jar {
    manifest {
        attributes("Automatic-Module-Name" to "io.github.jeongmu1.lineworks.auth")
    }
}
