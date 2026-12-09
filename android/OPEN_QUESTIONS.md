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
- 파일 이름 검증, 연결 루프(타임아웃·슬로우로리스 방어 중 페어링 연결 외의 것), 포그라운드 서비스. (페어링 UI·QR 스캔은 아래 '기기 등록'에서 구현함)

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

## 기기 등록(새 기기 역할, 제작 부서, 2026-12-08)
구현: `lbcore` `PairClient`(PairClient.kt)·`PairMessages.kt`·`PairVerify.kt`(`TlsBoundKey.bind`·`verifyPeerConfirm`/`VerifiedConfirm`)·`PairQr.kt`·`PairStore.kt`(`EncryptedFileStore`·`RequestIdCounter`), 앱 `pair/`(Keystore 키·AES 상자·ViewModel)·`ui/PairScreens.kt`. 시험: JVM `PairClientTest`(31, 실제 TLS 1.3 루프백 위 시험용 기존 기기)·`PairQrTest`·`PairVerifyTest`·`EncryptedFileStoreTest`, 상호운용 `PairInteropTest`(`LB_PAIR_CLI`, 노트북 `pair_cli`와 SAS 일치·등록 확인).

### [규격] 모호해서 정한 것
27. **저장 시점(4.4 vs 4.8)**: 4.4는 "양쪽 서명 검증 뒤 공개키 고정 저장", 4.8은 "RELAY_KEY는 저장 후 ok 응답". 구현은 **RELAY_KEY까지 받아 검증한 뒤 한 번에 저장**(공개키+중계 키+epoch)하고 그 뒤 `ok:true`를 보낸다. RELAY_KEY가 안 오면(시간 초과·끊김) 저장하지 않고 실패로 끝낸다(코드는 1회용이라 새 코드로 다시 해야 함). 규격은 "RELAY_KEY를 못 받으면 다음 `lb/1` 연결에서 기존 기기가 다시 보낸다"고 하지만 `lb/1` 클라이언트가 아직 없어 그 경로를 쓸 수 없다. 규격 확정 필요: 서명 직후 저장(+중계 키는 나중에)으로 할지.
28. **RELAY_KEY가 PAIR_CONFIRM 검증 전에 오면**: 1.4 표대로면 허용 목록 밖이라 1009인데 4.8은 `ERR_AUTH_FAILED`라고 한다. 구현은 4.8(2001)을 따른다(프레임 허용 목록은 Rust `ConnState`와 같은 표를 쓰고 이 한 경우만 예외).
29. **허용 목록 안이지만 순서가 틀린 프레임**(예: 기다리는 PAIR_ACCEPT 자리에 PAIR_REVEAL): 규격에 코드가 없어 `ERR_MALFORMED`(1004)로 처리하고 연결을 닫는다. Rust 상태기계는 2007을 쓰는 곳이 있다.
30. **request_id 검사**: 상대 프레임은 연결 안에서 request_id가 처음 값 이후 **엄격히 커져야** 한다(아니면 1007로 중단). 규격의 "발신 기기별 마지막 처리값 영속 저장"은 `lb/1` 수신 구현 때 한다. 내 쪽 request_id는 영속 단조 카운터(`RequestIdCounter`, 1000개 예약)로 보낸다. 롤백·복원 감지(재페어링 강제)는 아직 없다.
31. **QR `exp` 검사**: `now > exp+60`이면 만료. 규격에 없는 추가 검사로 `exp > now+120+60`이면 시계 불일치(`CLOCK_SKEW`)로 거절한다(코드 사용 시간 120초 + 오차 60초보다 먼 미래의 exp는 시계 오류). 필요 없으면 지울 것. `lb` 필드가 없는 JSON은 "LinkBridge QR 아님"으로 본다.
32. **주소 규칙**: QR의 `host`와 수동 입력은 **사설 IP 리터럴만**(10/8, 172.16/12, 192.168/16, 169.254/16, IPv6 ULA fc00::/7·링크로컬 fe80::/10). 이름(DNS/mDNS 호스트명)·zone id(`%wlan0`)·루프백은 거절한다. IPv6 링크로컬은 scope id가 없어 실제로는 연결이 안 될 수 있다(실기기 미확인). 수동 입력은 **포트 필수**(규격의 선호 포트 47810은 기본값으로 쓰지 않음: 포트가 바뀔 수 있다).
33. **SAS 60초 시작점**: "코드 증거 통과 시점"을 새 기기는 상대의 `nonce_b`(PAIR_REVEAL)를 받은 순간으로 잡았다. 상대 쪽 시계와 몇 백 ms 어긋날 수 있다.
34. **내 PAIR_CONFIRM 전에 상대 CONFIRM이 오는 경우**를 허용한다(상대 사용자가 먼저 눌렀을 때). 상대가 `sas_ok:false`면 즉시 2005로 끝낸다. "같아요"를 누르지 않고 취소/화면 이탈하면 `sas_ok:false`가 아니라 `BYE(reason=user_quit)`를 보낸다(사용자가 "달라요"를 누른 것으로 상대가 오해하지 않게). 상대(Rust)가 BYE를 어떻게 다루는지는 상호운용 시험에서 취소 경로는 확인하지 않았다.
35. **지문 고정 없는 수동 경로의 `fp_existing`**: 연결에서 실제 받은 상대 인증서 SPKI의 지문을 그대로 쓴다(4.3). 화면의 "지문 앞 8자"는 표시용이다.
36. **기기 8대 상한**: 새 기기(폰) 쪽에서도 이미 8대 저장되어 있고 상대가 새 기기면 2008로 거절한다(같은 device_id 재등록은 허용). 규격 4.7은 기존 기기 쪽 규칙만 적었다.
37. **같은 기기 재등록의 epoch 규칙**: 4.8을 그대로 적용한다(저장된 epoch보다 작으면 2001, 같은 epoch에 다른 키면 2001, 큰 epoch면 교체). 폰에서 옛 기록을 지우지 않고 다시 등록하면 상대가 epoch를 올려 보내야 성공한다.
38. **저장 파일 복구 — 결정됨(검토 부서 반영)**: **손상만 초기화**한다(AEAD 태그 불일치·Keystore 키 없음/무효화·형식 오류 -> 빈 상태로 시작, 옛 파일은 `.bad`, 화면에 알림). Keystore 일시 오류·IO 오류는 **초기화하지 않고** `StoreUnavailableException`으로 올린다: 파일은 그대로, 쓰기도 막혀 덮어쓰지 않으며, 화면은 "잠시 후 다시 시도"와 [다시 시도] 버튼을 보이고 다음 호출 때 다시 읽는다(시험 `transientKeystoreErrorKeepsDataAndRetries`, `transientIoErrorKeepsData`, `missingKeyIsCorruptNotTransient`). 분류는 `KeystoreSecretBox.open`이 한다(AEADBadTagException·키 없음·UnrecoverableKey·KeyPermanentlyInvalidated -> 손상, 나머지 -> 일시). **[실기기 미확인]** 실제 Keystore가 일시 실패 때 어떤 예외를 던지는지(`BadPaddingException`으로 오는 기기가 있으면 손상으로 오분류될 수 있다), 부팅 직후 잠금 상태에서의 동작.
39. **`LbTls.connectSession`**: 핸드셰이크만 하고 소켓을 넘기는 새 API(기존 `connect`의 HELLO 핑퐁은 시험용이라 페어링에 쓸 수 없다). `PinnedTrustManager`에 `lastPeerSpki`를 추가했다. 서버 쪽 `acceptSession`은 `internal`(시험 전용).

