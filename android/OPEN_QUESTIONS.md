# android/ 열린 질문과 미검증 항목 (제작 부서, 1단계 뼈대)

범례: [규격] 규격이 모호하거나 어긋남 / [실기기] 실기기에서만 확인 가능(이번 단계 코드는 빌드·JVM 시험만 통과, **실기기 미검증**) / [후순위] 일부러 미룸

## [규격] 규격·벡터 관련
1. **SAS·서명 대상의 `role` 문자열 인코딩**: 4.4는 `lp(role)`에 `"new"`/`"existing"`(ASCII)로 적었고 TV-08도 같다. 구현은 따른다. 이상 없음(확인용 기록).
2. **TV-06 `commit_cases`의 3번째 사례(`commit_bound_to_existing_key`)**: 커밋값은 다른 SPKI로 만든 것이고 검증은 다른 SPKI로 한다(기대 `false`). 그래서 "커밋 재계산값 == commit_hex"는 `expect_valid=true`인 사례에만 단언한다. 벡터 설명(`description`)에 이 구조가 적혀 있지 않아 추측으로 처리했다 → 벡터 생성기 쪽에 한 줄 주석을 요청한다.
3. **TV-02의 "인증 후 모르는 유형"**: 규격 표(7장)는 1005를 "무시 후 ERROR(필수 유형이면)", 비치명으로 적었다. 벡터는 `error: 1005`만 요구하고 본문 폐기 방식은 정하지 않는다. Kotlin `Header.validate`는 길이 검사를 통과한 뒤 `ERR_UNKNOWN_TYPE`을 던질 뿐이고, **본문을 읽어 버리고 연결을 유지**하는 책임은 아직 없는 호출 측(연결 루프)에 있다. 연결 루프 구현 때 규격 한 줄 확정 필요.
4. **`request_id`의 Kotlin 표현**: uint64를 `Long`(부호 없는 의미)으로 담고 문자열은 `toUnsignedString`. 단조 카운터 영속화·1000개 예약(1.2)은 아직 구현하지 않았다(저장소 설계 필요).
5. **TLS exporter(채널 바인딩) — 결정됨(사용자 승인): Conscrypt 번들.** 안드로이드 공개 API·JDK에는 RFC 8446 exporter가 없어서 앱에 `org.conscrypt:conscrypt-android`를 번들하고 `Conscrypt.exportKeyingMaterial`을 쓴다.
   - **구현**: `lbcore/.../tls/LbConscrypt.kt`(`install()`=`Security.insertProviderAt(Conscrypt.newProvider(), 1)`, `exportPairKey(socket)`=label `EXPORTER-LinkBridge-pair-v1`·context 없음·32바이트), `LbTls`가 `SSLContext.getInstance("TLSv1.3", Conscrypt프로바이더)`를 써서 mTLS·지문 고정·ALPN `lb/1`을 Conscrypt 소켓으로 수행하고 성공 결과(`TlsResult.exporter`/`exporterTag`)에 exporter를 싣는다. 앱은 `LinkBridgeApp.onCreate`에서 설치. 실험 화면 (d)의 로그에 "exporter 해시 앞4바이트=…"가 나온다(값 자체는 표시 안 함). `Pairing.SessionBinding.tlsExporter`/`ProofInput.tlsExporter`는 여전히 32바이트 입력을 받으므로, 페어링 구현은 `TlsResult.exporter`(또는 `LbConscrypt.exportPairKey`)를 그대로 넣으면 된다.
   - **의존성과 버전 선택 근거**: `org.conscrypt:conscrypt-android:2.10.0`(앱, `implementation`), `org.conscrypt:conscrypt-openjdk-uber:2.10.0`(lbcore `compileOnly` + JVM `testImplementation`). 2026-12-08에 Maven Central `maven-metadata.xml`의 `<release>`/`<latest>`가 두 아티팩트 모두 `2.10.0`(2026-11-23 갱신, alpha/beta 접미사 없음)이라 안정 최신으로 고정했고 같은 버전으로 맞춰 두 쪽 API 차이를 없앴다. 실제 해석·빌드 성공 확인. 동적 범위(`+`)는 쓰지 않는다.
   - **APK 크기**: 디버그 APK 26,017,075 -> 39,707,328바이트(+13,690,253). 디버그는 4개 ABI의 `libconscrypt_jni.so`가 모두 들어가고 strip도 안 된다("Unable to strip"). 릴리스에서 `ndk.abiFilters += "arm64-v8a"`(갤럭시 한정이므로 안전)와 축소를 쓰면 크게 준다 → 릴리스 빌드 단계에서 재측정(후순위).
   - **실기기 확인됨(2026-12-08, 갤럭시↔Windows, `docs/STATE.md` '실기기 시험 결과')**: 번들 Conscrypt의 SSLSocket·ALPN(`Conscrypt.setApplicationProtocols` 직접 사용)·exporter가 동작하고 노트북 rustls와 exporter 해시 앞4바이트가 일치, Keystore(StrongBox) 개인키로 mTLS 클라이언트 인증 성공.
   - **아직 미검증**: 맥과의 상호운용, `insertProviderAt(…, 1)`이 Firebase 등 다른 TLS 사용에 주는 영향(`docs/STATE.md` 미완료 과제).
   - **exporter 대조 시험 벡터 사양(노트북 rustls와 비교용, Rust 쪽 구현은 이번 범위 밖)**:
     - label 바이트(ASCII, 27바이트): hex `4558504f525445522d4c696e6b4272696467652d706169722d7631`. context: **없음(0바이트)**. 길이: 32. TLS 1.3 exporter에서 context 없음과 빈 context는 같은 값이다(Conscrypt에서 `null`==빈 배열임을 JVM 시험으로 확인). rustls는 `export_keying_material(output[32], label, None)`(또는 `Some(&[])`)로 호출.
     - 확인 방법: 같은 TLS 1.3 연결 양쪽에서 호출해 값이 같아야 한다(안드로이드<->노트북 실제 연결, 연결마다 값이 달라 고정 정답 벡터는 없다). 화면 대조는 `SHA-256(exporter)`의 앞 4바이트 hex(8자, 소문자) 비교. 안드로이드는 실험 (d) 로그의 "exporter 해시 앞4바이트", 노트북도 같은 식으로 출력하게 할 것.
     - 음성 확인(양쪽 구현에서 값이 달라야 함): label을 `EXPORTER-LinkBridge-pair-v2`로 바꿈 / context를 `01`(1바이트)로 바꿈 / `02`로 바꿈 → 모두 서로 다르고 기본값과도 달라야 한다(JVM 시험 `differentLabelOrContextGivesDifferentValue`).
     - 고정 정답 벡터가 필요하면 TLS 키 로그(SSLKEYLOGFILE)의 `EXPORTER_SECRET`에서 RFC 8446 7.5(`HKDF-Expand-Label(Derive-Secret(exporter_secret, label, ""), "exporter", Hash(context), 32)`)로 계산해 교차 검증하는 별도 시험을 desktop 팀과 정한다.
   - 이 TLS 스택 변경(JSSE -> Conscrypt)으로 실험 (d)는 번들 Conscrypt 기준으로 실기기에서 다시 시험해야 한다.

