package app.linkbridge.core.relay

import org.json.JSONObject

/**
 * Firebase 보안 규칙(`firebase/database.rules.json`)의 `.write`/`.validate`/`.read` 식을 시험에서 직접 계산하는 작은 해석기.
 * 이 저장소의 규칙이 쓰는 문법만 지원하고, 모르는 식은 예외를 던져 시험이 조용히 통과하지 않게 한다.
 * 데이터는 Kotlin 값(Map/String/Double/Boolean/null)으로 다룬다.
 */
class RulesEvaluator(rulesFile: java.io.File, ownerUid: String) {
    private val root = JSONObject(rulesFile.readText().replace("__OWNER_UID__", ownerUid)).getJSONObject("rules")

    class Unsupported(msg: String) : RuntimeException(msg)

    // ───── 데이터 트리 도우미 ─────
    @Suppress("UNCHECKED_CAST")
    private fun child(n: Any?, k: String): Any? = (n as? Map<String, Any?>)?.get(k)

    @Suppress("UNCHECKED_CAST")
    fun get(root: Any?, path: List<String>): Any? {
        var n = root
        for (p in path) n = child(n, p) ?: return null
        return n
    }

    /** [path] 위치를 [value]로 바꾼 새 트리(null이면 삭제, 빈 객체는 지운다). 원본은 바꾸지 않는다. */
    @Suppress("UNCHECKED_CAST")
    fun set(root: Any?, path: List<String>, value: Any?): Any? {
        if (path.isEmpty()) return value
        val m = LinkedHashMap((root as? Map<String, Any?>) ?: emptyMap())
        val nv = set(m[path[0]], path.drop(1), value)
        if (nv == null || (nv is Map<*, *> && nv.isEmpty())) m.remove(path[0]) else m[path[0]] = nv
        return if (m.isEmpty()) null else m
    }

    // ───── 규칙 트리 ─────
    private fun ruleChild(rule: JSONObject, name: String): Pair<JSONObject, String?>? {
        if (!name.startsWith(".") && rule.has(name) && rule.get(name) is JSONObject) return rule.getJSONObject(name) to null
        for (k in rule.keys()) if (k.startsWith("$") && rule.get(k) is JSONObject) return rule.getJSONObject(k) to k
        return null
    }

    private fun exprOf(rule: JSONObject, key: String): Any? = if (rule.has(key)) rule.get(key) else null

    private fun truth(e: Any?, ctx: Ctx): Boolean = when (e) {
        null -> true
        is Boolean -> e
        is String -> Expr(e, ctx).parse() == true
        else -> throw Unsupported("rule type")
    }

    private class Ctx(val newRoot: Any?, val oldRoot: Any?, val path: List<String>, val vars: Map<String, String>, val now: Double, val uid: String?)

    /** 읽기 허용 여부([path]를 [uid]가 읽을 수 있나). */
    fun canRead(db: Any?, path: List<String>, uid: String?, now: Long): Boolean {
        var rule = root
        val vars = HashMap<String, String>()
        for (i in 0..path.size) {
            val ctx = Ctx(db, db, path.take(i), vars, now.toDouble(), uid)
            if (rule.has(".read") && truth(rule.get(".read"), ctx) && rule.get(".read") != false) return true
            if (i == path.size) break
            val (r, v) = ruleChild(rule, path[i]) ?: return false
            if (v != null) vars[v] = path[i]
            rule = r
        }
        return false
    }