### [실기기] 확인 못 한 것(모두 JVM·루프백까지만 확인)
- Google 코드 스캐너(`play-services-code-scanner:16.1.0`)가 실제 QR을 읽는지, 모듈이 아직 안 내려받아진 기기에서 어떻게 실패하는지(코드는 실패 시 "코드로 등록"을 안내). 카메라 권한은 선언하지 않았다.
- Android Keystore 키(`lb_device_p256`, StrongBox→TEE)로 PAIR_CONFIRM 서명이 되는지(JCA `SHA256withECDSA` 서명 DER→r||s)와 번들 Conscrypt TLS가 이 키로 클라이언트 인증을 하는지. 실험 화면에서는 같은 방식이 확인됐지만 이 별칭·이 코드 경로는 처음 쓴다.
- `KeystoreSecretBox`(AES-256-GCM, 별칭 `lb_store_aes`)와 `EncryptedFileStore`가 실기기에서 저장·복구되는지.
- 실제 Wi-Fi에서 노트북(맥/Windows)과의 연결·mDNS `m=pairing` 발견·`NEARBY_WIFI_DEVICES` 권한 대화상자, 등록·검색 동안 Wi-Fi 고정(`bindProcessToNetwork`)이 필요한지.
- Compose 화면(홈·코드 입력·진행·SAS·결과·등록 목록)은 빌드만 확인했고 실행해 보지 않았다(화면 회전·뒤로가기·권한 거부 처리는 코드로만 확인). ViewModel(`AndroidViewModel`)이 액티비티 재생성에서 유지되는지.
- 상호운용은 JVM Conscrypt(uber) ↔ Rust(rustls) 루프백이다. 맥과의 연결은 해 본 적 없다.
- (옛 기록, 아래 '상시 연결' 절로 대체됨) UNPAIR 전송은 이제 구현됐다.

### 검토 부서 반영 (수정 부서·안드로이드, 2026-12)
40. **저장 정책 — 결정됨**: RELAY_KEY 수신·검증 뒤 ok 응답 시점에 저장(위 27번 유지, 노트북도 같은 정책). RELAY_KEY가 PAIR_CONFIRM 검증 전에 오면 `ERR_AUTH_FAILED`(2001, 28번 유지). 8대 규칙: 같은 device_id 재등록은 허용, 새 기기는 2008(36번 유지). device_id 비교는 모두 소문자 UUID로 정규화한다(저장소 `find`·`save`·`remove`와 파일 읽기 모두).
41. **상대 이름 규칙(화면 표시용, `PeerName`)**: 제어 문자(Cc), 방향 제어(U+202A–202E, 2066–2069), 제로폭·방향 표식(200B–200F, FEFF), 2028·2029를 지우고 앞뒤 공백을 자른 뒤 UTF-8 64바이트를 문자(서로게이트 쌍) 경계에서 자른다. 비면 "(이름 없음)". PAIR_ACCEPT 파싱 때, 저장 파일을 읽을 때, 주변 기기 목록(TXT `n`)에 적용한다. 화면 텍스트는 줄 수를 제한한다(maxLines). 보안 판단에는 쓰지 않는다. 이 폰이 보내는 이름은 설정의 기기 이름(`Settings.Global.device_name`, 본명이 들어갈 수 있음)을 읽지 않고 `PeerName.phoneGenericName`(삼성은 "Galaxy 모델명", 그 밖은 모델명)으로 만든다. **노트북과 맞출 점**: 같은 규칙(같은 문자 집합·64바이트·문자 경계)을 노트북도 쓰는지, 노트북이 폰에 보이는 이름도 같은 규칙으로 보내는지.
42. **용어**: 노트북 버튼 [폰 등록 시작](재시작 [다시 등록하기]), 노트북 탭 [기기]. 폰 화면·QR 오류·`PairFailKind`·등록 중 오류 문구는 이 용어로 맞췄다. 공용 `ErrorCode.userMessage`는 `core/tests/vectors/error_codes.json`(규격)과 같아야 해서(VectorsTest) 건드리지 않고, 등록 화면 전용 문구를 `PairTexts.forCode`에 두었다(2001·2002·2006·2007·2008·2004). **규격 쪽에 요청**: 2001·2002·2006·2007·2008과 4006·4007의 공용 문구에 아직 '폰 연결'·'맥에서'가 남아 있다. 규격 문구가 바뀌면 `PairTexts`를 지우고 `ErrorCode`만 쓰게 단순화할 수 있다.
43. **'지문 앞 8자' -> '기기 확인 번호'**: 숫자 비교 화면에서는 접어 두고(눌러서 펼침) 등록 기기 목록에서는 작은 글씨로 보인다. 보안 수단이 아니다(4.3).
44. **숫자 비교 화면 뒤로가기**: "등록을 그만할까요?" 확인창. "같아요/달라요"를 이미 눌러 상대를 기다리는 중에는 확인 없이 취소(BYE)된다.
45. **[실기기 미확인] 이번 화면 수정**: 48dp 터치 영역, configChanges에 uiMode·fontScale 추가(다크 모드·글자 크기 변경 때 등록이 끊기지 않는지), PairRunning 스크롤, 등록일 'yyyy-MM-dd HH:mm', 스캐너 실패 힌트(Google Play 서비스 없는 폰). 모두 JVM으로는 확인할 수 없다.

## 상시 연결 lb/1 (제작 부서·안드로이드, 2026-12-08)

