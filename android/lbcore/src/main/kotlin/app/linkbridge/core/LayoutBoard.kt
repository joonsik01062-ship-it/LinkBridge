package app.linkbridge.core

/** 칸 하나(작업 영역 기준 0~10000 정규화). */
data class Cell(val x: Int, val y: Int, val w: Int, val h: Int) {
    val r: Int get() = x + w
    val b: Int get() = y + h
    val area: Long get() = w.toLong() * h
}

/**
 * 폰에서 그리는 칸 모음(화면 나누기). 그린 순서가 칸 번호다. 안드로이드 화면 없이 시험한다.
 * 규칙: 칸끼리 겹치지 않고(겹치면 새 칸을 잘라 냄), 가장자리·이웃 칸에 가까우면 붙이며, 너무 작은 칸은 만들지 않는다.
 */
class LayoutBoard {
    private val list = ArrayList<Cell>()
    val cells: List<Cell> get() = list.toList()
    val size: Int get() = list.size

    sealed class AddResult {
        data class Added(val index: Int, val cell: Cell) : AddResult()
        /** 그린 네모가 너무 작다(손가락 탭 등). */
        data object TooSmall : AddResult()
        /** 이미 있는 칸에 거의 다 덮인다. */
        data object Covered : AddResult()
        /** 12칸이 이미 다 찼다. */
        data object Full : AddResult()
    }

    /** 끌어서 그린 네모(어느 두 꼭짓점이든)를 칸으로 더한다. 붙이기·겹침 제거를 거친 결과를 돌려준다. */
    fun add(x1: Int, y1: Int, x2: Int, y2: Int): AddResult {
        if (list.size >= MAX_CELLS) return AddResult.Full
        var l = minOf(x1, x2).coerceIn(0, FULL); var r = maxOf(x1, x2).coerceIn(0, FULL)
        var t = minOf(y1, y2).coerceIn(0, FULL); var b = maxOf(y1, y2).coerceIn(0, FULL)
        if (r - l < MIN_DRAG || b - t < MIN_DRAG) return AddResult.TooSmall
        // 1) 가장자리 붙이기: 화면 끝과 이웃 칸의 가장자리 중 가까운 것에.
        val xs = listOf(0, FULL) + list.flatMap { listOf(it.x, it.r) }
        val ys = listOf(0, FULL) + list.flatMap { listOf(it.y, it.b) }
        fun snap(v: Int, cands: List<Int>): Int = cands.minByOrNull { Math.abs(it - v) }?.takeIf { Math.abs(it - v) <= SNAP } ?: v
        l = snap(l, xs); r = snap(r, xs); t = snap(t, ys); b = snap(b, ys)
        if (r - l < MIN_SIZE || b - t < MIN_SIZE) return AddResult.TooSmall
        // 2) 겹침 제거: 겹치는 칸마다, 남는 넓이가 가장 큰 방향으로 새 칸을 자른다.
        for (c in list) {
            if (minOf(r, c.r) - maxOf(l, c.x) <= 0 || minOf(b, c.b) - maxOf(t, c.y) <= 0) continue
            val opts = listOf(
                intArrayOf(c.r, t, r, b), // 왼쪽을 자름
                intArrayOf(l, t, c.x, b), // 오른쪽을 자름
                intArrayOf(l, c.b, r, b), // 위를 자름
                intArrayOf(l, t, r, c.y), // 아래를 자름
            ).filter { it[2] - it[0] >= MIN_SIZE && it[3] - it[1] >= MIN_SIZE }
            val best = opts.maxByOrNull { (it[2] - it[0]).toLong() * (it[3] - it[1]) } ?: return AddResult.Covered
            l = best[0]; t = best[1]; r = best[2]; b = best[3]
        }
        val cell = Cell(l, t, r - l, b - t)
        list.add(cell)
        return AddResult.Added(list.size - 1, cell)
    }