6. **ECDSA 서명 형식**: 4.2는 r||s 64바이트. `EcdsaSig`로 DER<->r||s 변환을 구현했고 JVM에서 200개 서명 왕복으로 시험했다. Keystore가 내는 DER가 항상 최소 인코딩인지는 [실기기] 확인.
7. **자체서명 인증서의 이름·시간·확장**: 규격은 "이름·만료 무시, 키만 고정"이라고만 한다. 구현은 `CN=LinkBridge`, 유효기간 -1일~+100년(2050년 이후는 GeneralizedTime), 확장 없음, 서명 ecdsa-with-SHA256으로 정했다. 맥(rustls)·Windows 쪽이 이 인증서를 파싱하는지는 desktop 팀과 상호 시험 필요(webpki는 확장 없는 v3 인증서나 EE 인증서의 일부 조건에 엄격할 수 있음 → 커스텀 검증기 사용 전제).
8. **`ACCESS_WIFI_STATE` 생략**: 규격 3.3 표는 안드로이드에 `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`, `INTERNET`, `ACCESS_NETWORK_STATE`를 적었다. 규칙("쓰지 않는 권한은 넣지 않음")에 따라 코드가 실제로 쓰는 `INTERNET`, `CHANGE_WIFI_MULTICAST_STATE`, `NEARBY_WIFI_DEVICES`(neverForLocation)만 선언했다. NSD·MulticastLock이 `ACCESS_WIFI_STATE` 없이 되는지 [실기기] 확인. 안 되면 그때 추가한다.
9. **NSD 서비스 타입 끝 점**: 규격 3.1도 [검증 필요]. 실험은 `_linkbridge._tcp.`(끝 점 있음)로 등록·탐색하고, 발견 시 돌아오는 `serviceType` 원문을 결과에 찍는다.