### [규격] 모호해서 정한 것(노트북과 맞출 것)
46. **누가 먼저 거나 - 규격 3.3에 확정됨(2026-12)**: `device_id`(UUID 원시 16바이트를 사전식으로 비교)가 **작은 기기가 상대를 발견하는 즉시** 걸고, 큰 기기는 발견해도 `dial_grace` **10초** 동안 연결이 성립하지 않을 때만 자기도 건다(예비). 구현은 `DialRule.smallerIdFirst`와 `idLess`(바이트 비교). 동시 연결은 4.6-5: 새 연결 우선, 단 10초 안에 성립한 두 연결을 서로 다른 쪽이 걸었으면 **device_id가 작은 쪽이 건 연결**을 남긴다(`duplicateWinner`). 중복 정리 BYE 사유는 `"duplicate"`. **보류 UNPAIR 전달에는 이 규칙을 쓰지 않고 양쪽이 모두 즉시 건다(4.7-10).**
47. **알려진 유형인데 처리 안 하는 프레임**: 요청이면 5003(지원 안 함)으로 답하고 연결 유지, 응답·데이터 프레임은 말없이 버림. 번호 자체가 모르는 유형은 본문을 건너뛰고 1005. 인증 뒤 비치명 오류가 20개 쌓이면 끊음(노트북 `MAX_BAD_FRAMES`와 같음).
48. **PING 판정(결정 D, 규격 4.6-6)**: 첫 PING은 DEVICE_INFO 교환 직후 곧바로, 이후 15초 간격. **미응답 PING은 하나만 추적**하고, 그 PING이 판단 시간(45초) 넘게 응답이 없으면 다른 프레임이 와도 끊는다. 마지막 수신이 판단 시간을 넘어도 끊는다. 상대 PING 사이 간격이 30초 이상이면 그 간격(최대 120초)을 따르고 판단은 3배(최대 360초)로 늘린다(노트북 `Heartbeat`와 같음). PING_GRACE 10초는 없앴다. 화면이 꺼졌거나 Doze면 기본 60초/180초(`PowerManager`로 고름). 시계는 `SystemClock.elapsedRealtime()`(깊은 잠 동안에도 흐름): 깨어난 직후 시계가 한꺼번에 흘러 판정이 "끊김"이어도 소켓에 이미 도착한 프레임(PONG 등)을 먼저 읽어 보고(최대 32개) 판정한다.
49. **재연결**: 1초·2^n, 최대 60초, 지터 ±20%. 30초 넘게 이어진 연결이면 처음부터. 실패 3번 이상이면 화면에 ⚪ 연결 안 됨, 그 전엔 🟡 연결 중. 주소는 **후보 목록(기기별 최대 4개, 마지막 성공 주소 -> IPv4 -> 새것 순)** 이고 한 번 걸 때 차례로 시도한다. 지문이 안 맞는 후보(위조·다른 기기 광고)는 버리고 다음으로 가며, **모든 후보가 안 맞을 때만** 지문 불일치로 세어 3번이면 "같은 Wi-Fi인지 확인해 보세요, 그래도 안 되면 다시 등록"을 보인다. 상대가 ERR_NOT_PAIRED/ERR_AUTH_FAILED를 보내면 바로 "노트북이 이 폰을 해제했거나 확인할 수 없어요 — 다시 등록이 필요해요"를 보인다. 마지막으로 연결에 성공한 주소는 암호화 저장소에 저장하고, 앱을 다시 켜면 mDNS를 기다리지 않고 먼저 걸어 본다(3.3). 등록 직후 접속했던 host:port도 후보로 넣는다. 주소를 버리거나(네트워크 변경·지문 불일치) 새 기기를 등록하면 mDNS 탐색을 처음부터 다시 시작한다.
50. **해제(UNPAIR)**: 지운 즉시 그 기기의 요청은 받지 않는다. 연결돼 있으면 UNPAIR 전송 -> ACK(최대 **10초**, 결정 F) -> 닫기. 아니면 **보류됨**(암호화 저장소에 30일, **마지막 주소와 함께**). 보류 전달은 양방향(4.7-10): 이쪽이 주소를 알면(mDNS·마지막 주소) 누가 먼저 거는가 규칙 없이 **곧바로 직접 걸어** 첫 프레임으로 UNPAIR만 보내고, 상대가 먼저 연결해 오면 그 연결의 첫 프레임으로 보낸다. 10초 안에 ACK가 없으면 닫고 보류는 유지한다. unpair_id는 30일 중복 제거, 오래된 key_epoch는 무시하되 ACK는 한다(4.7). **ACK 전용(4.7-9)**: 상대의 UNPAIR를 받아 지운 쪽도 그 지문을 30일간 "ACK 전용"으로 저장하고, 그 지문의 재전송 UNPAIR에는 ACK만 하며 다른 프레임에는 ERR_NOT_PAIRED(2002)로 닫는다(다시 등록하면 기록을 지운다).
51. **서비스를 켜는 조건**: 상시 연결 켜짐(기본) **그리고** 할 일이 있을 때 — 등록된 기기가 1대 이상이거나 **상대에게 아직 못 전한 해제(보류 UNPAIR)가 있을 때**(평문 설정값 `has_peers`, 의미를 "할 일이 있음"으로 넓힘). 마지막 기기를 지웠는데 상대가 오프라인이면 보류가 남아 있는 동안 서비스를 **유지**하고 직접 전달을 시도하며, 보류가 모두 전달되거나 30일이 지나면 서비스를 끈다. 상시 연결을 꺼 둔 상태이면 보류는 앱이 다시 켜질 때까지 전달되지 않는다(화면에 적음).
52. **쓰기 시간 제한(정정)**: 이전 문구("쓰기는 시간 제한이 없다")는 틀렸다. 상대가 읽지 않아 TCP 버퍼가 차면 쓰기가 막히고, 막힌 읽기 스레드는 PING 판정도 못 한다. 그래서 **쓰기 워치독**을 둔다: 쓰기 시작 시각을 기록하고(`writeStartedAt`), 0.5초마다 도는 tick 스레드가 [`LinkTimeouts.writeMs`] 30초 넘게 끝나지 않은 세션을 닫는다(`LinkSession.closeIfWriteStuck`). 큰 프레임(파일)이 생기면 청크 단위 제한을 다시 설계한다.
53. **네트워크 변화**: Wi-Fi 네트워크 핸들·IPv4가 바뀌었거나 사라졌을 때만(1초 묶음) 모든 연결을 닫고 알던 주소를 버린 뒤 처음부터 다시 찾는다. **Wi-Fi가 아닌 연결(이더넷, 폰이 핫스팟일 때)은 지금 안 본다.**
54. **부팅·업데이트 뒤 시작**: `BOOT_COMPLETED`와 `MY_PACKAGE_REPLACED`(앱 업데이트 직후 시스템이 서비스를 멈추므로) 둘 다 받아 `LinkRuntime.ensureStarted`를 부른다. 시작이 막히면(`ForegroundServiceStartNotAllowedException`·부팅 직후 Keystore 미준비) 지수 백오프(2·4·8·16초)로 몇 번 다시 시도하고, 계속 실패하면 서비스를 걷고 화면에 "시작하지 못했어요 [다시 시도]" 카드(원인: 보안 저장소/포트/시스템 제한/기타)를 보인다. **[실기기 미확인]** 업데이트·부팅 직후 실제로 켜지는지.
### [실기기] 확인 못 한 것(JVM 루프백·가짜 시계까지만 확인, 앱 코드는 빌드만)
- **Doze·화면 꺼짐 중 연결 유지**, 포그라운드 서비스가 오래 살아남는지, 제조사(특히 삼성)의 절전·자동 시작 제한.
- **부팅 뒤 자동 시작**: `connectedDevice` 유형은 Android 14/15의 부팅 시작 제한 목록(dataSync·camera·mediaPlayback·phoneCall·mediaProjection·microphone)에 없다고 알고 있으나 실제로 켜지는지 확인 못 함. 또 이 유형의 선행 권한으로 `CHANGE_WIFI_MULTICAST_STATE`가 인정되는지도 `[검증 필요]`(안 되면 `startForeground`가 SecurityException).
- **NSD 광고·수신**: 실제 노트북이 폰의 광고를 보는지, 폰이 노트북의 TXT(`id`·`fp`)를 받는지. `MulticastLock`은 **찾는 동안이고 화면이 켜져 있을 때만** 잡고(연결됨·화면 꺼짐에서는 풀기) 화면이 꺼진 동안 새 광고를 못 받을 수 있다: **실제 배터리 영향과 화면 꺼진 중 재연결 지연은 실기기에서 확인해야 한다.** 서비스 해석은 하나씩 순서대로(8초 제한).
- **네트워크 콜백**: IP 변경·Wi-Fi 전환 때 콜백 순서와 절전 중 지연, `Network.bindSocket` 동작. 연결 소켓은 Wi-Fi(`NOT_VPN`)에만 묶고 Wi-Fi가 없으면 연결을 시도하지 않는다(모바일 데이터로 새지 않음). 등록(페어링)은 `bindProcessToNetwork`를 쓰는 차이가 있다.
- **알림 권한 거부 UX**, 배터리 최적화 요청 창, 삼성 설정 메뉴 이름(안내 문구는 추정이며 화면에도 그렇게 적음).
- **Play 정책(문서로만)**: `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`는 스토어 배포 때 정책 제한이 있다(직접 설치 전제로 넣음). 화면에는 쓰지 않는다. 배포 방식이 정해지면 다시 본다.
- 강제 종료(설정 > 강제 중지)하면 사용자가 앱을 열기 전까지 어떤 방법으로도 안 켜진다(Android 규칙).
- 상호운용: `LinkInteropTest`(연결·PING·BYE, 폰이 보낸 UNPAIR의 ACK)는 `LB_PAIR_CLI`·`LB_LINK_CLI`가 있을 때만 돈다. `link_cli`가 저장소에 들어온 뒤 JVM에서 실행해 통과시킨 결과는 `docs/STATE.md`에 적었다(결과가 바뀌면 거기가 기준). link_cli에는 UNPAIR를 폰으로 보내는 명령이 없어 '노트북이 보낸 UNPAIR를 폰이 받는' 방향은 Kotlin끼리 `TlsLinkTest`로만 본다.

