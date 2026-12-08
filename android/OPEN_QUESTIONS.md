# android/ 열린 질문과 미검증 항목 (제작 부서, 1단계 뼈대)

범례: [규격] 규격이 모호하거나 어긋남 / [실기기] 실기기에서만 확인 가능(이번 단계 코드는 빌드·JVM 시험만 통과, **실기기 미검증**) / [후순위] 일부러 미룸

## [규격] 규격·벡터 관련
1. **SAS·서명 대상의 `role` 문자열 인코딩**: 4.4는 `lp(role)`에 `"new"`/`"existing"`(ASCII)로 적었고 TV-08도 같다. 구현은 따른다. 이상 없음(확인용 기록).
2. **TV-06 `commit_cases`의 3번째 사례(`commit_bound_to_existing_key`)**: 커밋값은 다른 SPKI로 만든 것이고 검증은 다른 SPKI로 한다(기대 `false`). 그래서 "커밋 재계산값 == commit_hex"는 `expect_valid=true`인 사례에만 단언한다. 벡터 설명(`description`)에 이 구조가 적혀 있지 않아 추측으로 처리했다 → 벡터 생성기 쪽에 한 줄 주석을 요청한다.
3. **TV-02의 "인증 후 모르는 유형"**: 규격 표(7장)는 1005를 "무시 후 ERROR(필수 유형이면)", 비치명으로 적었다. 벡터는 `error: 1005`만 요구하고 본문 폐기 방식은 정하지 않는다. Kotlin `Header.validate`는 길이 검사를 통과한 뒤 `ERR_UNKNOWN_TYPE`을 던질 뿐이고, **본문을 읽어 버리고 연결을 유지**하는 책임은 아직 없는 호출 측(연결 루프)에 있다. 연결 루프 구현 때 규격 한 줄 확정 필요.
4. **`request_id`의 Kotlin 표현**: uint64를 `Long`(부호 없는 의미)으로 담고 문자열은 `toUnsignedString`. 단조 카운터 영속화·1000개 예약(1.2)은 아직 구현하지 않았다(저장소 설계 필요).
5. **TLS exporter(채널 바인딩) 접근 방법이 안드로이드에 없음**: 4.4는 `EXPORTER-LinkBridge-pair-v1` exporter 32바이트를 SAS·증거·서명에 넣도록 **확정**했다. 안드로이드 공개 API(`SSLSocket`)에는 RFC 8446 exporter 함수가 없다(JDK도 없음). 플랫폼 내장 Conscrypt는 숨겨진 API다. 선택지: (a) 앱에 Conscrypt(`org.conscrypt:conscrypt-android`)를 번들해 `Conscrypt.exportKeyingMaterial` 사용(APK 수 MB 증가, 이 경우 TLS 스택이 바뀌므로 실험 (d)도 그 스택으로 재시험), (b) 규격에서 exporter를 빼고 다른 채널 바인딩을 쓰도록 개정. **이번 단계는 exporter를 외부 입력(32바이트)으로만 받는다. 결정이 나기 전에는 페어링 구현을 시작할 수 없다.** (규격 부록 B에 이미 "[검증 필요]"로 있음)
6. **ECDSA 서명 형식**: 4.2는 r||s 64바이트. `EcdsaSig`로 DER<->r||s 변환을 구현했고 JVM에서 200개 서명 왕복으로 시험했다. Keystore가 내는 DER가 항상 최소 인코딩인지는 [실기기] 확인.
7. **자체서명 인증서의 이름·시간·확장**: 규격은 "이름·만료 무시, 키만 고정"이라고만 한다. 구현은 `CN=LinkBridge`, 유효기간 -1일~+100년(2050년 이후는 GeneralizedTime), 확장 없음, 서명 ecdsa-with-SHA256으로 정했다. 맥(rustls)·Windows 쪽이 이 인증서를 파싱하는지는 desktop 팀과 상호 시험 필요(webpki는 확장 없는 v3 인증서나 EE 인증서의 일부 조건에 엄격할 수 있음 → 커스텀 검증기 사용 전제).
8. **`ACCESS_WIFI_STATE` 생략**: 규격 3.3 표는 안드로이드에 `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`, `INTERNET`, `ACCESS_NETWORK_STATE`를 적었다. 규칙("쓰지 않는 권한은 넣지 않음")에 따라 코드가 실제로 쓰는 `INTERNET`, `CHANGE_WIFI_MULTICAST_STATE`, `NEARBY_WIFI_DEVICES`(neverForLocation)만 선언했다. NSD·MulticastLock이 `ACCESS_WIFI_STATE` 없이 되는지 [실기기] 확인. 안 되면 그때 추가한다.
9. **NSD 서비스 타입 끝 점**: 규격 3.1도 [검증 필요]. 실험은 `_linkbridge._tcp.`(끝 점 있음)로 등록·탐색하고, 발견 시 돌아오는 `serviceType` 원문을 결과에 찍는다.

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
- (d)에서 Keystore 키로 TLS 서명이 실패하면 가장 먼저 의심할 것: 키의 `DIGEST_NONE` 허용 여부(Conscrypt가 NONEwithECDSA 경로를 쓰는 기기가 있음). 코드는 `SHA256`+`NONE`을 모두 허용해 두었다.
- (d)의 오류 분류(`LbTls.classify`)는 예외 메시지 문자열을 보고 원인을 추정한다. Conscrypt의 메시지가 JDK와 달라 `OTHER`/`HANDSHAKE_FAILED`로 떨어질 수 있다 → 실기기에서 나온 원문으로 분류 규칙 보강 필요.
- TLS 1.3에서는 서버의 클라이언트 인증 거절이 클라이언트에게 첫 읽기 때 드러나므로 시험 프로토콜은 핸드셰이크 뒤 한 줄(`LB-TLS-TEST` / `OK …`)을 주고받는다.

## 환경 메모
- 이 저장소의 빌드는 JDK 21(툴체인 자동 다운로드 없음) + Android SDK(cmdline-tools 11076708, platform 35, build-tools 35.0.0). `android/local.properties`는 `.gitignore`로 제외되어 있으니 각자 `sdk.dir`를 만들어야 한다.
- 수동 TLS 시험 서버는 "허용할 상대 지문"을 비우면 아무 상대나 받는다(시험 전용). 같은 Wi-Fi의 낯선 기기가 `LB-TLS-TEST` 한 줄 핑퐁만 할 수 있다. 실험 화면을 쓴 뒤 서버 중지.