## [규격] 초안 4 수정 반영(수정 부서, 2026-12) - Rust 코어(core/OPEN_QUESTIONS 23~34)를 Kotlin lbcore에 같게 옮김
규격이 모호한 곳은 추측하지 않고 Rust 코어가 택한 안전한 쪽을 따랐다. 벡터는 `core/tests/vectors`의 같은 JSON을 읽는다(`Draft4VectorsTest`, 복사본 없음).
10. **제품 코드용 엄격 JSON 파서 추가(`Json.kt`)**: 의존성을 늘리지 않으려고 직접 구현했다(중복 키 거부·선행 0 거부·UTF-8 검증·재귀 128 한도·숫자 원문 보존). 안드로이드 `org.json`은 느슨하고 JVM 단위 시험에서는 쓸 수 없다. 숫자 원문을 보존하므로 `50.0`은 정수 필드로 받지 않는다(Rust `as_u64`와 같음). **차이 1건**: 정수가 아닌 숫자의 직렬화는 원문 그대로 내보낸다(Rust는 `1e3`을 `1000.0`으로 다시 쓴다). 설정 값의 16 KiB 한도(`value_within_limit`)를 잴 때 부동소수 표기가 있으면 바이트 수가 Rust와 다를 수 있다. 필요한 결정: 값에 부동소수를 허용할지(규격 13.2는 값 형식을 JSON이라고만 함).
11. **serde의 "형식 오류 > 필드 없음" 순서를 흉내냄**: Rust는 필드를 키 이름 사전순으로 읽고 형식 오류는 즉시, 필수 필드 없음(1006)은 맨 끝에 판단한다. `Fields`가 같은 순서로 읽는다. 서로 다른 필드에 오류가 둘 이상일 때의 코드도 Rust와 같다. 규격에는 이 우선순위가 없다(1.4 표는 "필수 필드 없음"과 "형식 오류"만 구분).
12. **`FileOffer` 외 메시지는 아직 `Message.Other`**: 이번 범위(DEVICE_INFO·FILE_OFFER·FILE_ACCEPT·TRANSFER_COMPLETE·0x0601·0x0602·0x0610)만 구조체로 옮겼다. 나머지 유형은 본문이 JSON 객체인지만 확인한다. `FILE_ACCEPT`의 `have_bitmap` 내용 검사(비트맵 길이 등)는 `bitmap.rs` 포팅(TV-14, 후순위)과 함께 한다.
13. **사용량(`Usage.kt`)은 6.5의 계산 부분만**: 월 키·예약·분할·환급·소형 계수. `ERROR.details` 변환(`to_details`)과 서버 시각 보정 시계는 연결 루프 단계에서 한다. 시계는 `LbClock`(에포크 ms, Long).
14. **대소문자 접기의 유니코드 버전**: `Filename.caseFoldFull`은 Rust와 같은 방식(코드포인트별 소문자→대문자→소문자)이지만 JDK 21의 유니코드 표(15.0)를 쓴다. Rust 쪽 `char::to_lowercase`의 유니코드 버전과 다르면 아주 새 문자에서 접기 결과가 갈릴 수 있다. 벡터에는 `ß`·`ẞ` 등 오래된 문자만 있어 영향이 없다. 폴더 이름 충돌 판정에만 쓰이므로 위험은 낮다.

