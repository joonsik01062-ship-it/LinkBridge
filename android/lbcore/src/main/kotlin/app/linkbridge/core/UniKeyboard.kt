package app.linkbridge.core

/**
 * 노트북에서 온 물리 키(`code`)를 폰에서 할 일로 바꾼다(순수). 영문(US 배열)과 한글(두벌식, 폰이 조합)을 다룬다.
 * 한/영은 노트북의 한/영 키(`HangulMode`)로 바꾼다. 방향키·Home·End·Delete·Tab·PageUp/Down 은 접근성으로 할 수 있는 동작(커서·포커스 이동, 글자 지우기, 스크롤)으로 바꾼다.
 * 폰에서 할 수 없는 키(F1~F12·Insert·PrintScreen 등)는 아무 일도 하지 않는다.
 * 입력 내용은 기록하지 않는다.
 */
class UniKeyboard {
    sealed class Action {
        /** 입력칸 끝에서 [replace]를 지우고(맨 끝이 그 글자일 때만) [insert]를 넣는다. [backspace]면 마지막 글자 하나를 지운다. */
        data class Edit(val replace: String, val insert: String, val backspace: Boolean = false) : Action()
        object Enter : Action()
        object Back : Action()
        object Home : Action()
        object Recents : Action()
        object Copy : Action()
        object Cut : Action()
        object Paste : Action()
        object SelectAll : Action()
        data class Lang(val lang: String) : Action()
        /** 방향키·Home·End·Tab·Shift+Tab: 입력칸이면 커서 이동(좌우·Home·End), 아니면 포커스 이동. 이름은 `ArrowLeft`·`Tab`·`BackTab` 등. */
        data class Nav(val key: String) : Action()
        /** 커서 뒤 글자(또는 선택 영역) 지우기. */
        object Delete : Action()
        /** PageUp(`down=false`)·PageDown: 화면을 한 쪽 넘긴다. */
        data class Page(val down: Boolean) : Action()
    }

    var lang: String = "en"
        private set
    private val composer = HangulComposer()
    private var composingText = ""
    private val down = HashSet<String>()
    private var caps = false

    private fun shift() = "ShiftLeft" in down || "ShiftRight" in down
    private fun ctrl() = "ControlLeft" in down || "ControlRight" in down
    private fun alt() = "AltLeft" in down

    /** 지금 Shift 가 눌려 있는가(Shift+휠 = 가로 스크롤 판정용). */
    fun shiftDown(): Boolean = shift()

    /** 포커스가 바뀌었거나 눌린 키가 모두 풀릴 때: 조합과 눌림 상태를 비운다. */
    fun reset() { resetComposition(); down.clear() }

    /** 커서를 클릭하는 등 입력칸이 바뀌었을 수 있다: 조합 중이던 글자를 확정으로 본다. */
    fun resetComposition() { composer.flush(); composingText = "" }

    fun onKey(code: String, isDown: Boolean, repeat: Boolean = false): List<Action> {
        if (!isDown) { down.remove(code); return emptyList() }
        val wasDown = code in down
        down.add(code)
        when (code) {
            "ShiftLeft", "ShiftRight", "ControlLeft", "ControlRight", "AltLeft", "AltRight" -> return emptyList()
            "CapsLock" -> { if (!wasDown) caps = !caps; return emptyList() }
            "HangulMode" -> {
                if (wasDown || repeat) return emptyList()
                resetComposition()
                lang = if (lang == "ko") "en" else "ko"
                return listOf(Action.Lang(lang))
            }
            "MetaLeft", "MetaRight" -> return if (wasDown || repeat) emptyList() else { resetComposition(); listOf(Action.Home) }
            "Escape" -> { resetComposition(); return listOf(Action.Back) }
            "Enter" -> { resetComposition(); return listOf(Action.Enter) }
            "Tab" -> {
                resetComposition()
                return if (alt()) { if (repeat) emptyList() else listOf(Action.Recents) } else if (ctrl()) emptyList() else listOf(Action.Nav(if (shift()) "BackTab" else "Tab"))
            }
            "ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown", "Home", "End" -> { resetComposition(); return if (ctrl() || alt()) emptyList() else listOf(Action.Nav(code)) }
            "Delete" -> { resetComposition(); return listOf(Action.Delete) }
            "PageUp", "PageDown" -> { resetComposition(); return listOf(Action.Page(code == "PageDown")) }
            "Backspace" -> return backspace()
        }
        if (ctrl()) {
            resetComposition()
            return when (code) {
                "KeyC" -> listOf(Action.Copy)
                "KeyX" -> listOf(Action.Cut)
                "KeyV" -> listOf(Action.Paste)
                "KeyA" -> listOf(Action.SelectAll)
                else -> emptyList()
            }
        }
        if (alt()) return emptyList()
        if (code == "Space") return text(" ")
        if (lang == "ko" && code.startsWith("Key")) {
            val jamo = HangulComposer.jamoFor(code[3], shift()) ?: return emptyList()
            val st = composer.input(jamo)
            val prev = composingText
            composingText = st.composing
            return listOf(Action.Edit(prev, st.committed + st.composing))
        }
        val ch = usChar(code, shift(), caps) ?: return emptyList()
        return text(ch.toString())
    }

    private fun text(s: String): List<Action> {
        // 조합 중이던 글자는 이미 입력칸에 들어가 있으므로 확정만 하고 새 글자를 뒤에 붙인다.
        resetComposition()
        return listOf(Action.Edit("", s))
    }

    private fun backspace(): List<Action> {
        if (lang == "ko") {
            val st = composer.backspace()
            if (st != null) {
                val prev = composingText
                composingText = st.composing
                return listOf(Action.Edit(prev, st.composing))
            }
        }
        composingText = ""
        return listOf(Action.Edit("", "", backspace = true))
    }

    companion object {
        private const val SYM = ")!@#$%^&*("

        fun usChar(code: String, shift: Boolean, caps: Boolean): Char? {
            if (code.length == 4 && code.startsWith("Key")) {
                val c = code[3]
                return if (shift != caps) c.uppercaseChar() else c.lowercaseChar()
            }
            if (code.length == 6 && code.startsWith("Digit")) {
                val d = code[5] - '0'
                if (d !in 0..9) return null
                return if (shift) SYM[d] else code[5]
            }
            val p = when (code) {
                "Minus" -> '-' to '_'
                "Equal" -> '=' to '+'
                "BracketLeft" -> '[' to '{'
                "BracketRight" -> ']' to '}'
                "Backslash" -> '\\' to '|'
                "Semicolon" -> ';' to ':'
                "Quote" -> '\'' to '"'
                "Comma" -> ',' to '<'
                "Period" -> '.' to '>'
                "Slash" -> '/' to '?'
                "Backquote" -> '`' to '~'
                else -> return null
            }
            return if (shift) p.second else p.first
        }
    }
}
