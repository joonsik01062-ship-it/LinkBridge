# 제작 노트: 배치 A (도구 탭 구역 F, 카메라·사진)

**모든 항목은 코드·JVM 단위 시험·컴파일까지만 했고 실제 폰·노트북에서는 확인하지 못했다(미확인).** Compose 화면은 시험하지 못했다.

## 의존성 조사 (오프라인 gradle 캐시, `~/.gradle/caches/modules-2/files-2.1`)
있는 것: `com.google.mlkit:barcode-scanning-common`·`vision-common`·`common`, `play-services-code-scanner`(QR용 Google 스캐너, 이미 사용 중). 안드로이드 기본 API(ImageDecoder, 시스템 사진 선택·카메라 앱 계약).
**없는 것**: ML Kit text-recognition(-korean), ML Kit pose-detection, MediaPipe(tasks-vision, `.task` 모델), CameraX. 그래서 5·35·36은 만들지 않았다(가짜 금지). 새 외부 의존성·새 권한·새 MsgType은 **추가하지 않았다**.

## 아이디어별 상태
| 번호 | 기능 | 상태 | 내용 |
|---|---|---|---|
| 5 | 현실 복붙(글자 인식) | **막힘(차단)** | 한국어 글자 인식 모델이 앱에 없음. 도구 탭에 "지금은 쓸 수 없어요 + 필요한 것" 설명 카드만 둠(버튼 없음). 필요: `com.google.mlkit:text-recognition-korean`(번들) + CameraX. 붙이면 "인식 → 수정 칸 → 기존 `sendQuickText(TYPE_TEXT)`"로 연결하면 됨(수정 칸·전송은 `DictationCard` 참고) |
| 15 | 현실 오려 붙이기 | **완료(코드·시험만)** | 사진 고르기/시스템 카메라로 한 장 → 손가락으로 윤곽 그리기 → 안쪽만 남긴 투명 PNG(윤곽 상자로 잘림) → 미리보기 → 노트북 클립보드(그림) 또는 파일. 기존 `sendQuickBytes`(QUICK 청크, `quick_image`) 재사용. 자동 배경 제거 아님(화면에 명시) |
| 21 | 현실 색 뽑기 | **부분** | 사진 고르기/시스템 카메라로 한 장 → 누른 곳 둘레 작은 정사각형 평균색 → `#RRGGBB`·rgb()·가까운 색 이름(대략) → 노트북 클립보드(`clip_text`) 또는 폰 복사. **실시간 카메라 미리보기는 아님**(CameraX 없음) |
| 26 | 실물 바로가기 | **완료(코드·시험만)** | Google QR 스캐너로 등록(이름·동작: 노트북에서 주소 열기 / 노트북 클립보드에 글) → 비추기. 등록과 정확히 같은 QR만 반응, 아니면 "아무것도 열지 않았어요". 실행 전 항상 확인창. 주소 열기는 기존 `sendPageHandoffAsync`(노트북 쪽 신뢰·확인 그대로), 글은 `clip_text`. 30개까지, 폰 SharedPreferences `object_shortcut`(암호화 안 함, 비밀은 넣지 말 것) |
| 35 | 자세 지킴이 | **막힘(차단)** | ML Kit 자세 인식이 앱에 없음. 설명 카드만. 필요: `com.google.mlkit:pose-detection`(번들) + CameraX. 만들 때 지킬 것: 영상 저장 안 함, 카메라 켜짐 표시 항상, 진단용 아님 문구, 화면을 벗어나면 카메라 정지 |
| 36 | 손짓 리모컨 | **막힘(차단)** | MediaPipe 라이브러리와 제스처 `.task` 모델이 캐시에 없고 이 환경에서 받을 수 없음. 설명 카드만. 필요: `com.google.mediapipe:tasks-vision` + `gesture_recognizer.task`(assets) + CameraX. 실행은 1초 유지 후(미구현) |

## 카메라·개인정보 방침(구현한 범위)
- 앱이 **직접 카메라를 열지 않는다**(CAMERA 권한 없음, 매니페스트 변경 없음). 사진은 시스템 사진 선택 화면 또는 시스템 카메라 앱(`TakePicturePreview`, 작은 미리보기 사진, 아무것도 저장되지 않음)으로만 받고 메모리에서만 쓴다. 저장하는 것은 26의 등록 목록뿐이며, 사용자가 보내기를 누르기 전에는 노트북에 아무것도 가지 않는다.
- 15는 사진 긴 변 1000px, 21은 800px로 줄여 읽는다(찍은 미리보기 사진은 원래 작음 → 오리기 품질이 낮을 수 있으니 [사진 고르기] 권장).
- 항상 켜진 카메라 표시·카메라 정지 처리는 실시간 카메라를 쓰는 35·36을 만들 때 필요하다(지금은 해당 없음).

## 코드 위치
- 순수 규칙: `android/lbcore/.../core/BatchA.kt`(`Cutout`·`ColorPick`·`ObjectShortcut`), 시험 `BatchATest`(9개, 통과).
- 화면: `android/app/.../ui/tools/BatchASection.kt`(구역 + 설명 카드), `BatchAVision.kt`(15·21·26).

## 실기기에서 해 볼 순서
0. 노트북 앱에서 "폰이 보낸 글·그림 받기" 켜기, 같은 Wi-Fi 직접 연결.
1. 15: [오리기 시작] → [사진 고르기] → 물건을 한 바퀴 그리기 → [오리기] → 회색 위로 모양 확인 → [노트북 클립보드로] 후 워드·그림판 붙여넣기 / [파일로] 후 다운로드\LinkBridge 확인. 너무 작게 그리면 안내 문구가 나오는지. 큰 사진(수 MB)에서 느리지 않은지.
2. 21: 사진을 고르고 색이 알려진 물건(예: 빨간 컵) 누르기 → 코드·색 이름 확인 → 노트북 클립보드로 → 메모장에 Ctrl+V. 사진 밖 눌렀을 때 안내.
3. 26: 아무 QR(예: 인쇄한 https 주소 QR)을 [물건 등록] → 이름·동작 → [물건 비추기]로 같은 QR → 확인창 → 노트북에서 열림. 다른 QR을 비추면 "등록된 물건이 아니에요". Play 서비스 없는 기기는 안내 문구. 노트북 연결을 끊고 실행했을 때 안내.
4. 5·35·36: 카드가 "지금은 쓸 수 없어요"와 이유를 보여 주고 눌러 볼 버튼이 없는지.

## 병합 시 충돌 가능 지점
- `android/app/.../ui/ToolsScreen.kt`: 구역 E 뒤에 구역 F 블록(주석 포함 3줄) 추가. 다른 팀도 같은 자리에 구역을 붙이면 줄 순서만 정리하면 된다.
- 나머지는 새 파일(`BatchA.kt`, `BatchATest.kt`, `BatchASection.kt`, `BatchAVision.kt`, 이 문서)이라 충돌 없음. 구역 B와 같은 `private val main`/`bg` 이름은 파일 안 private이라 겹치지 않는다.
