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
        // CI는 빌드마다 번호를 올린다(GitHub 실행 번호). 내 컴퓨터에서 만들면 1.
        val buildNumber = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull?.toIntOrNull() ?: 1
        versionCode = buildNumber
        versionName = "0.1.$buildNumber"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // 어느 빌드가 깔려 있는지 화면에서 구별하기 위한 짧은 커밋 번호(git이 없으면 "local").
        val buildId = runCatching {
            providers.exec { commandLine("git", "rev-parse", "--short", "HEAD") }.standardOutput.asText.get().trim()
        }.getOrDefault("local").ifEmpty { "local" }
        buildConfigField("String", "BUILD_ID", "\"0.1.$buildNumber · $buildId\"")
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

    // 릴리스 서명 키는 저장소에 두지 않는다. 필요할 때만 -Plb.release.storeFile=... -Plb.release.storePassword=...
    // -Plb.release.keyAlias=... -Plb.release.keyPassword=... 로 넘긴다. debug.keystore(공개 키)로는 릴리스에 서명할 수 없다.
    val relStore = providers.gradleProperty("lb.release.storeFile").orNull
    if (relStore != null) {
        val f = file(relStore)
        if (f.name == "debug.keystore" || f.canonicalFile == file("debug.keystore").canonicalFile) {
            throw GradleException("릴리스는 debug.keystore로 서명할 수 없어요. 별도 키를 -Plb.release.storeFile 로 지정하세요.")
        }
        signingConfigs.create("release") {
            storeFile = f
            storePassword = providers.gradleProperty("lb.release.storePassword").orNull
            keyAlias = providers.gradleProperty("lb.release.keyAlias").orNull
            keyPassword = providers.gradleProperty("lb.release.keyPassword").orNull
        }
    }

    buildTypes {
        debug {
            // 갤럭시(arm64) 전용: CameraX·ML 네이티브 라이브러리가 모든 ABI로 들어가 용량이 커지는 것을 막는다.
            ndk { abiFilters += "arm64-v8a" }
            // CI 에뮬레이터(x86_64)에서 화면 점검 시험을 돌릴 때만 넣는다(-Plb.ci.x86=true). 배포하는 APK 에는 넣지 않는다.
            if (providers.gradleProperty("lb.ci.x86").isPresent) ndk { abiFilters += "x86_64" }
        }
        release {
            // 미검증: 릴리스 APK(축소·arm64 전용)는 실기기에서 실행해 보지 않았다.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            ndk { abiFilters += "arm64-v8a" }
            // 키 속성이 없으면 서명 없는 APK가 나온다(그대로는 설치 불가).
            signingConfig = signingConfigs.findByName("release")
        }
    }
    // 어떤 경로로든 release가 debug 서명 설정을 가리키면 빌드를 막는다.
    afterEvaluate {
        if (buildTypes.getByName("release").signingConfig == signingConfigs.getByName("debug")) {
            throw GradleException("release 빌드 타입이 debug 서명 설정을 쓰고 있어요. 별도 릴리스 키를 쓰세요.")
        }
    }
    sourceSets.getByName("androidTest").java.srcDir("../lbcore/src/say/kotlin")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    // .task/.tflite 모델은 이미 압축된 형식이라 다시 압축하지 않는다(MediaPipe가 asset을 mmap으로 읽는다).
    androidResources { noCompress += listOf("task", "tflite") }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
    lint { abortOnError = false }
}

// 이지스의 대답(대화하는 머리): 저장소의 한 파일(aegis/brain)을 빌드할 때 그대로 넣는다. 여기에 따로 베껴 두지 않는다.
abstract class CopyBrain : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val from: RegularFileProperty
    @get:OutputDirectory abstract val into: DirectoryProperty
    @TaskAction fun copy() { from.get().asFile.copyTo(into.file("aegis-brain.js").get().asFile, overwrite = true) }
}
val copyBrain = tasks.register<CopyBrain>("copyBrain") { from.set(rootProject.file("../aegis/brain/aegis-brain.js")) }
androidComponents { onVariants { it.sources.assets?.addGeneratedSourceDirectory(copyBrain, CopyBrain::into) } }