    /** 마지막으로 그린 칸을 지운다. 지울 칸이 없으면 false. */
    fun removeLast(): Boolean = list.isNotEmpty().also { if (it) list.removeAt(list.size - 1) }

    fun clear() = list.clear()

    /** 두 칸의 번호를 서로 바꾼다(위치가 바뀌는 것). 같은 칸이거나 범위 밖이면 false. */
    fun swap(i: Int, j: Int): Boolean {
        if (i == j || i !in list.indices || j !in list.indices) return false
        val t = list[i]; list[i] = list[j]; list[j] = t
        return true
    }

    /** 점(0~10000)이 들어 있는 칸 번호(0부터). 없으면 null. */
    fun hit(x: Int, y: Int): Int? = list.indices.firstOrNull { val c = list[it]; x >= c.x && x < c.r && y >= c.y && y < c.b }

    /** 추천 분할로 통째로 바꾼다: 2 = 좌우, 3 = 왼쪽 크게 + 오른쪽 위아래, 4 = 2x2. 그 밖의 수는 false. */
    fun preset(n: Int): Boolean {
        val p = presets[n] ?: return false
        list.clear(); list.addAll(p)
        return true
    }

    /** 저장해 둔 칸을 불러온다. 겹치거나 범위 밖이면(깨진 저장) false이고 바꾸지 않는다. */
    fun load(cells: List<Cell>): Boolean {
        if (cells.isEmpty() || cells.size > MAX_CELLS || !isValid(cells)) return false
        list.clear(); list.addAll(cells)
        return true
    }

    companion object {
        const val FULL = 10_000
        const val MAX_CELLS = 12
        /** 이웃·가장자리에 이 안(5%)이면 붙인다. */
        const val SNAP = 500
        /** 손가락 끌기가 이보다 작으면(가로나 세로 3%) 탭으로 보고 무시한다. */
        const val MIN_DRAG = 300
        /** 칸의 최소 크기(7%). */
        const val MIN_SIZE = 700

        val presets: Map<Int, List<Cell>> = mapOf(
            2 to listOf(Cell(0, 0, 5000, 10000), Cell(5000, 0, 5000, 10000)),
            3 to listOf(Cell(0, 0, 5000, 10000), Cell(5000, 0, 5000, 5000), Cell(5000, 5000, 5000, 5000)),
            4 to listOf(Cell(0, 0, 5000, 5000), Cell(5000, 0, 5000, 5000), Cell(0, 5000, 5000, 5000), Cell(5000, 5000, 5000, 5000)),
        )

        /** 열린 창 수에 맞는 추천 분할(2·3·4). */
        fun recommended(windowCount: Int): Int = windowCount.coerceIn(2, 4)

        fun isValid(cells: List<Cell>): Boolean {
            for (c in cells) if (c.x < 0 || c.y < 0 || c.w <= 0 || c.h <= 0 || c.r > FULL || c.b > FULL) return false
            for (i in cells.indices) for (j in i + 1 until cells.size) {
                val a = cells[i]; val b = cells[j]
                if (minOf(a.r, b.r) - maxOf(a.x, b.x) > 0 && minOf(a.b, b.b) - maxOf(a.y, b.y) > 0) return false
            }
            return true
        }
    }
}

/**
 * 창 고르기: 누르는 순서대로 칸 번호(1, 2, 3…)를 받는다. 이미 고른 창을 다시 누르면 해제되고 뒤의 번호가 한 칸씩 당겨진다.
 */
class WindowPicker(val cellCount: Int) {
    private val order = ArrayList<String>()

    sealed class Toggle {
        /** 고름(번호는 1부터). */
        data class Picked(val number: Int) : Toggle()
        data object Removed : Toggle()
        /** 칸이 다 차서 더 못 고른다. */
        data object Full : Toggle()
    }

    fun toggle(id: String): Toggle {
        if (order.remove(id)) return Toggle.Removed
        if (order.size >= cellCount) return Toggle.Full
        order.add(id)
        return Toggle.Picked(order.size)
    }