### 2차 수정(오류팀 B·UI/UX 반영, 2026-12-08)
55. **request_id 검사(결정 A)**: 연결 단위 단조 증가. 연결을 만들 때 기기별 하한(`Ctl.lastRid`, 끝난 연결들의 최댓값)과 한 번 비교하고 그 뒤에는 그 연결 안에서만 본다. 교차 연결에서 다른 연결의 값이 더 낮아도 거부하지 않는다. **하한은 메모리에만 있고 앱을 다시 켜면 사라진다**(디스크 저장은 하지 않음): 재시작 직후 첫 프레임의 하한 검사가 약해지는 것을 감수했다. 노트북이 같은 하한을 영속하면 맞출 것.
56. **쓰레드 규칙**: 엔진 생성(Keystore 키·저장소·포트)과 끄기(BYE·소켓 닫기)는 `LinkRuntime`의 직렬 작업 스레드에서 한다(메인 스레드 금지). 엔진 참조는 @Volatile(읽기에 잠금 없음), 서비스 세대 번호로 옛 서비스 인스턴스의 늦은 작업이 새 엔진을 끄거나 상태 훅을 덮어쓰지 못하게 한다. 끄기 요청은 정리가 끝난 뒤 서비스를 멈춘다. **[실기기 미확인]** 끄기→켜기를 빠르게 눌렀을 때 시스템이 서비스 인스턴스를 어떻게 다루는지(JVM으로는 시험할 수 없어 구조와 코드 검토까지).
57. **알림 권한 버튼**: 첫 거부에는 안내 문구만 보이고, 두 번째 거부부터 앱 설정을 연다(거부 횟수를 설정값으로 저장). 별도의 [앱 설정] 버튼은 늘 있다.
58. **상태 표시**: 연결이 없으면 ⚪ "연결 안 됨" + 이유 한 줄(노트북 앱이 꺼짐/Wi-Fi 없음/상대가 끈 이유). 학교 Wi-Fi 격리일 때는 접이식 도움말에 "폰의 핫스팟에 노트북을 연결해 보세요"를 적었다(격리 여부를 앱이 판정하지는 못한다 — 같은 Wi-Fi인데 못 찾을 때의 안내일 뿐). 상대가 BYE로 끝낸 이유(`shutdown`/`user_quit` -> "노트북이 앱을 껐어요", `bg_off`, `unpair`)를 보인다. 규격에 없는 "인터넷으로 보내기"·중계 문구는 지웠다.

### 8차 결정: 앱을 닫으면 연결도 끄기 (사용자 결정, 2026-12-09)
59. **기본 = 앱을 닫으면 연결도 끈다(`stopOnTaskRemoved`=켜짐)**, 설정으로 끌 수 있다. 켜짐: 최근 앱에서 밀면 `onTaskRemoved`에서 `stopAll("user_quit")`(노트북에 '상대가 앱을 껐어요'), 부팅·앱 업데이트 뒤에도 앱을 열기 전에는 시작하지 않는다. 꺼짐: 서비스가 계속 연결 유지, 부팅·업데이트 뒤 시작. 앱이 켜져 있거나 다른 앱을 보는 동안(태스크 생존)은 항상 유지. 상시 연결 스위치는 태스크 제거로 꺼지지 않고 다음에 앱을 열면 다시 연결. 노트북 쪽 `창을 닫으면 앱 종료`(`quit_on_close`) 기본 켜짐도 같이 정해졌고 최소화는 항상 연결 유지. **노트북과 맞출 점**: 폰이 `user_quit`로 BYE하면 노트북이 '상대가 앱을 껐어요'(재연결 시도는 계속, 폰이 다시 켜지면 연결)로 보이는지.
60. **[실기기 확인 못 함]** 최근 앱 밀기에서 `onTaskRemoved` 실제 호출(서비스 `stopWithTask=false`는 매니페스트에 이미 있음), 삼성 등 제조사가 태스크 제거 때 프로세스를 바로 죽이면 BYE 없이 끊길 수 있음(노트북은 PING 시간 초과로 알게 됨), 강제 중지와의 차이, 재오픈 시 재연결 시간.


### 9차: 릴레이 클라이언트(Firebase REST+SSE, 2026-12-09)
61. **구현 위치·규격**: `lbcore/.../relay/`(엔진·인증·REST·암호·저장), 앱 `link/RelayRuntime`·`ui/RelayCard`. 규격 6.9에 맞췄다(상수·401 구분·사용량 ETag·DEVICE_INFO 규칙). 이번 단계는 DEVICE_INFO와 일반 소형 프레임 송수신 층까지이며 파일 청크는 없다("큰 데이터 허용" 스위치는 비활성+"준비 중").
62. **PING**: 중계에서 받은 PING/PONG은 처리하지 않고 지운다(6.9.9의 "PING에는 PONG을 30초에 한 번" 미구현; 보내지도 않음). 노트북이 중계로 PING을 보내지 않는다는 전제. 맞추려면 노트북 구현과 확인.
63. **규칙 관찰(규칙은 바꾸지 않음)**: `n`은 Base64 길이 16자만 검사해 10~12바이트 nonce가 모두 통과한다. 앱은 항상 12바이트를 쓴다. nonce 길이를 강제하려면 규칙이 아니라 수신 쪽(복호화 AAD·길이 검사)에서만 가능하다.
64. **서버 시각**: presence PUT 응답의 `last_seen`(없으면 `Date` 헤더, 초 단위)으로 오프셋을 잡고 한 번 정한 값은 `Date`로 덮지 않는다. 오프셋을 알기 전에는 inbox를 쓰지 않는다. 실제 Firebase가 PUT 응답에 `.sv` 값을 숫자로 돌려주는지 `[검증 필요]`.
65. **[확인 못 함]** 실제 Firebase 연동 전부(로그인 오류 문구, 401 본문, SSE 307·keep-alive, ETag 412, `POST inbox.json` 허용), 안드로이드 실기기의 `HttpURLConnection` SSE(읽기 시간 초과 75초, 닫기 지연, 데이터↔Wi-Fi 전환), 삼성 Doze·절전, Compose 화면의 실제 모양, 노트북과의 실기기 DEVICE_INFO 교환. 배경 서비스로 오래 켜 두면 SSE+presence 때문에 배터리가 더 든다(실측 못 함).
66. **비밀 보관**: 이메일·비밀번호·웹 API 키·재전송 방지 값은 `lb_relay.bin`(Keystore AES 봉인)에 둔다. 복호화 실패(키 바뀜)면 `.bad`로 옮기고 다시 입력을 안내한다. 로그·상태·오류 문자열에는 쓰지 않는다(`RelayEngineTest`가 확인).