    /**
     * [path]에 [value]를 쓰는 것이 규칙을 통과하는지. 통과하면 null, 아니면 이유(어느 경로의 어느 규칙이 거부했나).
     * Firebase처럼 쓰기 권한은 조상 규칙에서 상속되고, `.validate`는 쓰는 위치의 조상(새 데이터 기준)과 후손 모두에서 평가한다.
     */
    fun checkWrite(db: Any?, path: List<String>, value: Any?, uid: String?, now: Long): String? {
        val newRoot = set(db, path, value)
        // 쓰기 권한
        var rule = root
        val vars = HashMap<String, String>()
        var granted = false
        for (i in 0..path.size) {
            val ctx = Ctx(newRoot, db, path.take(i), vars, now.toDouble(), uid)
            if (rule.has(".write") && truth(rule.get(".write"), ctx) && rule.get(".write") != false) { granted = true; break }
            if (i == path.size) break
            val (r, v) = ruleChild(rule, path[i]) ?: break
            if (v != null) vars[v] = path[i]
            rule = r
        }
        if (!granted) return "write denied at /${path.joinToString("/")}"
        // 검증: 조상 -> 쓴 위치 -> 후손
        rule = root
        vars.clear()
        for (i in 0..path.size) {
            val p = path.take(i)
            val err = validateNode(rule, newRoot, db, p, vars, now, uid, descend = i == path.size)
            if (err != null) return err
            if (i == path.size) break
            val (r, v) = ruleChild(rule, path[i]) ?: return null
            if (v != null) vars[v] = path[i]
            rule = r
        }
        return null
    }

    private fun validateNode(rule: JSONObject, newRoot: Any?, db: Any?, p: List<String>, vars: Map<String, String>, now: Long, uid: String?, descend: Boolean): String? {
        val node = get(newRoot, p)
        if (node == null) return null // 없는 데이터(삭제)는 검증하지 않는다
        val ctx = Ctx(newRoot, db, p, vars, now.toDouble(), uid)
        if (rule.has(".validate") && !truth(rule.get(".validate"), ctx)) return "validate failed at /${p.joinToString("/")}: ${rule.get(".validate").toString().take(120)}"
        if (!descend || node !is Map<*, *>) return null
        for (k in node.keys) {
            val name = k as String
            val rc = ruleChild(rule, name) ?: continue
            val nv = HashMap(vars); rc.second?.let { nv[it] = name }
            validateNode(rc.first, newRoot, db, p + name, nv, now, uid, true)?.let { return it }
        }
        return null
    }

    // ───── 식 해석기 ─────
    private class Node(val v: Any?, val exists: Boolean)
    private class RegexLit(val re: Regex)
    private class AuthObj(val uid: String?)