    /** 이 창이 들어갈 칸 번호(1부터). 안 골랐으면 null. */
    fun numberOf(id: String): Int? = order.indexOf(id).takeIf { it >= 0 }?.plus(1)

    val count: Int get() = order.size

    /** 안 고른 칸을 [orderedIds](목록 순서, 최근에 쓴 창이 앞)로 채운다. 이미 고른 창은 그대로 둔다. */
    fun autoFill(orderedIds: List<String>) {
        for (id in orderedIds) {
            if (order.size >= cellCount) break
            if (id !in order) order.add(id)
        }
    }

    fun clear() = order.clear()

    /** 목록에서 사라진(닫힌) 창의 선택을 풀고 번호를 당긴다. 풀린 창 수를 돌려준다. */
    fun retainOnly(aliveIds: Set<String>): Int {
        val before = order.size
        order.retainAll(aliveIds)
        return before - order.size
    }

    /** 칸 번호 순서의 창 번호들(고르지 않은 칸은 null). 길이는 항상 [cellCount]. */
    fun assignments(): List<String?> = List(cellCount) { order.getOrNull(it) }
}

/** 저장해 둔 배치(이름 + 칸). */
data class SavedLayout(val name: String, val cells: List<Cell>)

/** 저장한 배치 목록 ↔ JSON 글자(SharedPreferences에 그대로 넣는다). 최대 [MAX]개, 같은 이름은 덮어쓴다. */
object SavedLayouts {
    const val MAX = 20
    const val MAX_NAME = 20

    fun encode(list: List<SavedLayout>): String = String(Json.Arr(
        list.map { s ->
            Json.Obj(linkedMapOf(
                "name" to Json.Str(s.name),
                "cells" to Json.Arr(s.cells.map { c -> Json.Arr(listOf(Json.Num(c.x.toString()), Json.Num(c.y.toString()), Json.Num(c.w.toString()), Json.Num(c.h.toString()))) }),
            ))
        },
    ).toBytes(), Charsets.UTF_8)

    /** 깨진 글자·깨진 항목은 건너뛰고 읽을 수 있는 것만 돌려준다. */
    fun decode(text: String?): List<SavedLayout> {
        if (text.isNullOrBlank()) return emptyList()
        val arr = runCatching { Json.parse(text.toByteArray(Charsets.UTF_8)) as? Json.Arr }.getOrNull() ?: return emptyList()
        return arr.items.mapNotNull { it as? Json.Obj }.mapNotNull { o ->
            val name = (o["name"] as? Json.Str)?.v?.take(MAX_NAME)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val cells = (o["cells"] as? Json.Arr)?.items?.map { c ->
                val v = (c as? Json.Arr)?.items?.map { (it as? Json.Num)?.text?.toIntOrNull() ?: return@mapNotNull null } ?: return@mapNotNull null
                if (v.size != 4) return@mapNotNull null
                Cell(v[0], v[1], v[2], v[3])
            } ?: return@mapNotNull null
            if (cells.isEmpty() || cells.size > LayoutBoard.MAX_CELLS || !LayoutBoard.isValid(cells)) null else SavedLayout(name, cells)
        }.take(MAX)
    }

    /** 이름 앞뒤 공백을 지우고 [MAX_NAME]자로 자른다. 비면 null. */
    fun cleanName(raw: String): String? = raw.trim().take(MAX_NAME).takeIf { it.isNotEmpty() }

    /** [item]을 더한다(같은 이름은 맨 앞으로 덮어쓰기). 20개가 이미 차 있고 새 이름이면 null(더 못 저장). */
    fun put(list: List<SavedLayout>, item: SavedLayout): List<SavedLayout>? {
        val rest = list.filter { it.name != item.name }
        if (rest.size >= MAX) return null
        return listOf(item) + rest
    }

    fun remove(list: List<SavedLayout>, name: String): List<SavedLayout> = list.filter { it.name != name }
}
