plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.linkbridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.linkbridge"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        // 어느 빌드가 깔려 있는지 화면에서 구별하기 위한 짧은 커밋 번호(git이 없으면 "local").
        val buildId = runCatching {
            providers.exec { commandLine("git", "rev-parse", "--short", "HEAD") }.standardOutput.asText.get().trim()
        }.getOrDefault("local").ifEmpty { "local" }
        buildConfigField("String", "BUILD_ID", "\"$buildId\"")
    }

    // 시험 빌드의 서명 키를 저장소에 고정한다. CI가 빌드마다 새 키를 만들면 설치된 앱 위에 덮어쓰기가 거부되기 때문이다.
    // 디버그 전용 키(공개 가능, 배포용 아님). 배포 서명은 따로 만든다.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false // 1단계 뼈대: 릴리스 서명·축소는 배포 단계에서 정한다
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
    lint { abortOnError = false }
}

dependencies {
    implementation(project(":lbcore"))
    // TLS 1.3 exporter(규격 4.4)용 번들 Conscrypt. lbcore는 컴파일에만 uber를 참조한다.
    implementation("org.conscrypt:conscrypt-android:2.10.0")
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.10.1")
    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation(kotlin("test"))
}