### 수정 4차: 릴레이 클라이언트(수정 부서, 2026-12-09)
67. **PING/PONG·응답 비트(X2)**: 62번 정정. 중계에서 PING/PONG은 보내지도 답하지도 않고 받으면 처리 없이 지운다(규격 6.9.9 개정과 일치). 응답 비트(0b010)가 켜진 소형 프레임은 중계 허용 유형이면 처리한다(`RelayEngine.process`).
68. **재전송 하한 저장 시점**: 규격 6.9.7-7은 "처리하기로 한 순간 먼저 저장 후 처리", Kotlin은 처리 후 저장(`recordSeen`). 영향: 처리 도중 프로세스가 죽으면 같은 항목을 한 번 더 처리할 수 있다(항목은 처리 직후 삭제하므로 드문 경우). 지금 처리하는 유형은 DEVICE_INFO뿐이라(멱등) 해가 없어 **유지**하고, 클립보드·알림 처리를 붙이는 단계에서 규격대로 '저장 후 처리'로 바꾼다.
69. **요청 번호(X1)**: 저장된 예약값이 0(최초·파일 소실)이면 `max(저장값+1, unix ms)`로 시작(`RequestIdCounter`). 폰의 직접 연결(lb/1)과 중계가 같은 카운터를 쓴다. 시계가 크게 뒤로 틀린 폰이면 상대가 버릴 수 있다(규격 6.9.7에 한계 적힘).
70. **로그인 고착 방지**: '다시 로그인' 상태는 서버가 이메일·비밀번호를 거부했을 때(WRONG_PASSWORD·NO_ACCOUNT·WRONG_CREDENTIALS·ACCOUNT_DISABLED)만 저장한다. 키 문제(BAD_KEY·KEY_BLOCKED)·로그인 꺼짐(LOGIN_DISABLED)은 저장하지 않고 1분 이상 백오프로 다시 시도한다(콘솔에서 고치면 저절로 풀림). TOO_MANY는 5분 이상 쉬고 화면에 '시도가 너무 많아요'를 보인다. 갱신 토큰 거부만 비밀번호로 다시 로그인한다.
71. **잠금(A5)**: 로그인·갱신 네트워크 호출은 `authNetLock`에서만 하고 `authLock`은 토큰 필드를 읽고 쓰는 순간에만 잡는다. 메인 스레드가 부르는 `onNetworkChanged`는 `@Volatile` 값만 바꾼다.
72. **저장소 update(A6)**: `RelayLocalStore.update { }`로 읽고-고치고-쓰기를 한 덩어리로 한다(다시 로그인 표시·사용량·사용 스위치·확인하고 저장). 엔진이 '다시 로그인'을 표시할 때는 그 사이 저장된 정보가 시도한 정보와 같을 때만 표시한다.
73. **첫 스냅샷(X6)**: 스트림 연결 전에 `inbox.json?shallow=true`로 키를 보고, 8개 넘게 쌓였거나 지난번에 줄 상한(2MB)을 넘었으면 하나씩 GET->처리->삭제로 비운 뒤 연결한다. 연결마다 요청 1건이 늘지만 소형 사용량에는 세지 않는다. [확인 못 함] 실제 Firebase의 shallow 응답 형식(`{키:true}`)은 모의 서버로만 시험.
74. **DEVICE_INFO(X3)**: 5분 안에 주고받았다고 기억하면(메모리, 세션·기기 목록 변화를 넘음) 세션 재시작 때 바로 다시 보내지 않는다. 상대가 꺼졌다 켜져도 받아 둔 상대 정보는 지우지 않고 우리 것만 다시 보낸다. 앱 프로세스가 죽으면 기억도 사라져 새로 교환한다.
75. **인터넷 없음 표시**: 네트워크 실패가 연속 3회이고 처음 실패 후 60초가 지나야 '인터넷에 닿지 않아요'로 바꾼다(한 번의 실패로 깜빡이지 않게). 기기가 스스로 '인터넷 없음'을 알려 주면 즉시. 요청 하나가 성공하면 풀린다.
76. **등록 해제 정리(A9)**: 엔진이 5초마다 등록 목록과 비교해, 지워진 기기의 재전송 기록(`RelayLocalStore.forget`)을 지운다(등록 목록 읽기가 실패하면 아무것도 지우지 않는다).
77. **[확인 못 함]**: 실기기 시간·Doze, 실제 Firebase, Compose 화면 모양(14sp 글자, 키보드 옵션, [보기] 토글)은 JVM 시험으로 확인할 수 없다. 종료 시 presence·사용량 반영은 아직 규격 6.9.6의 3~5초 상한이 없다(요청 시간 제한 15초) — 후속.

