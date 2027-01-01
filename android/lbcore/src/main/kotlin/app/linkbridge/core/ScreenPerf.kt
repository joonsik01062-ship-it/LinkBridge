package app.linkbridge.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 화면 지연 줄이기의 폰 쪽 순수 로직(규격 2.40, features `screen_cursor`). Rust `lb-net/src/screen_perf.rs`와 같은 규칙이다.
 * 메시지 읽기·만들기, 시계 맞춤(NTP 방식), 단계별 시간 통계, 커서 위치 예측(폰 터치 우선), 지연 표시줄 문장.
 */
object ScreenPerf {
    const val FEATURE = "screen_cursor"

    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))
    private fun num(o: Json.Obj, k: String): Long? = (o[k] as? Json.Num)?.text?.toDoubleOrNull()?.toLong()

    fun pingBody(sessionId: String, c0Us: Long): ByteArray =
        obj("session_id" to Json.Str(sessionId), "c0" to Json.Num(c0Us.toString())).toBytes()

    /** 커서: 위치는 캡처 모니터 안 0~65535, 모양 번호는 규격 2.40 표. */
    class Cursor(val sessionId: String, val n: Long, val x: Int, val y: Int, val shape: Int, val visible: Boolean, val tUs: Long, val ia: Long = 0, val blocked: String? = null)

    fun parseCursor(body: ByteArray): Cursor? = runCatching {
        val o = Json.parseObject(body)
        val sid = (o["session_id"] as? Json.Str)?.v?.lowercase() ?: return null
        Cursor(
            sid, num(o, "n") ?: return null,
            (num(o, "x") ?: return null).toInt().coerceIn(0, 65535), (num(o, "y") ?: return null).toInt().coerceIn(0, 65535),
            (num(o, "sh") ?: 0).toInt().coerceIn(0, 255), (num(o, "v") ?: 1) != 0L, num(o, "t") ?: 0, num(o, "ia") ?: 0,
            BlockNotice.known((o["blocked"] as? Json.Str)?.v),
        )
    }.getOrNull()

    /**
     * 노트북이 입력이 막혔다고 알릴 때(커서 메시지의 선택 필드 `blocked`, 규격 2.40.6)의 한 줄 안내와 반복 억제.
     * 값: `elevated`(앞 창이 관리자 권한) · `failed`(입력 주입이 계속 실패: 잠금 화면 등). 모르는 값·없음은 안내하지 않는다.
     * 'LinkBridge를 관리자로 실행' 안내는 보안상 하지 않는다.
     */
    object BlockNotice {
        const val ELEVATED = "elevated"
        const val FAILED = "failed"
        /** 노트북의 금융 보안 프로그램이 원격 입력을 막는다. */
        const val AHNLAB = "ahnlab"
        const val SECURITY = "security"
        /** 같은 이유의 안내는 이 시간(ms)에 한 번만. */
        const val REPEAT_MS = 30_000L

        fun known(v: String?): String? = v?.takeIf { it == ELEVATED || it == FAILED || it == AHNLAB || it == SECURITY }

        fun message(reason: String): String? = when (reason) {
            ELEVATED -> "앞 창이 관리자 권한이라 조종이 안 돼요. 그 창을 일반 권한으로 열거나 노트북에서 직접 조작하세요"
            AHNLAB -> "AhnLab Safe Transaction 이 원격 입력을 막고 있어요. 쓰지 않을 때는 노트북에서 그 프로그램을 종료/삭제하세요(은행 사이트에서 다시 설치돼요)"
            SECURITY -> "노트북의 보안 프로그램이 원격 입력을 막고 있어요. 쓰지 않을 때는 그 프로그램을 종료하세요"
            FAILED -> "노트북 잠금 해제 필요: 지금은 노트북이 조종을 받지 못해요"
            else -> null
        }
    }

    /** 이유별로 30초에 한 번만 안내하게 한다(시각은 단조 시계 ms). 새 화면 보기 세션이 시작될 때([reset]) 기록을 비워 다음에 바로 안내한다(정상으로 돌아왔다고 해서 따로 풀리지는 않는다). */
    class BlockThrottle {
        private val last = HashMap<String, Long>()

        @Synchronized
        fun shouldShow(reason: String?, nowMs: Long): Boolean {
            val r = BlockNotice.known(reason) ?: return false
            val prev = last[r]
            if (prev != null && nowMs - prev < BlockNotice.REPEAT_MS) return false
            last[r] = nowMs
            return true
        }

        @Synchronized
        fun reset() = last.clear()
    }

    class Pong(val sessionId: String, val c0: Long, val s1: Long, val s2: Long)

    fun parsePong(body: ByteArray): Pong? = runCatching {
        val o = Json.parseObject(body)
        Pong((o["session_id"] as? Json.Str)?.v?.lowercase() ?: return null, num(o, "c0") ?: return null, num(o, "s1") ?: return null, num(o, "s2") ?: return null)
    }.getOrNull()

    /** 노트북이 보낸 영상 한 장의 단계별 시간(마이크로초). */
    class Timing(val sessionId: String, val seq: Long, val capUs: Long, val encUs: Long, val txUs: Long, val bytes: Long, val w: Int, val h: Int, val q: Int, val hw: Boolean? = null)

    fun parseTiming(body: ByteArray): Timing? = runCatching {
        val o = Json.parseObject(body)
        Timing(
            (o["session_id"] as? Json.Str)?.v?.lowercase() ?: return null, num(o, "seq") ?: return null,
            num(o, "cap_us") ?: 0, num(o, "enc_us") ?: 0, num(o, "tx_us") ?: return null, num(o, "bytes") ?: 0,
            (num(o, "w") ?: 0).toInt(), (num(o, "h") ?: 0).toInt(), (num(o, "q") ?: 0).toInt(),
            (o["hw"] as? Json.Bool)?.v,
        )
    }.getOrNull()

    /**
     * 노트북 시계 - 폰 시계(마이크로초). 표본 (c0, s1, s2, c3) = (폰이 보낸 때, 노트북이 받은 때, 노트북이 답한 때, 폰이 받은 때).
     * 왕복이 가장 짧은 최근 8개 표본을 쓴다(길이 한쪽으로 쏠린 표본의 오차를 줄인다).
     */
    class ClockSync {
        private val samples = ArrayDeque<Pair<Long, Long>>() // (rtt, offset)

        @Synchronized fun add(c0: Long, s1: Long, s2: Long, c3: Long): Boolean {
            val rtt = (c3 - c0) - (s2 - s1)
            if (rtt < 0 || s2 < s1) return false
            samples.addLast(rtt to ((s1 - c0) + (s2 - c3)) / 2)
            while (samples.size > 8) samples.removeFirst()
            return true
        }

        @Synchronized fun ready() = samples.isNotEmpty()

        /** (차이, 왕복) 마이크로초. 표본이 없으면 null. */
        @Synchronized fun best(): Pair<Long, Long>? = samples.minByOrNull { it.first }?.let { it.second to it.first }
    }

    /** 영상 한 장의 단계별 시간(밀리초). */
    data class StageMs(val capture: Double = 0.0, val encode: Double = 0.0, val transfer: Double = 0.0, val decode: Double = 0.0, val draw: Double = 0.0) {
        val total: Double get() = capture + encode + transfer + decode + draw
    }

    /** 단계별 이동 평균(처음은 값 그대로, 이후 1/8씩 섞음)과 초당 장수·최근 크기. */
    class Stats {
        private var avg = StageMs()
        private var n = 0L
        private val frameTimes = ArrayDeque<Long>()
        var lastBytes = 0L; private set

        @Synchronized fun add(s: StageMs, bytes: Long, nowMs: Long) {
            val a = if (n == 0L) 1.0 else 0.125
            fun mix(o: Double, v: Double) = o + (v - o) * a
            avg = StageMs(mix(avg.capture, s.capture), mix(avg.encode, s.encode), mix(avg.transfer, s.transfer), mix(avg.decode, s.decode), mix(avg.draw, s.draw))
            n++; lastBytes = bytes
            frameTimes.addLast(nowMs)
            while (frameTimes.isNotEmpty() && nowMs - frameTimes.first() > 1_000) frameTimes.removeFirst()
        }

        @Synchronized fun avgMs() = avg
        @Synchronized fun samples() = n
        @Synchronized fun fps(nowMs: Long): Int { while (frameTimes.isNotEmpty() && nowMs - frameTimes.first() > 1_000) frameTimes.removeFirst(); return frameTimes.size }
    }

    /**
     * 입력 왕복 어림(규격 2.40.4): 폰이 조작 묶음 번호 n을 보낸 시각을 적어 두고, 노트북이 그 묶음을 넣은 뒤 커서 메시지에 실어 보낸 `ia`(= n+1)가 오면 걸린 시간을 잰다.
     * 터치 → (와이파이) → 노트북이 입력을 넣음 → 커서 메시지 → 폰까지의 왕복이다. 영상(캡처·압축·전송·해독)은 들어 있지 않다. 이동 평균(1/8).
     */
    class InputRtt {
        private val sent = LinkedHashMap<Long, Long>()
        private var avg = -1.0

        @Synchronized fun sent(n: Long, nowNs: Long) {
            sent[n] = nowNs
            while (sent.size > 64) sent.remove(sent.keys.first())
        }

        /** 노트북이 번호 [ia]-1 묶음까지 넣었다고 알렸다. 알려진 번호가 아니면 무시한다. */
        @Synchronized fun onAck(ia: Long, nowNs: Long) {
            if (ia <= 0) return
            val t0 = sent[ia - 1] ?: return
            sent.keys.removeAll { it <= ia - 1 }
            val ms = ((nowNs - t0) / 1_000_000.0).coerceAtLeast(0.0)
            avg = if (avg < 0) ms else avg + (ms - avg) / 8
        }

        @Synchronized fun avgMs(): Double? = if (avg < 0) null else avg

        @Synchronized fun clear() { sent.clear(); avg = -1.0 }
    }

    /** 지연 표시줄 문장: '지연 상태: 캡처 xx · 인코딩 xx · 전송 xx · 표시 xx · 합계 xx ms, 프레임 xx fps, 크기 xx KB'. 시계 맞춤 전에는 전송을 '-'로 둔다. */
    fun overlayLine(s: StageMs?, fps: Int, bytes: Long, codec: String, capture: String, clockReady: Boolean, timing: Boolean = true, inputRttMs: Double? = null): String {
        fun ms(v: Double) = v.roundToInt().toString()
        val head = "지연 상태: "
        // 입력 왕복은 조작을 한 번이라도 보낸 뒤부터 보인다(영상 시간은 들어 있지 않다).
        val input = if (inputRttMs != null) " · 입력 왕복 ${ms(inputRttMs)} ms" else ""
        val tail = "$input, 프레임 $fps fps, 크기 ${(bytes + 512) / 1024} KB · $codec/$capture"
        if (s == null) return head + "측정 중" + tail
        // 노트북 시간표가 없거나(옛 노트북·표시줄 꺼짐 요청) 시계 맞춤 전이면 모르는 항목은 '-'로 둔다(0으로 속이지 않는다).
        val cap = if (timing) ms(s.capture) else "-"
        val enc = if (timing) ms(s.encode) else "-"
        val transfer = if (clockReady && timing) ms(s.transfer) else "-"
        val total = if (clockReady && timing) ms(s.total) else "-"
        return head + "캡처 $cap · 인코딩 $enc · 전송 $transfer · 표시 ${ms(s.decode + s.draw)} · 합계 $total ms" + tail
    }

    /**
     * 커서 위치 정하기. 폰 터치가 있으면(손가락이 닿은 동안과 뗀 뒤 [HOLD_MS]) 터치 위치를 바로 보이고(예측: 노트북 소식을 기다리지 않는다),
     * 그 뒤에는 노트북이 알린 위치를 쓴다. 노트북 표본은 **도착 간격 지터를 그대로 그리지 않는다**: 노트북이 적은 시각(`t`)으로 표본을 시간축에 놓고,
     * 화면에는 [BUFFER_MS]만큼 늦춘 시각의 위치를 표본 사이 선형 보간으로 그린다(표본이 한두 개 늦게 와도 끊기지 않고 순간이동처럼 튀지 않는다).
     * 노트북 시각이 없는 옛 노트북은 도착 시각을 쓴다. 가장 새 표본을 지나서는 [EXTRAP_MS]까지만 속도로 외삽했다가 다음 표본이 없으면 마지막 위치로 돌아와 선다
     * (멎은 커서가 목표를 지나쳐 가 있지 않게). 위치는 0~65535 정규화 좌표.
     */
    /** 노트북 커서 소식이 한동안 안 오면(노트북은 움직임이 없어도 250ms마다 보낸다) 폰이 시계 핑으로 '커서 다시 보내 줘'를 요청하는 때를 정한다. */
    object CursorWatch {
        const val STALE_MS = 1_500L
        const val POKE_EVERY_MS = 1_000L

        /** [lastArrivalMs] 마지막 소식이 온 때(없으면 0), [sinceMs] 세션을 받아들인 때, [lastPokeMs] 마지막으로 재요청한 때(없으면 Long.MIN_VALUE/2). */
        fun shouldPoke(nowMs: Long, lastArrivalMs: Long, sinceMs: Long, lastPokeMs: Long): Boolean =
            nowMs - maxOf(lastArrivalMs, sinceMs) >= STALE_MS && nowMs - lastPokeMs >= POKE_EVERY_MS
    }

    class CursorPredictor {
        companion object {
            const val HOLD_MS = 250L
            /** 화면에 그리는 시각을 이만큼 늦춰 도착 지터를 흡수한다(60Hz 한 프레임). */
            const val BUFFER_MS = 14.0
            /** 가장 새 표본을 지난 뒤 속도로 더 그려도 되는 최대 시간(그 뒤 같은 시간 동안 줄어 0이 된다). */
            const val EXTRAP_MS = 6.0
            /** 표본 간격이 이보다 크면 속도를 믿지 않는다. */
            const val STALE_MS = 80.0
            private const val CAP = 64
            /** 손가락이 닿은 채 이만큼 움직임 소식이 없으면 뗀 것으로 본다(UP 을 놓친 경우 로컬 위치에 영영 박히지 않게). */
            const val TOUCH_STALE_MS = 3_000L
            /** 순서 뒤바뀜으로 보는 노트북 시각 차이(이보다 더 옛것이면 노트북이 새로 시작한 것). */
            private const val REORDER_MS = 1_000.0
            /** 노트북이 커서를 숨겼다고 해도, 사용자가 조종했거나 커서가 움직인 뒤 이만큼은 계속 보인다. */
            const val HIDE_AFTER_MS = 3_000L
        }

        class Pos(val x: Int, val y: Int, val shape: Int, val visible: Boolean, val local: Boolean)

        // 노트북 표본 고리: 시각(노트북 시간축, ms)·위치.
        private val ts = DoubleArray(CAP); private val xs = DoubleArray(CAP); private val ys = DoubleArray(CAP)
        private val lag = DoubleArray(CAP) // 도착 시각 - 노트북 시각: 가장 작은 값이 길이 비어 있을 때의 일방향 시간차
        private var cnt = 0; private var head = 0 // head = 다음에 쓸 칸
        private var shape = 0; private var visible = false; private var haveRemote = false
        private var lx = 0.0; private var ly = 0.0; private var lAt = Long.MIN_VALUE; private var touching = false
        private var lastN = -1L
        private var lastArrival = 0L
        /** 마지막으로 폰에서 조종했거나 노트북 커서 자리가 바뀐 때. */
        private var activeAt = Long.MIN_VALUE / 2

        private fun at(i: Int) = (head - cnt + i + CAP * 2) % CAP // i=0 가장 오래된 것

        /** 새 세션을 시작할 때 비운다: 노트북은 세션마다 번호를 1부터 다시 세므로 앞 세션의 번호·표본·손가락 상태가 남으면 새 커서 소식을 '옛 메시지'로 버리거나 옛 자리에 박힌다. */
        @Synchronized fun reset() {
            cnt = 0; head = 0; haveRemote = false; lastN = -1L; lastArrival = 0L
            lAt = Long.MIN_VALUE; touching = false; shape = 0; visible = false
            activeAt = Long.MIN_VALUE / 2
        }

        /** 마지막 노트북 커서 소식이 온 때(없으면 0). */
        @Synchronized fun lastArrivalMs(): Long = lastArrival

        @Synchronized fun onRemote(n: Long, x: Int, y: Int, shape: Int, visible: Boolean, nowMs: Long, tUs: Long = 0) {
            var t = if (tUs > 0) tUs / 1000.0 else nowMs.toDouble()
            // 늦게 온 옛 메시지: 번호가 낮고 노트북 시각도 같거나 앞선(1초 안) 것만 버린다. 번호가 낮아도 시각이 새로우면(새 세션·노트북 재시작) 받아들인다.
            if (haveRemote && n <= lastN && lastN - n < 1_000_000) {
                val lastT = if (cnt > 0) ts[at(cnt - 1)] else Double.NEGATIVE_INFINITY
                if (tUs <= 0 || (t <= lastT && lastT - t < REORDER_MS)) return
            }
            lastN = n
            if (cnt > 0) {
                val i = at(cnt - 1)
                if (xs[i] != x.toDouble() || ys[i] != y.toDouble()) activeAt = nowMs
                val last = ts[at(cnt - 1)]
                // 시간이 크게 거꾸로 가면(노트북 재시작 등) 처음부터 다시 쌓는다. 조금 거꾸로(순서 뒤바뀜)는 마지막 시각에 붙인다.
                if (t < last - 1000.0) cnt = 0
                else if (t < last) t = last
            }
            ts[head] = t; xs[head] = x.toDouble(); ys[head] = y.toDouble(); lag[head] = nowMs - t
            head = (head + 1) % CAP
            if (cnt < CAP) cnt++
            this.shape = shape; this.visible = visible; haveRemote = true
            lastArrival = nowMs
        }

        /** 손가락이 닿거나 움직였다(정규화 좌표). */
        @Synchronized fun onLocal(x: Int, y: Int, nowMs: Long) { lx = x.toDouble(); ly = y.toDouble(); lAt = nowMs; touching = true; activeAt = nowMs }

        /** 손가락을 뗐다. */
        @Synchronized fun onLocalEnd(nowMs: Long) { lAt = nowMs; touching = false; activeAt = nowMs }

        /** 사용자가 폰으로 커서를 움직이거나 눌렀다(상대 이동처럼 자리를 모르는 조작도). */
        @Synchronized fun onUserInput(nowMs: Long) { activeAt = nowMs }

        /**
         * 노트북이 숨겼다고 해도 조종하는 동안에는 보인다: 윈도는 터치·글자 입력 뒤 커서를 감추는데, 그대로 따르면 폰에서 커서가 사라진다.
         * [HIDE_AFTER_MS] 동안 아무 움직임이 없으면 노트북 말을 따른다(동영상이 쉬는 커서를 숨기는 것).
         */
        private fun shown(nowMs: Long) = visible || nowMs - activeAt < HIDE_AFTER_MS

        /** 숨기라는 말을 미루고 있으면 숨길 때까지 남은 시간(ms), 아니면 0. */
        @Synchronized fun hideInMs(nowMs: Long): Long = if (visible || !haveRemote) 0 else (activeAt + HIDE_AFTER_MS - nowMs).coerceAtLeast(0)

        /** 도착 시각과 노트북 시각의 차이 중 가장 작은 것(길이 가장 비었을 때의 값). */
        private fun baseLag(): Double { var m = Double.MAX_VALUE; for (i in 0 until cnt) m = min(m, lag[at(i)]); return m }

        /** 화면에 그릴 시각(노트북 시간축). */
        private fun renderT(nowMs: Long) = nowMs - baseLag() - BUFFER_MS

        /** 아직 그릴 움직임이 남았는가(그리기를 한 프레임 더 요청할지 판단). 멎어 있으면 false. */
        @Synchronized fun animating(nowMs: Long): Boolean {
            if (cnt == 0) return false
            if (lAt != Long.MIN_VALUE && (if (touching) nowMs - lAt < TOUCH_STALE_MS else nowMs - lAt < HOLD_MS)) return false
            return renderT(nowMs) < ts[at(cnt - 1)] + 2 * EXTRAP_MS
        }

        @Synchronized fun position(nowMs: Long): Pos? {
            val localFresh = lAt != Long.MIN_VALUE && (if (touching) nowMs - lAt < TOUCH_STALE_MS else nowMs - lAt < HOLD_MS)
            if (localFresh) {
                // 뗀 뒤에는 노트북 커서가 거의 도착했으면(40/65535 이내, 새 소식) 노트북 쪽으로 넘긴다.
                val nl = at(cnt - 1)
                val arrived = !touching && haveRemote && cnt > 0 && lastArrival >= lAt && kotlin.math.abs(xs[nl] - lx) < 400 && kotlin.math.abs(ys[nl] - ly) < 400
                if (!arrived) return Pos(lx.roundToInt(), ly.roundToInt(), if (haveRemote) shape else 0, true, true)
                // 넘길 때는 가장 새 표본을 그린다: 늦춰 그리면 옛 자리로 되돌아갔다가 다시 온다.
                return Pos(xs[nl].roundToInt(), ys[nl].roundToInt(), shape, shown(nowMs), false)
            }
            if (!haveRemote || cnt == 0) return null
            val rt = renderT(nowMs)
            val n1 = at(cnt - 1)
            var x: Double; var y: Double
            if (cnt == 1 || rt <= ts[at(0)]) {
                x = xs[at(0)]; y = ys[at(0)]
                if (cnt > 1 && rt > ts[at(0)]) { x = xs[n1]; y = ys[n1] }
            } else if (rt >= ts[n1]) {
                x = xs[n1]; y = ys[n1]
                val n0 = at(cnt - 2)
                val dt = ts[n1] - ts[n0]
                if (dt > 0.0 && dt <= STALE_MS) {
                    // 외삽은 EXTRAP_MS 까지 커졌다가 2배 시간에 0으로 돌아온다: 다음 표본이 오지 않으면(멎음) 마지막 위치에 선다.
                    val gap = rt - ts[n1]
                    val reach = if (gap <= EXTRAP_MS) gap else max(0.0, 2 * EXTRAP_MS - gap)
                    x += (xs[n1] - xs[n0]) / dt * reach; y += (ys[n1] - ys[n0]) / dt * reach
                }
            } else {
                // rt 를 둘러싼 두 표본 사이를 보간한다(뒤에서부터 찾는다: 대개 맨 끝 근처).
                var i = cnt - 2
                while (i > 0 && ts[at(i)] > rt) i--
                val a = at(i); val b = at(i + 1)
                val span = ts[b] - ts[a]
                val f = if (span > 0.0) ((rt - ts[a]) / span).coerceIn(0.0, 1.0) else 1.0
                x = xs[a] + (xs[b] - xs[a]) * f; y = ys[a] + (ys[b] - ys[a]) * f
            }
            return Pos(min(65535.0, max(0.0, x)).roundToInt(), min(65535.0, max(0.0, y)).roundToInt(), shape, shown(nowMs), false)
        }
    }
}
