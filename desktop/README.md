# LinkBridge 노트북 앱 (맥·Windows 공용, Tauri 2) - 1단계 뼈대

## 구조
- `ui/` 바닐라 HTML/CSS/JS(빌드 단계 없음). 좌측 목록(기기/전송/설정) + 우측 상세, 다크/라이트, 한국어. 동작하지 않는 기능은 "준비 중"으로 비활성 표시.
- `lb-net/` Tauri 무관 Rust 크레이트: 자체서명 P-256 인증서(rcgen)와 지문(SPKI DER SHA-256, lb-core 사용), keyring 저장 시도, rustls 1.3 지문 고정 mTLS(ALPN `lb/1`), mdns-sd 광고·탐색. `cargo test -p lb-net`로 검증(`--features open-pin-test`도 통과).
- `src-tauri/` Tauri 앱(설정 > 실험 화면에서 호출하는 실험용 명령들). `../core`(lb-core)와 `lb-net`에 의존.

## 기기 등록(페어링, 기존 기기 역할)
노트북이 페어링 모드를 켜고 코드·QR을 보여 주면, 폰(새 기기)이 연결해 숫자 6자리(SAS)를 맞춰 보고 등록한다(규격 4장).
- 화면: `기기` 탭의 **폰 등록하기** 카드 -> [폰 등록 시작] -> QR + 코드(4-4-4-4) + 주소 + 남은 시간 + 단계 표시 -> 숫자 6자리(123 456처럼 3자리씩)와 [같아요][달라요](누를 수 있을 때만 켜짐) -> 결과. 접이식 '폰이 연결을 못 할 때' 도움말(같은 Wi-Fi, 공용 Wi-Fi·기기 간 통신 차단, VPN, Windows 방화벽). 아래 **등록된 기기** 목록과 "이 노트북에서 삭제"(두 번 눌러 확인).
- 코드: `lb-net/src/pair.rs`(ALPN `lb-pair/1` 서버, 규칙은 전부 `lb_core::pair_state::PairingMode`가 강제), `lb-net/src/appstore.rs`(저장), `src-tauri/src/lib.rs`(`pair_start/pair_status/pair_decide/pair_cancel/devices_list/device_remove`), `ui/`.
- 모드는 사용자가 켠 동안만 포트를 연다(47810 우선, 안 되면 임의). 120초가 지나거나, 코드가 모드 전체에서 5번 틀리거나, 완료·실패·취소(그만하기, 다른 탭으로 이동, 창 닫기, 앱 종료)하면 바로 포트와 mDNS 광고(`m=pairing`)를 닫고 코드를 버린다. 연결은 PAIR_REQUEST를 보낸 진행 중 1개(나머지는 ERR_PAIR_BUSY, 요청 전 연결은 새 연결이 밀어냄, PAIR_REQUEST 전 유휴 5초, 핸드셰이크 중 연결 2개·같은 IP 1개), 8대여도 이미 등록한 폰의 다시 등록은 허용, 사설 주소(10/8, 172.16/12, 192.168/16, 169.254/16, IPv6 ULA·링크로컬)에서 온 연결만 받는다. **IPv6 수신은 아직 하지 않는다**(IPv4 `0.0.0.0`만 연다, 판정 함수만 IPv6 주소를 안다).
- 보안: 상대 공개키가 TLS 인증서 키와 다르면 거부, 코드 증거에 TLS exporter가 묶여 있어 다른 연결로 옮겨 쓸 수 없음, 서명은 `verify_peer_confirm` 한 곳에서만 검증, 양쪽 확인이 끝나도 '대기'이고 **RELAY_KEY(32바이트 난수)에 대한 폰의 `ok:true` 응답을 받은 뒤에만** 저장한다(응답 없음·거절·끊김이면 아무것도 저장하지 않고 실패로 알림). 페어링 연결은 PAIR_*/RELAY_KEY/ERROR/BYE 외에는 처리하지 않는다(그 밖의 유형은 ERR_PRE_AUTH_TYPE).
- 저장 위치: 목록(이름·종류·공개키·지문·key_epoch·등록 시각·삭제 기록)은 앱 데이터 폴더의 `devices.json`, 이 기기의 키·기기별 `relay_key`는 OS 보안 저장소(맥 키체인/Windows 자격 증명 관리자). 삭제는 **이 노트북에서만** 지우고 key_epoch 하한(`revoked`)을 남긴다. 상대에게 해제(UNPAIR)를 알리는 기능은 아직 없고 화면에도 그렇게 적혀 있다(폰에서도 지워야 함). 신원이 반쪽이면 화면에서 [초기화하고 다시 시작](2단계 확인, 등록 기기도 지워짐).
- 지금 안 되는 것: UNPAIR 전송, RELAY_KEY 재전송(`lb/1` 구현 뒤 과제. 지금은 응답을 못 받으면 저장 없이 실패), 평상시 `lb/1` 연결 서버, 백업 복원 감지(규격 1.2). `desktop/OPEN_QUESTIONS.md` 참고.