## [후순위] 이번에 하지 않은 것
- TV-04(uint64 JSON·중복 키), TV-11(중계 암호), TV-12(파일명), TV-13~15(오퍼·비트맵·사용량), TV-17(페어링 상태기계)와 `Verified` 서명 검증 구조: 입력 벡터 파일은 있으나 이번 지시(헤더·오류·SAS·증거·지문·서명 대상)에 포함되지 않아 미포팅. 나머지는 다음 단계에서 같은 방식(`VectorsTest`)으로 추가.
- 파일 이름 검증, 연결 루프(타임아웃·슬로우로리스 방어), 페어링 UI·QR 스캔, 포그라운드 서비스.

## [실기기] 실험 화면 항목(모두 실기기 미검증, 이 저장소의 시험은 JVM 기본 JSSE까지)
| 항목 | 확인할 것 | 성공 기준 |
|---|---|---|
| (a) Keystore | StrongBox 시도→TEE 폴백, 보관 수준 표시, SHA256withECDSA 서명, DER→r||s 변환 후 재검증 | "서명: … 검증(DER)=true, 검증(변환 왕복)=true, SPKI P-256 형식=true" |
| (b) 인증서 | Keystore 키로 서명한 자체서명 X.509 파싱·검증, 지문(SPKI SHA-256) | "인증서 생성·자체서명 검증 통과", 지문 64자 |
| (c) NSD | 광고 등록, 맥/다른 폰과 상호 발견, TXT(v,id,fp,p,m,n) 수신, MulticastLock, `NEARBY_WIFI_DEVICES` 대화상자(API 33+) | 목록에 상대와 "이 기기" 표시 |
| (d) mTLS | Conscrypt에서 TLS 1.3 + 클라이언트 인증 + Keystore 키 서명 + ALPN `lb/1` | 루프백 "성공: TLSv1.3, ALPN=lb/1", 잘못된 지문=PIN_MISMATCH, ALPN 불일치=ALPN_MISMATCH |
- (d) 이제 번들 Conscrypt 기준(위 5번, 실기기 미검증). Keystore 키로 TLS 서명이 실패하면 가장 먼저 의심할 것: 키의 `DIGEST_NONE` 허용 여부(Conscrypt가 NONEwithECDSA 경로를 쓰는 기기가 있음). 코드는 `SHA256`+`NONE`을 모두 허용해 두었다.
- (d)의 오류 분류(`LbTls.classify`)는 예외 메시지 문자열을 보고 원인을 추정한다. Conscrypt의 메시지가 JDK와 달라 `OTHER`/`HANDSHAKE_FAILED`로 떨어질 수 있다 → 실기기에서 나온 원문으로 분류 규칙 보강 필요.
- TLS 1.3에서는 서버의 클라이언트 인증 거절이 클라이언트에게 첫 읽기 때 드러나므로 시험 프로토콜은 핸드셰이크 뒤 한 줄(`LB-TLS-TEST` / `OK …`)을 주고받는다.

