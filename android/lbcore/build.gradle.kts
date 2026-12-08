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
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = false
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
