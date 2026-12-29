// 앱이 쓰는 실행 도구·지시문·다듬기로 a.json, c.json 을 물어보는 시험 도구. 앱에는 들어가지 않는다. 돌리는 법: .github/workflows/talk-ai.yml
plugins { application }
repositories { google(); mavenCentral() }
dependencies {
    // 앱의 litertlm-android 와 같은 판(android/app/build.gradle.kts).
    implementation("com.google.ai.edge.litertlm:litertlm-jvm:0.19.1")
    implementation(files("../../android/lbcore/build/libs/lbcore.jar"))
}
sourceSets.main { java { setSrcDirs(listOf("src", "../../android/app/src/main/java")) } }
application { mainClass = "Talk" }
