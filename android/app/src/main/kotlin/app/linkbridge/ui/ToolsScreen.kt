package app.linkbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * "도구" 탭: 노트북 조종이 아닌 연동 기능들(규격 밖 아이디어 목록 4~43번). 조종 기능은 [TransferScreen]에 둔다.
 * 각 기능 묶음은 자기 구역에만 카드를 추가한다(병합 충돌을 줄이기 위해 구역을 나눴다). 카드는 별도 파일의 `@Composable` 한 개.
 */
@Composable
fun ToolsScreen() {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("도구", style = MaterialTheme.typography.headlineMedium)
        Text("노트북을 조종하지 않는 연동 기능이에요. 노트북과 연결된 상태에서 써요.", style = MaterialTheme.typography.bodyMedium)

        // ── 구역 A: 빠른 전달 (열기·검색, 작업 주머니, 서명, 받아쓰기)
        app.linkbridge.ui.tools.OpenSearchCard()
        app.linkbridge.ui.tools.PocketCard()
        app.linkbridge.ui.tools.SignatureCard()
        app.linkbridge.ui.tools.DictationCard()
        // ── /구역 A

        // ── 구역 B: 노트북 지킴이·상태 (지킴이, 끝나면 알림, 느린 노트북, 배터리 구조대, 조건 예약, 집중 모드, 지문 열쇠)
        app.linkbridge.ui.tools.ToolsBSection()
        // ── /구역 B

        // ── 구역 C: 보호·정리 (안전 금고, 타임라인, 보내기 전 검사, 공지 일정). 작업 바통·NFC·두드리기는 제외(사용자 판단).
        app.linkbridge.ui.tools.VaultCard()
        app.linkbridge.ui.tools.PreflightCard()
        app.linkbridge.ui.tools.NoticeCard()
        // ── /구역 C

        // ── 구역 D: 소리 넘겨받기
        app.linkbridge.ui.tools.AudioCastCard()
        // ── /구역 D

        // ── 구역 E: 통합 입력 (노트북 키보드·마우스로 이 폰 조작)
        app.linkbridge.ui.tools.UniInputCard()
        // ── /구역 E

        // ── 구역 F(배치 A): 카메라·사진으로 현실과 잇기 (오려 붙이기, 색 뽑기, 실물 바로가기; 글자 인식·자세·손짓은 설명 카드)
        app.linkbridge.ui.tools.BatchASection()
        // ── /구역 F
        // ── 구역 BB: 배치 B (연결 주치의, 발표 코치, 휙 던지기, 책상 스티커, 책상 두드리기, 소음 감지) — 한 블록
        app.linkbridge.ui.tools.BatchBSection()
        // ── /구역 BB
        // ── 구역 F: 글과 명령 (폰이 친 명령을 노트북이 실행, 규격 2.21)
        app.linkbridge.ui.tools.CmdCard()
        // ── 구역 F: 규칙·자동화·도우미 (오류 해결사, 말로 규칙 만들기, 복습 퀴즈, 작업 바통, 타임캡슐·동작 녹화, 상황 알아채기)
        app.linkbridge.ui.tools.BatchDSection()
        // ── 구역 F(배치 C): 내 자료 찾기·질문, 화면 조준해서 가져오기
        app.linkbridge.ui.tools.FindSection()
        // ── /구역 F
    }
}