### 10차: 웹 페이지 넘기기 4단계-1(폰→노트북, 공유 메뉴·앱 안 보내기, 2026-12-09)
78. **구현 위치**: lbcore `PageHandoff`(URL 규칙·주소 뽑기·메시지), `link/PageHandoffSender`(경로 선택·ACK·연타), `LinkSession.sendFrame`/`LinkFrames`(직접 허용 목록), `LinkManager.sendFrame`·`frameHandler`, `RelayEngine.sendFeatureFrame`·`RelayRoutes`(중계 허용 표). 앱 `ShareReceiverActivity`(공유 메뉴), 전송 탭 `PageSendCard`, 설정 `PageHandoffCard`, `LinkRuntime.sendPageHandoffAsync`. 접근성 주소 읽기·화면 옆 버튼은 만들지 않았다(설정 카드에 비활성 "준비 중").
79. **URL 규칙은 core `validate_url`을 그대로 옮겼다**(`core/src/page_handoff.rs`, docs/STATE.md "4단계-1 공용 규칙"): 길이(UTF-8 4096바이트) -> 빈 값 -> 제어문자(Cc+제로폭·방향 전환·소프트 하이픈) -> 공백(유니코드 공백 포함) -> 스킴 -> 권한부(역슬래시=bad_host, `@`=user_info, no_host, 호스트 모양=bad_host, 포트=bad_port). 거부 코드 아홉 개와 문자열(`empty`…`bad_port`)도 같다. 표 `android/lbcore/src/test/resources/page_handoff_url_vectors.json`은 **core 시험(valid_basic, attack_schemes, userinfo, control_and_whitespace, hosts, ports, unicode_hosts)의 입력과 기대값을 옮긴 것(92건)**이라 노트북도 같은 표를 읽어 돌릴 수 있다. **한계: 이 환경에서 cargo 시험을 돌려 Rust 쪽 결과와 직접 대조하지는 못했다**(표의 기대값은 Rust 소스의 시험에서 옮겼고, 이쪽 몇 건은 코드를 읽고 정했다: `httpſ://`·`https:/a.com`·유튜브·위키 괄호 주소). 차이가 보이면 core가 기준이다. Kotlin 특이점: ASCII 글자만 대소문자를 무시하고(유니코드 접기로 `httpſ`가 http가 되지 않게), `char::is_alphanumeric`은 `Character.isAlphabetic` + 숫자 범주(Nd/Nl/No)로 맞췄으며 희귀한 유니코드 글자(결합 문자 등)에서 Rust와 다를 수 있다. 주소를 고쳐 쓰지 않고 원문 그대로 보낸다. 받는 쪽 파서(`PageHandoffMsg.parse`)는 core처럼 URL을 검사하지 않는다(거부해도 ACK `shown=false`를 보내야 하므로).
80. **ACK는 `{handoff_id, shown}`뿐이다(core·노트북 구현 확인)**: 노트북은 신뢰 사이트를 열면 `shown:true`, **처음 보는 사이트는 확인 창을 띄운 뒤에도 `shown:true`**(사용자가 "열지 않기"를 눌러도 true), 검사 거부는 `shown:false`, 같은 URL 60초 중복도 `shown:true`다. 그래서 폰은 지금 **`shown:true`를 "노트북에서 열었어요", `shown:false`를 "노트북에서 열지 못했어요"로만** 보여 줄 수 있고, "열었어요"가 실제로는 "확인 창이 떠 있어요"일 수 있다(정직성 한계). 사용자 요구의 "확인 대기 중" 문구를 정확히 쓰려면 ACK에 선택 필드(`state`: `opened`/`asked`)를 더해야 한다: **규격·노트북 담당에게 제안**. 이쪽은 이미 선택 필드 `state`·`reason`을 읽어 `asked`/`pending`/`pending_confirm`/`confirm_pending`/`needs_confirm`/`waiting_confirm`/`ask`이면 shown 값과 무관하게 확인 대기("노트북에서 확인하면 열려요")로 보이고, 알려진 `reason`(`blocked`, `declined`/`user_declined`/`rejected`, `disabled`/`off`, `invalid_url`/`bad_url`)은 쉬운 말로 풀지만 노트북이 아직 안 보낸다. 노트북은 먼저 온 주소가 확인 대기 중일 때 같은 URL을 다른 id로 또 받으면 ACK를 안 보내는데(desktop/OPEN_QUESTIONS E-5) 폰은 60초 중복 방지로 같은 URL을 다시 보내지 않으므로 보통 생기지 않는다.
81. **ACK의 응답 비트**: 노트북은 응답 비트를 쓰지 않는다(`handoff_id`로 짝). 이쪽은 켜져 있든 꺼져 있든 받고, `handoff_id`와 보낸 기기가 맞을 때만 쓴다.
82. **`page_handoff` 기능 알림**: 폰은 DEVICE_INFO.features에 항상 `page_handoff`를 싣는다(직접·중계 모두, 스위치와 무관). **현재 노트북(`lb-net/src/link.rs`)은 `features`를 빈 목록으로 보낸다**(규격의 "겹치는 기능만 쓴다"와 어긋나므로 노트북 담당이 `page_handoff`를 실어야 한다). 그래서 이쪽 보내기 창구는 **상대 기능 목록이 비어 있으면(아직 알리지 않는 앱) 막지 않고 보내고, 목록이 있는데 `page_handoff`가 없을 때만** "노트북 앱이 이 기능을 아직 몰라요"로 막는다. 폰이 `page_handoff`를 알리지만 노트북→폰 PAGE_HANDOFF 받기는 아직 없어(다음 조각) 받으면 5003으로 답한다.
83. **경로**: 직접 연결(DEVICE_INFO 교환이 끝난 `lb/1`)이 있으면 그것만, 없으면 중계(중계 DEVICE_INFO 교환이 끝난 상태)로 보낸다. 직접 쓰기가 실패하면 중계가 연결돼 있을 때 한 번 더 중계로. **둘 다 없으면 기다리지 않고 "노트북과 연결되어 있지 않아요"**: 중계는 직접이 15초 안 될 때 시작하므로, 앱을 막 켠 직후·다른 Wi-Fi로 옮긴 직후 15초는 보낼 수 없다(`RelayTiming.selectGraceMs`). 앱을 닫아 서비스가 꺼진 상태에서 공유 메뉴를 쓰면 서비스를 켜 두기만 하고 이번 보내기는 "연결 안 됨"이다.
84. **중계 허용 표**: 중계에서 막는 유형(`RelayRoutes.LAN_ONLY`)은 전화 3종·화면 5종·등록 절차·PING/PONG뿐이다. PAGE_HANDOFF·ACK는 받는 쪽에서도 버리지 않고 `frameHandler`로 넘긴다. 소형 사용량은 일반 소형 메시지와 같이 센다(1건, 올라간 JSON 바이트). 주소 하나는 수백 바이트(암호문 Base64 포함). 한도(월 30,000건)에 닿으면 `QUOTA`로 "이번 달 인터넷 보내기 한도에 닿았어요"를 낸다.
85. **연타·중복**: 같은 기기+같은 주소는 **전송에 성공한 뒤 60초** 안에는 새로 보내지 않고 앞선 요청의 결과(ACK 대기 포함)를 돌려준다(`duplicate`). 전송하지 못한 요청(연결 없음·쓰기 실패)은 기록하지 않아 곧바로 다시 눌러 새 handoff_id(UUID)로 보낼 수 있다. 60초 뒤는 항상 새 UUID. 기록은 메모리에만 있다(엔진이 꺼지면 사라짐).
86. **ACK 15초**: 15초 안에 ACK가 없으면 "보냈어요. 노트북이 열었는지는 확인하지 못했어요". 보내기는 블로킹이라 앱은 별도 스레드에서 부른다(`LinkRuntime.sendPageHandoffAsync`). 같은 주소의 동시 연타는 첫 요청의 결과를 모두 같이 받는다.
87. **공유 창 동작**: `ACTION_SEND text/plain`. 공유한 글의 **첫 http/https 주소**만 쓰고(끝의 `.,;:!?` 따옴표·짝 없는 닫는 괄호는 뗀다. 첫 주소가 규칙에 안 맞으면 뒤의 주소로 건너뛰지 않고 그 사유를 알린다), 제목은 `EXTRA_SUBJECT`/`EXTRA_TITLE`(300자까지, 제어 문자는 공백). 연결된 노트북이 1대면 바로, 2대 이상이면 고르는 목록(인터넷 경로는 "(인터넷으로)" 표시). **연결된 노트북만 목록에 나온다**: 2대가 등록돼 있어도 1대만 연결돼 있으면 목록 없이 그 1대로 보낸다(연결 안 된 노트북은 고를 수 없음). 최근 앱에는 남기지 않는다(`excludeFromRecents`, `noHistory`).
88. **기록(지난 5번)**: 주소 전체가 아니라 호스트만 평문 SharedPreferences에 남긴다(경로·질의에 개인 정보가 있을 수 있음). 주소 규칙 위반·꺼짐은 기록하지 않는다. [기록 지우기] 버튼이 있다.
89. **시험 안정화**: `LinkSessionTest.wakingFromDeepSleepKeepsAConnectionWhoseAnswerIsAlreadyWaiting`은 "PONG을 보낸 직후 시계를 흘린다"는 순서가 세션 스레드가 PONG을 읽는 시점과 경쟁해 부하가 큰 전체 실행에서 드물게 실패했다(PONG을 옛 시각에 읽은 뒤 시계가 흐르면 정말로 끊김). `GatedClock.hold()`로 세션 스레드를 시계를 읽는 지점에서 붙잡은 동안 PONG을 보내고 시계를 흘린 뒤 풀어 **PONG이 이미 와 있는 상태**를 결정적으로 만들었다. 같은 시험이 이전 실행에서 1회 실패했고 고친 뒤 전체 3회·단독 6회 통과.
90. **[확인 못 함]**: 실기기 공유 메뉴 표시(삼성 인터넷·크롬·유튜브·카카오톡의 [공유] 목록에 "노트북에서 열기 (LinkBridge)"가 뜨는지, 삼성의 공유 순서·직접 공유 영역), 일부 앱이 URL을 `EXTRA_TEXT`가 아니라 `ClipData`·`text/uri-list`로만 주는지(그런 앱은 안 나온다: `text/plain`만 받음), 투명 창이 삼성 One UI에서 깜박이는지, 토스트 길이·겹침, Compose 화면 모양(스크린샷 없음), 실제 노트북과의 PAGE_HANDOFF 주고받기. **상호운용**: 노트북 `link_cli`가 페이지 넘기기를 알게 됐고(커밋 95bb0be, `--handoff-trust`·`--handoff-decide`, `HANDOFF_OPEN/PENDING/ACK` 줄) 그에 맞춰 `PageHandoffInteropTest`(직접 연결, 신뢰 사이트·확인 후 열기 2건)를 썼지만, **이 환경의 `desktop/target`에 있는 link_cli/pair_cli 바이너리가 그 커밋 이전 빌드라(출력 문구에 `HANDOFF_OPEN` 없음) 건너뛰어졌고, 이 세션에서는 cargo 빌드가 허용되지 않아 새로 빌드해 돌려 보지 못했다.** 시험은 바이너리에 `HANDOFF_OPEN`이 있을 때만 돌고(낡은 바이너리면 건너뜀), CI(`LB_*_CLI`를 새로 빌드해 주는 `build-android.yml`)에서 처음 실행된다: 첫 CI 결과를 꼭 확인할 것. 중계 쪽 상호운용(`relay_mock`)은 PAGE_HANDOFF 시험이 없어 못 했다. 그 밖에는 Kotlin끼리(평문 소켓 상대 `Raw`, 모의 Firebase + 상대 흉내 `FakePeer`)로만 확인했다.
91. **정정(80·81·86번 대체): ACK `state`**: 노트북 규칙이 바뀌었다. 처음 보는 사이트면 노트북이 **즉시** `{shown:false,state:"asked"}`를 보내고 사용자가 고르면 같은 handoff_id로 두 번째 ACK(`opened`/`dismissed`)를 보낸다. 폰 해석(`PageHandoffSender.fromAck`): opened·duplicate=열었어요, asked=확인 대기, dismissed=열지 않았어요(새 `HandoffOutcome.DISMISSED`), rejected·disabled=열지 못했어요, **state가 없거나 모르는 값은 shown만**(true=열었어요, false=열지 못했어요). 옛 `reason` 속 "pending" 류 단어 추측은 지웠다. asked를 받으면 곧바로 CONFIRM_PENDING을 돌려주고(공유 메뉴 토스트는 이때 한 번), 대기자를 남겨 **asked 뒤 60초(가짜 시계로 시험)까지** 같은 id의 두 번째 ACK를 받아 `onUpdate`로 알린다: 전송 탭 카드는 최종 문구로 바뀌고 지난 기록의 "확인 대기"도 최종 결과로 고친다. 두 번째 ACK가 asked를 또 알리면 계속 기다리고, 다른 기기가 보낸 ACK·기한 지난 ACK는 무시한다. 한계: 앱을 닫거나 화면을 떠났거나 프로세스가 죽으면 갱신은 못 받는다(메모리에만 둔다). (이 경합은 95·97번에서 처리했다.)
92. **중계 만료(TTL)**: PAGE_HANDOFF의 `exp`는 보낸 시각+5분, PAGE_HANDOFF_ACK는 2분, 나머지 유형은 1시간 그대로(`RelayTiming.handoffTtlMs`·`handoffAckTtlMs`, `RelayEngine.ttlFor`). 받는 쪽 검사는 그대로(만료만 확인).
93. **URL 검증 표 101건**: 방향제어·제로폭(U+200E·200F·202A·202C·2060·2064·2066·2069·FEFF)을 `control_char`로 거부하는 9건을 표에 더했다(코드는 이미 같은 범위를 거부하고 있었다).
94. **"연결 중" 문구**: 가능해서 반영했다. `LinkRuntime.connecting()`이 (서비스를 막 켜는 중이거나 등록 기기에 직접·중계 연결을 시도 중이면) 참이고, 공유 메뉴 토스트와 전송 탭이 "노트북과 연결하는 중이에요(최대 약 15초). 잠시 뒤 다시 보내 주세요"를 보인다. 아니면 기존 "연결되어 있지 않아요". **[실기기 미확인]** 연결 시도 상태가 실제로 이 시간 동안 CONNECTING으로 보이는지, mDNS로 노트북을 못 찾는 동안(NOT_FOUND)은 "연결 안 됨"으로 남는다.

