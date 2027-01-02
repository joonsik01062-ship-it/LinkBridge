package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals

class VoiceNearTest {
    /** 2027-01 사용자의 폰(S25 Ultra) 연습에서 나온 틀린 말들. */
    private val misses = listOf(
        "새 탭" to "세", "새 탭" to "스", "새 탭" to "스텝", "탭 닫아" to "셋", "탭 닫아" to "챕터다", "탭 닫아" to "뜻하다", "탭 닫아" to "뜯어서",
        "탭 닫아" to "짜", "탭 닫아" to "탭하다", "탭 닫아" to "듣더라", "뒤로 가" to "스텝", "뒤로 가" to "기로가", "새로 고침" to "새탭",
        "메모장 열어" to "엠보", "메모장 열어" to "내부", "메모장 열어" to "무전유", "메모장 열어" to "내 모습 열어", "크롬 열어" to "메모장 열어",
        "다시 재생" to "택시 재생", "창 최소화" to "청", "창 최소화" to "장투 좋아", "창 최소화" to "전투 좋아", "창 최소화" to "정체소아",
        "창 최소화" to "장치 좋아", "창 최소화" to "당최 소화", "네이버 켜" to "네버 켜", "일시 정지" to "육시 정지", "일시 정지" to "의지 정지",
        "10초 뒤로" to "추티로", "10초 뒤로" to "10도 뒤로", "10초 앞으로" to "14%", "10초 앞으로" to "짭프로", "소리 줄여" to "초리주여",
        "스크롤 올려" to "크로 올려", "전체 화면" to "전치하면", "전체 화면" to "전자면",
    )

    @Test fun `틀렸던 말 가운데 소리가 뚜렷이 가까운 것만 되살린다`() {
        val back = misses.filter { (want, heard) -> VoiceFast.same(want, listOf(heard)) }
        println(back.joinToString { "${it.second}→${it.first}" })
        assertEquals(RECOVERED, back.map { it.second })
    }

    @Test fun `한 번 잘못 들은 말이 다른 일이 되지 않는다`() {
        for ((want, heard) in misses) {
            val fixed = VoiceFast.correct(listOf(heard))
            if (fixed.first() != heard) assertEquals(true, VoiceFast.same(want, fixed), "$heard → ${fixed.first()}")
        }
    }

    @Test fun `보통 이야기는 시키는 말로 바꾸지 않는다`() {
        for (t in listOf(
            "오늘 뭐 먹지", "택시 잡아", "크로아티아", "육지 정리", "유튜브", "네이버", "메모장", "유튜브 꺼", "네이버 꺼", "다음 영화", "뒤로 와", "소리 키웠어", "스크롤 내렸어","일시불이야", "새 옷 샀어", "네 말이 맞아", "메모해 놨어", "크림 발라", "다시 생각해", "전체적으로 괜찮아",
            "소리가 좋네", "뒤로 가면 안 돼", "유튜버 같아", "창문 좀 봐", "다음에 보자", "음식 나왔어", "새 책 샀다", "네 번 해", "일자 정리", "다 재밌어",
            "장치 좋아", "전자레인지", "이지스 날씨 어때?",
        )) assertEquals(listOf(t), VoiceFast.correct(listOf(t)), t)
    }

    @Test fun `후보 중에 이미 시키는 말이 있으면 손대지 않는다`() {
        assertEquals(listOf("초리주여", "새 탭"), VoiceFast.correct(listOf("초리주여", "새 탭")))
    }

    @Test fun `이름을 붙인 말은 이름을 남긴다`() {
        assertEquals("이지스 소리 줄여", VoiceFast.correct(listOf("이지스 초리주여")).first())
    }

    private companion object {
        val RECOVERED = listOf("택시 재생", "네버 켜", "육시 정지", "의지 정지", "10도 뒤로", "초리주여", "크로 올려", "전치하면")
    }
}
