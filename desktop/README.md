# LinkBridge 노트북 앱 (맥·Windows 공용, Tauri 2) - 1단계 뼈대

## 구조
- `ui/` 바닐라 HTML/CSS/JS(빌드 단계 없음). 좌측 목록(기기/전송/설정) + 우측 상세, 다크/라이트, 한국어. 동작하지 않는 기능은 "준비 중"으로 비활성 표시.
- `lb-net/` Tauri 무관 Rust 크레이트: 자체서명 P-256 인증서(rcgen)와 지문(SPKI DER SHA-256, lb-core 사용), keyring 저장 시도, rustls 1.3 지문 고정 mTLS(ALPN `lb/1`), mdns-sd 광고·탐색. `cargo test -p lb-net`로 검증.
- `src-tauri/` Tauri 앱(설정 > 실험 화면에서 호출하는 실험용 명령들). `../core`(lb-core)와 `lb-net`에 의존.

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
