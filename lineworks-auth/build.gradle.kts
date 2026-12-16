plugins {
    id("lineworks.java-library-conventions")
}

description = "LINE WORKS API 2.0 service account authentication (JWT, RS256, token cache)"

// No runtime dependencies: JDK APIs only (java.net.http, java.security)

tasks.jar {
    manifest {
        attributes("Automatic-Module-Name" to "io.github.jeongmu1.lineworks.auth")
    }
}