### 시험용 명령줄 `pair_cli` (안드로이드 상호운용 시험)
```
cargo build -p lb-net --example pair_cli --features open-pin-test
pair_cli serve [--store-dir DIR] [--host IP] [--port N] [--mdns] [--timeout-secs N]
```
페어링 모드를 켜고 stdout에 한 줄씩 출력한다: `CODE <16자>`, `ADDR <ip:포트>`, `FP <hex64>`, (SAS가 나오면) `SAS <6자리>` — SAS는 자동으로 "같아요" 처리 — 성공하면 `PAIRED <device_id>` 후 종료 코드 0, 실패는 `FAILED <사유>`(종료 1), 시간 초과 `FAILED 시간 초과`(종료 2, 기본 300초). 기본 주소는 127.0.0.1이고 루프백 연결을 받는다(시험 전용이라 feature `open-pin-test` 필요, 제품 앱은 이 옵션을 쓰지 않는다). 저장소는 `--store-dir`(없으면 임시 폴더)이며 비밀도 그 폴더의 파일에 둔다(OS 보안 저장소 아님).

## 개발
```
cd desktop
cargo test -p lb-net                      # 어디서나(GUI 라이브러리 불필요)
npx @tauri-apps/cli@2.13.0 dev            # 맥/Windows에서 앱 실행
```
리눅스에서 Tauri를 빌드하려면 libwebkit2gtk-4.1-dev, libgtk-3-dev 등이 필요합니다.
개인키는 로그와 화면에 출력하지 않으며, 지문과 저장 성공/실패 문구만 표시합니다.

## 맥에서 처음 실행 (서명·공증 없는 빌드)
1. 내려받은 앱을 응용 프로그램 폴더로 옮기고 실행하면 "확인되지 않은 개발자" 경고가 뜹니다.
2. 시스템 설정 > 개인정보 보호 및 보안 > 아래쪽 "그래도 열기"를 누릅니다(또는 앱을 우클릭 > 열기). 막히면 터미널에서 `xattr -dr com.apple.quarantine /Applications/LinkBridge.app`.
3. 로컬 네트워크 권한: 앱 번들에 `NSLocalNetworkUsageDescription`과 `NSBonjourServices`(`_linkbridge._tcp`)가 들어 있습니다(`src-tauri/Info.plist`). 처음 mDNS를 쓸 때 뜨는 "로컬 네트워크 허용" 창에서 허용하세요. 거부했다면 시스템 설정 > 개인정보 보호 및 보안 > 로컬 네트워크에서 켭니다. (맥은 실기기 미확인)

## Windows
- SmartScreen 경고: "추가 정보" > "실행".
- 방화벽: 앱 첫 실행 때 뜨는 팝업에서 "개인 네트워크"를 허용하되, **팝업만으로는 폰→노트북 접속이 안 될 수 있습니다**(실기기에서 시간 초과 확인). 그럴 때 관리자 권한 명령 프롬프트(cmd)에서 규칙을 직접 추가하세요.
  ```
  netsh advfirewall firewall add rule name="LinkBridge test" dir=in action=allow protocol=TCP localport=5962 profile=private remoteip=localsubnet
  netsh advfirewall firewall add rule name="LinkBridge mDNS" dir=in action=allow protocol=UDP localport=5353 profile=private remoteip=localsubnet
  ```
  되돌리기:
  ```
  netsh advfirewall firewall delete rule name="LinkBridge test"
  netsh advfirewall firewall delete rule name="LinkBridge mDNS"
  ```
- 네트워크 프로필이 "공용"이면 위 규칙(`profile=private`)이 적용되지 않습니다. 설정 > 네트워크 및 인터넷 > Wi-Fi > (연결된 네트워크) 에서 네트워크 프로필을 "개인"으로 바꾸세요. 집·개인 공유기에서만 바꾸고, 카페·학교 같은 공용 Wi-Fi는 바꾸지 마세요.
- 제품 설치기는 이 규칙을 직접 만들고 제거 시 지우도록 할 예정입니다(`docs/STATE.md` 미완료 과제).

## 실기기 검증 상태
기준은 `docs/STATE.md`의 '실기기 시험 결과'입니다.
- Windows 확인됨: 자격 증명 관리자 저장·재읽기, 로컬 mTLS, 갤럭시↔Windows 같은 Wi-Fi 양방향 mTLS(exporter 일치), mDNS 상호 발견(방화벽 규칙 적용 후).
- 맥 미확인: 키체인 저장, 로컬 네트워크 권한 창, mDNS, 설치파일 실행(맥 기기 없음).
- Windows에서도 미확인: 설치파일(MSI/NSIS) 실행, 방화벽 규칙을 설치기가 만드는 흐름.