## Rust 코어와 남은 차이 (수정 부서 2차 이후)
- **큰 수·긴 소수의 최단 표기.** 설정 값 크기(core 37번)는 Kotlin도 compact 재직렬화(정수는 그대로, `-0`은 `-0.0`, 실수는 ryu와 같은 규칙의 최단 f64 표기, `1E2`->`100.0`, `1e21`->`1e+21`)로 잰다. 다만 serde_json 기본 설정은 **20자리 이상 정수·긴 소수를 읽을 때 마지막 자리가 1 ulp 틀릴 수 있는** 근사 파서를 써서(예: `123456789012345678901`을 Rust는 `1.2345678901234567e+20`, 정확한 반올림은 `...68e+20`; `9007199254740993.0`을 Rust는 `...994.0`, 정확한 값은 `...992.0`) Kotlin(정확한 반올림)과 자릿수가 달라질 수 있다. 자릿수(바이트 수)가 다른 경우는 16 KiB 경계 근처에서 값이 정확히 1바이트 차이날 때뿐이다. 일반 값(정수, 15자리 이하 소수, 지수 표기)은 시험으로 Rust 출력과 일치함을 확인했다. 해결하려면 core가 `serde_json`의 `float_roundtrip` 기능을 켜거나 규격이 원문 기준 크기를 정해야 한다.
- 객체 키 순서: Rust(`Value`)는 키를 정렬해 재직렬화하고 Kotlin은 들어온 순서를 보존한다. 바이트 수는 같으므로 크기 판정에는 영향이 없다.
- JSON 깊이·범위·중복 키는 TV-28 벡터와 같은 결과다(깊이 127 허용·128 거부, 범위 밖 숫자 1004, 모든 깊이에서 중복 키 1004). 400자리 정수처럼 f64로 무한대가 되는 정수도 Rust와 같이 1004다.
- `NsdExperiment`의 TXT는 desktop 실험(`mdns.rs`)처럼 `id`=device_id 앞 8자, `fp`=지문 앞 16자이고, 기능 비트 `f`는 쓰지 않는다. device_id는 실행마다 새로 만든 무작위 UUID(저장 안 함)라 재실행하면 바뀐다.

## 환경 메모
- 이 저장소의 빌드는 JDK 21(툴체인 자동 다운로드 없음) + Android SDK(cmdline-tools 11076708, platform 35, build-tools 35.0.0). `android/local.properties`는 `.gitignore`로 제외되어 있으니 각자 `sdk.dir`를 만들어야 한다.
- 수동 TLS 시험 서버는 "허용할 상대 지문"을 비우면 아무 상대나 받는다(시험 전용). 같은 Wi-Fi의 낯선 기기가 `LB-TLS-TEST` 한 줄 핑퐁만 할 수 있다. 실험 화면을 쓴 뒤 서버 중지.

## Keystore 클라이언트 인증 실패 시 (문서만, 구현 금지, 실기기 미검증)
Android Keystore 개인키(꺼낼 수 없는 키 핸들)로 번들 Conscrypt의 TLS 클라이언트 인증(CertificateVerify 서명)이 되는지는 **실기기 미검증**이다. Conscrypt가 키 핸들을 OpenSSL 키로 바꾸는 경로가 기기·Android 버전별로 다를 수 있다. 실패 시 후보(위에서부터 시도):
1. Conscrypt의 Keystore 연동 확인: 키가 `PURPOSE_SIGN`, 다이제스트 `SHA256`+`NONE` 허용인지 재확인(위 (d) 메모). `PrivateKey`를 `AndroidKeyStore` 프로바이더 객체 그대로(복사·래핑 금지) `KeyManager`에 주고 있는지 확인.
2. Keystore 서명을 Conscrypt 밖으로 빼는 방식: Conscrypt가 지원하면 `SSLEngine` 기반 + 커스텀 서명 위임(`OpenSSLKey` 래퍼) 사용. 지원 여부는 2.10.0에서 실기기·소스로 확인 필요.
3. Keystore 키 대신 **앱 보관 키**: 앱이 P-256 키쌍을 소프트웨어로 생성하고 개인키를 Keystore의 AES-GCM 래핑 키로 암호화해 앱 전용 저장소에 둠(실행 시 메모리에 복호). 규격 4.2의 "하드웨어 보관 기대"를 낮추는 변경이라 규격 개정과 위협 모델 재검토가 필요하다(루팅/메모리 덤프에 약해짐).
4. exporter만 Conscrypt, 나머지 TLS는 플랫폼 JSSE: 같은 연결에서 exporter를 못 얻으므로 불가(exporter는 TLS를 맺은 스택에서만 나온다). 기록용으로만 둔다.
어느 경로든 규격(4.2 키, 4.4 exporter)과 어긋나면 규격 팀과 상의한 뒤 결정한다.