### 수정(검토 부서 반영, 2026-12-09)
95. **[결정] 막 켠 직후 공유**: 연결 중(`connecting()`)이면 공유 창이 토스트 "연결하는 중이에요. 연결되면 바로 보낼게요"를 한 번 띄우고 곧바로 끝나며, 앱 프로세스의 백그라운드 스레드(`LinkRuntime.sendWhenConnectedAsync`, 기존 `handoffPool`)가 `ConnectWait`(lbcore 순수 로직, 가짜 시계 시험)로 **최대 15초, 0.5초마다** 연결을 확인한다. 연결되면 자동으로 보내고(결과 토스트: 열었어요/확인하면 열려요 등), 15초가 지나도 안 되면 "연결하지 못했어요. 노트북에서 LinkBridge가 켜져 있는지 확인해 주세요"(`CONNECT_TIMEOUT`, 기록에는 남기지 않음). 스레드는 액티비티·뷰를 잡지 않고(앱 컨텍스트만) 15초(+ACK 15초) 뒤 저절로 끝나서 누수가 없다. 한계: 앱 프로세스가 그 사이 죽으면 이어지지 않는다(연결 서비스가 돌고 있어야 가능한 일이라 같은 전제). 등록된 노트북이 2대 이상 보이면 기다리기 전에 어느 쪽인지 고르게 하고, 서비스가 아직 안 떠서 목록이 비어 있으면(1대로 보는 경우 포함) **가장 먼저 연결된 노트북**으로 보낸다(2대 이상인데 엔진이 뜨기 전이면 고르지 못함). 연결 시도조차 안 하는 상태(노트북을 mDNS로 못 찾음 등)는 기다리지 않고 바로 "연결되어 있지 않아요". 전송 탭 카드는 기다리지 않고 "연결하는 중이에요… 잠시 뒤 다시 보내 주세요"를 그대로 보인다. **[실기기 미확인]** 실제 연결 시도가 15초 안에 끝나는지, 삼성 등에서 투명 창이 끝난 뒤 백그라운드 스레드가 절전에 멈추지 않는지.
96. **SENT_NO_ACK 뒤 늦은 ACK**: ACK를 15초 안에 못 받아 `SENT_NO_ACK`를 돌려준 뒤에도 같은 handoff_id의 ACK를 **보낸 때부터 5분**(중계 보관 시간과 같음) 받는다. 늦게 온 ACK는 지난 기록(`PageHandoffPrefs`, 이제 줄마다 handoff_id를 저장해 같은 사이트가 여러 줄이어도 그 줄만 고침)과 전송 탭 카드를 최종 결과로 고친다(`onUpdate`). 늦은 ACK가 `asked`면 "확인 대기"로 바꾸고 그때부터 60초 더 두 번째 ACK를 기다린다. 5분이 지난 ACK는 무시. **기다리는 대기자는 최대 20개**(넘으면 가장 오래된 것부터 버림: 메모리 누수 방지; 보낼 때마다 정리). `SENT_NO_ACK` 문구는 "보냈어요. 노트북이 열었는지는 확인하지 못했어요. 노트북이 켜지면 열릴 수 있어요"(중계는 5분, 직접 연결은 노트북이 바로 못 받으면 못 열 수 있어 "열릴 수 있어요"라고만 했다). 앱이 닫히면 갱신은 못 받는다(메모리에만 둠).
97. **결과 반영은 한 길로**: asked 직후 수 ms 안에 두 번째 ACK가 오면 갱신이 첫 결과보다 먼저 처리될 수 있었다. 이제 `PageHandoffSender`는 첫 결과(`onResult`)를 알리기 전까지 온 갱신을 쌓아 두었다가 **첫 결과 뒤에 차례로** 알린다(판정·알림은 대기자 잠금 안, 한 곳). 화면(전송 탭 카드·공유 토스트)은 `HandoffResultGate`로 한 번 더 막는다: 끝난 결과(열었어요/열지 않았어요/열지 못했어요)가 보인 뒤에는 "확인 대기"·"확인 못 함"이 덮어쓰지 못한다. 시험: `asked 직후 수 ms 안에...`(순서 고정)·30회 되풀이 스레드 시험·`HandoffResultGateTest`.
98. **검증 규칙 맞춤**: 경로·질의·조각의 역슬래시와 큰따옴표 `"`를 `control_char`로 거부한다(호스트 자리의 `"`는 호스트 글자 검사로 `bad_host`, 권한부의 역슬래시는 `bad_host` 그대로). 순서는 core와 같게 권한부 역슬래시 -> 꼬리의 `\`·`"` -> `@`(user_info). 공용 표 `page_handoff_url_vectors.json`에 8건을 더했다(역슬래시 3, 큰따옴표 3, 호스트 큰따옴표 1, 질의만 큰따옴표 1). **core 대조**: core 커밋 75378f2의 `shared_validation_table` 새 7건(`/a\b`, `/?q=a\b`, `/#a\b`, `/a"b`, `/?q="x"`, `/#"`, `exa"mple`)과 같은 입력·기대값이다(표에는 `https://a.com?q="1` 1건을 더 두었다: core 시험 `double_quote_rejected...`와 같은 결과). 표 파일 자체를 Rust가 읽지는 않으므로(옮겨 적은 사본) 둘이 갈라지지 않게 core가 바뀌면 이쪽을 맞춘다. 받은 PAGE_HANDOFF의 `title` 300자 초과는 형식 오류가 아니라 **자른다**(앞 300코드포인트, 제어 문자는 공백; `app`은 128). 낡은 앱 쪽 core 와 차이가 나면 core가 기준.
99. **쉬운 말**: "준비 중 (다음 단계)" -> "준비 중", "옆 손잡이로 넘기기" -> "화면 옆 버튼으로 바로 보내기". 등록한 노트북이 0대면(`LinkPrefs.hasPeers` 거짓) "먼저 노트북을 등록해 주세요"(연결 끊김과 구분; hasPeers는 보류 중인 해제만 있어도 참이라 그런 드문 경우는 "연결되어 있지 않아요"로 나온다). **한계**: 토스트와 AlertDialog의 글자 모양·크기는 시스템 글꼴을 따르므로 앱 글꼴 크기 설정이 적용되는지 보장하지 못한다(큰 글씨를 쓰는 사용자는 시스템 설정의 글꼴 크기를 키워야 한다). 설정 카드·전송 탭(Compose) 글자는 앱 설정을 따른다.
100. **[보안 메모, 코드 변경 없음] 공유 인텐트로 오는 주소**: `ShareReceiverActivity`는 exported `ACTION_SEND`라 폰의 다른 앱도 공유 인텐트로 주소를 보낼 수 있다. 노트북은 **신뢰 사이트(https, 기본 포트)면 확인 없이 바로 연다**(이때도 열리는 것은 신뢰 사이트의 임의 경로뿐이고, 처음 보는 사이트·http·다른 포트는 노트북이 확인 카드로 묻는다). 폰에서 한 번 더 묻는 확인 창은 **넣지 않기로 했다**: 사용자가 공유 메뉴를 누르는 평소 흐름의 편의를 우선하고, 폰에 악성 앱이 이미 깔려 있다는 전제는 이 위협 모델 밖이다(그 앱은 같은 권한으로 더 큰 일을 할 수 있다). 완화로 이미 있는 것: 주소 검증(스킴·사용자 정보·제어문자 거부), 설정의 사용 스위치(끄면 공유 메뉴도 막힘), 노트북의 사이트별 확인.
101. **[미룸]** (지금 하지 않고 기록만)
    - 스킴 없는 주소(`example.com/a`)에 자동으로 `https://`를 붙이기: 지금은 "http나 https로 시작하는 주소만"이라고 거절한다. 붙이면 의도와 다른 사이트로 가는 위험(오타·내부 이름)이 있어 결정이 필요하다.
    - 한글이 바로 붙은 공유 글(`https://a.com/가나다를 보세요`)에서 주소 끝: 지금은 공백·`<>"`에서만 끊어 한글 조사까지 주소에 들어간다(그 주소가 규칙에 맞으면 그대로 보낸다). 경계를 한글에서 끊으면 한글 경로 주소가 잘리는 반대 문제가 있다.
    - 낡은 노트북 안내의 정확성: 중계로 받은 상대의 `features`가 빈 목록이면(기능을 알리지 않는 앱) 막지 않고 보내므로 "노트북 앱이 이 기능을 아직 몰라요"가 안 뜨고 `SENT_NO_ACK`로 끝난다.
    - 전송 탭·기록에 **기기 이름이 없다**(여러 대일 때 어느 노트북이 열었는지): 결과 ACK에 이름이 없어 노트북 쪽 규격이 필요하다.
    - **CI 상호운용 건너뜀 위험**: 상호운용 시험(`LB_PEER_CLI`·`LB_PAIR_CLI`·`LB_LINK_CLI`·`LB_RELAY_MOCK`)은 환경변수가 없거나 낡은 바이너리면 **조용히 건너뛴다**. `.github/workflows/build-android.yml`을 확인했다: "테스트 + 디버그 빌드" 단계에 네 변수를 모두 `desktop/target/debug/examples/…`로 주고, 앞 단계가 cargo로 빌드한 뒤 `test -x`로 파일 존재를 확인한다. 즉 CI에서는 변수가 주어지지만, **시험이 실제로 돌았는지(건너뛰지 않았는지)를 확인하는 단계는 없다**(바이너리가 있어도 `HANDOFF_OPEN`이 없으면 `PageHandoffInteropTest`는 건너뜀). 건너뜀 수가 0인지 보는 검사를 CI에 넣는 것을 권한다.
