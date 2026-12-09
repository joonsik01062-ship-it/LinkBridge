plugins {
    id("org.jetbrains.kotlin.jvm")
}

// JDK 21로 빌드하되 안드로이드 앱(Java 17)과 맞추려고 바이트코드 대상을 17로 고정한다.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    // Conscrypt API(TLS 1.3 exporter)만 컴파일에 쓴다. 실행 시에는 앱이 conscrypt-android를 번들하고(app/build.gradle.kts),
    // JVM 단위 테스트는 아래 uber를 쓴다. 두 아티팩트의 org.conscrypt.Conscrypt API는 같다. 버전 근거는 OPEN_QUESTIONS 참고.
    compileOnly("org.conscrypt:conscrypt-openjdk-uber:2.10.0")
    testImplementation("org.conscrypt:conscrypt-openjdk-uber:2.10.0")
    testImplementation(kotlin("test"))
    // 테스트 벡터(JSON) 읽기 전용. 제품 코드에는 포함되지 않는다.
    testImplementation("org.json:json:20240303")
}

tasks.test {
    useJUnit()
    // 공유 테스트 벡터 위치(core/tests/vectors). 규격 부록 C.
    systemProperty(
        "lb.vectors",
        rootProject.projectDir.parentFile.resolve("core/tests/vectors").absolutePath,
    )
    // 보안 규칙 파일(firebase/database.rules.json): 중계 클라이언트가 쓰는 모든 노드가 이 규칙을 만족하는지 시험한다.
    systemProperty("lb.rules", rootProject.projectDir.parentFile.resolve("firebase").absolutePath)
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = false
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