// 자바 컴파일러에만 보이는 부품.
val forJava: Configuration = configurations.create("forJava") { isTransitive = false; isCanBeConsumed = false }
dependencies {
    implementation(project(":lbcore"))
    // 말하는 중 "이지스"만 듣는 엔진(Vosk, Apache-2.0). 모델은 APK에 넣지 않고 사용자가 단추를 눌러 받는다.
    implementation("com.alphacephei:vosk-android:0.3.75@aar")
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    // TLS 1.3 exporter(규격 4.4)용 번들 Conscrypt. lbcore는 컴파일에만 uber를 참조한다.
    implementation("org.conscrypt:conscrypt-android:2.10.0")
    // QR 스캔(규격 4.3): Google 코드 스캐너. 카메라 권한이 필요 없다(스캔 화면은 Google Play 서비스가 연다).
    // 안내: 기기에 Play 서비스가 없거나 모듈이 아직 내려받아지지 않았으면 실패하므로 앱은 코드 직접 입력으로 안내한다.
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    // 제작-카메라: CameraX(카메라 층) + ML Kit 글자·자세(번들 모델) + MediaPipe 손·분할·임베딩(assets/models)
    val camerax = "1.4.2"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
    implementation("com.google.mlkit:pose-detection:18.0.0-beta5")
    implementation("com.google.mediapipe:tasks-vision:0.10.21")
    // 폰에 들어 있는 AI를 쓸 수 있는지 확인(설정 화면의 버튼을 눌렀을 때만 부른다)
    implementation("com.google.mlkit:genai-prompt:1.0.0")
    // 0.20.0부터는 자바 25로 만들어져 지금 빌드 도구(AGP 8.10)가 앱에 넣지 못한다. 0.19.1은 자바 21로 만들어져 빌드에 JDK 21이 필요하다.
    val litertlm = "com.google.ai.edge.litertlm:litertlm-android:0.19.1"
    // 받아서 쓰는 AI(Gemma 4 E2B)를 폰 안에서 돌리는 구글의 실행 도구(Apache-2.0). Kotlin 2.4로 만들어져 우리 컴파일러(2.1)가 읽지 못하므로
    // Kotlin 쪽에는 보이지 않게 하고 자바 파일 하나(PhoneModel.java)에서만 부른다(아래 forJava).
    // 앱에는 새 Kotlin 라이브러리(2.4)가 들어가지만 컴파일은 지금 것(2.1.21)으로 한다(아래 oldKotlin).
    forJava(litertlm)
    runtimeOnly(litertlm)
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.10.1")
    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation(kotlin("test"))
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation(kotlin("test"))
}

// litertlm 이 데려오는 새 Kotlin 라이브러리는 실행할 때만 쓴다. 새 라이브러리는 옛것으로 컴파일한 코드를 그대로 돌린다.
val oldKotlin = arrayOf("org.jetbrains.kotlin:kotlin-stdlib:2.1.21") +
    listOf("bom", "core", "core-jvm", "android", "guava").map { "org.jetbrains.kotlinx:kotlinx-coroutines-$it:1.7.3" }
configurations.matching { it.name.endsWith("CompileClasspath") }.configureEach { resolutionStrategy.force(*oldKotlin) }
val javaJars = forJava.incoming.artifactView { attributes.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "android-classes-jar") }.files
tasks.withType<JavaCompile>().configureEach {
    if (!name.matches(Regex("compile(Debug|Release)JavaWithJavac"))) return@configureEach
    inputs.files(javaJars)
    doFirst { classpath += javaJars }
}

/** litertlm 이 데려오는 라이선스 글을 앱 안(assets/licenses)에 넣는다. */
abstract class CopyNotices @Inject constructor(private val zips: ArchiveOperations, private val files: FileSystemOperations) : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.NONE) abstract val from: ConfigurableFileCollection
    @get:OutputDirectory abstract val into: DirectoryProperty
    @TaskAction fun copy() {
        files.sync { from(this@CopyNotices.from.map { zips.zipTree(it) }) { include("LICENSE*", "THIRD_PARTY_NOTICE*") }; into(this@CopyNotices.into.dir("licenses/litertlm")); includeEmptyDirs = false }
    }
}
val copyNotices = tasks.register<CopyNotices>("copyNotices") { from.from(forJava) }
androidComponents { onVariants { it.sources.assets?.addGeneratedSourceDirectory(copyNotices, CopyNotices::into) } }