    private inner class Expr(val src: String, val ctx: Ctx) {
        var i = 0
        fun parse(): Any? { val v = ternary(); ws(); if (i != src.length) throw Unsupported("trailing at $i in $src"); return v }
        fun ws() { while (i < src.length && src[i].isWhitespace()) i++ }
        fun eat(s: String): Boolean { ws(); if (src.startsWith(s, i)) { i += s.length; return true }; return false }
        fun peek(s: String): Boolean { ws(); return src.startsWith(s, i) }

        fun ternary(): Any? {
            val c = or()
            if (eat("?")) { val a = ternary(); if (!eat(":")) throw Unsupported("ternary"); val b = ternary(); return if (c == true) a else b }
            return c
        }
        fun or(): Any? { var l = and(); while (eat("||")) { val r = and(); l = (l == true) || (r == true) }; return l }
        fun and(): Any? { var l = eq(); while (eat("&&")) { val r = eq(); l = (l == true) && (r == true) }; return l }
        fun eq(): Any? {
            var l = rel()
            while (true) {
                l = when {
                    eat("===") || eat("==") -> { val r = rel(); same(l, r) }
                    eat("!==") || eat("!=") -> { val r = rel(); !same(l, r) }
                    else -> return l
                }
            }
        }
        fun same(a: Any?, b: Any?): Boolean {
            val x = if (a is AuthObj) (if (a.uid == null) null else a) else a
            val y = if (b is AuthObj) (if (b.uid == null) null else b) else b
            return x == y
        }
        fun rel(): Any? {
            var l = add()
            while (true) {
                val op = listOf("<=", ">=", "<", ">").firstOrNull { peek(it) } ?: return l
                eat(op)
                val r = add()
                val a = num(l); val b = num(r)
                l = if (a == null || b == null) false else when (op) { "<=" -> a <= b; ">=" -> a >= b; "<" -> a < b; else -> a > b }
            }
        }
        fun add(): Any? {
            var l = unary()
            while (true) {
                l = when {
                    peek("+") -> { eat("+"); val r = unary(); (num(l) ?: 0.0) + (num(r) ?: 0.0) }
                    peek("-") -> { eat("-"); val r = unary(); (num(l) ?: 0.0) - (num(r) ?: 0.0) }
                    else -> return l
                }
            }
        }
        fun num(v: Any?): Double? = when (v) { is Double -> v; is Long -> v.toDouble(); is Int -> v.toDouble(); else -> null }
        fun unary(): Any? { if (peek("!") && !peek("!=")) { eat("!"); return unary() != true }; return primary() }

        fun primary(): Any? {
            ws()
            if (eat("(")) { val v = ternary(); if (!eat(")")) throw Unsupported("paren"); return v }
            if (peek("[")) { eat("["); val l = ArrayList<Any?>(); if (!peek("]")) { do { l.add(ternary()) } while (eat(",")) }; if (!eat("]")) throw Unsupported("list"); return l }
            if (src[i] == '\'' || src[i] == '"') { val q = src[i++]; val st = i; while (src[i] != q) i++; return src.substring(st, i++) }
            if (src[i] == '/') { // 정규식 리터럴
                i++; val st = i; while (src[i] != '/' || src[i - 1] == '\\') i++
                val re = src.substring(st, i++); return RegexLit(Regex(re))
            }
            if (src[i].isDigit()) { val st = i; while (i < src.length && (src[i].isDigit() || src[i] == '.')) i++; return src.substring(st, i).toDouble() }
            if (src.startsWith("true", i)) { i += 4; return true }
            if (src.startsWith("false", i)) { i += 5; return false }
            if (src.startsWith("null", i)) { i += 4; return null }
            // 식별자 + 체인
            val st = i
            while (i < src.length && (src[i].isLetterOrDigit() || src[i] == '_' || src[i] == '$')) i++
            val id = src.substring(st, i)
            if (id.isEmpty()) throw Unsupported("token at $i in $src")
            var v: Any? = when {
                id == "now" -> ctx.now
                id == "auth" -> AuthObj(ctx.uid)
                id == "newData" -> Node(get(ctx.newRoot, ctx.path), get(ctx.newRoot, ctx.path) != null)
                id == "data" -> Node(get(ctx.oldRoot, ctx.path), get(ctx.oldRoot, ctx.path) != null)
                id == "root" -> throw Unsupported("root")
                id.startsWith("$") -> ctx.vars[id] ?: throw Unsupported("var $id")
                else -> throw Unsupported("ident $id")
            }
            while (peek(".")) {
                eat("."); ws()
                val s2 = i
                while (i < src.length && (src[i].isLetterOrDigit() || src[i] == '_')) i++
                val name = src.substring(s2, i)
                val args = ArrayList<Any?>()
                var call = false
                if (peek("(")) { call = true; eat("("); if (!peek(")")) { do { args.add(ternary()) } while (eat(",")) }; if (!eat(")")) throw Unsupported("args") }
                v = member(v, name, call, args)
            }
            return v
        }

        fun member(t: Any?, name: String, call: Boolean, a: List<Any?>): Any? = when {
            t is AuthObj && name == "uid" -> t.uid
            t is Node && name == "exists" -> t.exists
            t is Node && name == "val" -> t.v
            t is Node && name == "isString" -> t.v is String
            t is Node && name == "isNumber" -> t.v is Double || t.v is Long || t.v is Int
            t is Node && name == "isBoolean" -> t.v is Boolean
            t is Node && name == "hasChildren" -> {
                val m = t.v as? Map<*, *>
                if (m == null) false else if (a.isEmpty()) m.isNotEmpty() else (a[0] as List<*>).all { m.containsKey(it) }
            }
            t is Node && name == "child" -> { val p = (a[0] as String).split('/'); val c = get(t.v, p); Node(c, c != null) }
            t is String && name == "length" && !call -> t.length.toDouble()
            t is String && name == "matches" -> (a[0] as RegexLit).re.containsMatchIn(t)
            else -> throw Unsupported("member $name on ${t?.javaClass?.simpleName}")
        }
    }
}
