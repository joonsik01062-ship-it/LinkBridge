# 릴리스(축소) 빌드용 규칙. 실기기 미검증.

# 번들 Conscrypt: JNI·리플렉션으로 내부 클래스를 부른다(TLS 1.3 exporter, ALPN).
-keep class org.conscrypt.** { *; }
-keepclassmembers class org.conscrypt.** { native <methods>; }
-dontwarn org.conscrypt.**

# JNI(네이티브) 메서드 이름은 바꾸지 않는다.
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }

# lbcore의 TLS 코드는 Conscrypt를 리플렉션으로 설치·호출한다.
-keep class app.linkbridge.core.tls.** { *; }

# Compose: 런타임이 쓰는 어노테이션·시그니처 정보 유지(라이브러리가 자체 규칙도 제공).
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod, RuntimeVisibleAnnotations
-keep class androidx.compose.runtime.** { *; }
-dontwarn androidx.compose.**

# Kotlin 메타데이터(리플렉션) 유지
-keep class kotlin.Metadata { *; }
-dontwarn kotlin.**

# 시스템·테스트용 선택 클래스 경고 무시
-dontwarn javax.naming.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# 도넛 다이얼: 다른 기능 화면(화면 나누기·웹 조작)을 이름으로 찾아 intent()를 부른다.
-keep class app.linkbridge.LayoutActivity { *; }
-keep class app.linkbridge.LayoutActivity$Companion { *; }
-keep class app.linkbridge.WebControlActivity { *; }
-keep class app.linkbridge.WebControlActivity$Companion { *; }
-keep class app.linkbridge.TouchpadActivity { *; }
-keep class app.linkbridge.TouchpadActivity$Companion { *; }
-keep class app.linkbridge.HoloActivity { *; }
-keep class app.linkbridge.HoloActivity$Companion { *; }
-keep class app.linkbridge.VoiceActivity { *; }
-keep class app.linkbridge.VoiceActivity$Companion { *; }
# 같은 이유로 링(RingCatalog.CLS_*)·도구 목록(ControlTools)이 이름으로 여는 나머지 화면도 지킨다(ProguardKeepTest 가 누락을 검사한다).
-keep class app.linkbridge.CmdActivity { *; }
-keep class app.linkbridge.CmdActivity$Companion { *; }
-keep class app.linkbridge.WindowsActivity { *; }
-keep class app.linkbridge.WindowsActivity$Companion { *; }
-keep class app.linkbridge.ScreenViewerActivity { *; }
-keep class app.linkbridge.ScreenViewerActivity$Companion { *; }
-keep class app.linkbridge.ui.future.FxActivity { *; }
-keep class app.linkbridge.ui.future.FxActivity$Companion { *; }

# 제작-카메라: MediaPipe tasks-vision(JNI·protobuf 리플렉션)·ML Kit·CameraX. 실기기 미검증.
-keep class com.google.mediapipe.** { *; }
-keep class com.google.protobuf.** { *; }
-dontwarn com.google.mediapipe.**
-dontwarn com.google.protobuf.**
-dontwarn javax.lang.model.**
-dontwarn autovalue.shaded.**
-dontwarn com.google.auto.value.**
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**
-keep class androidx.camera.** { *; }
-dontwarn androidx.camera.**

# 폰 안의 AI 실행 도구(LiteRT-LM): 네이티브가 클래스·메서드를 이름으로 부른다. 릴리스 빌드에서는 아직 돌려 보지 못했다.
-keep class com.google.ai.edge.litertlm.** { *; }
-dontwarn com.google.ai.edge.litertlm.**

# Vosk 는 JNA 로 네이티브를 이름으로 부른다. 릴리스 빌드에서는 돌려 보지 못했다.
-keep class org.vosk.** { *; }
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { public *; }
-dontwarn java.awt.**
