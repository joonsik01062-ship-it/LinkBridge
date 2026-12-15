package app.linkbridge.core

/**
 * 오류 해결사(28): 파이썬 오류 글을 규칙 사전으로 풀어 힌트 -> 설명 -> 정답 3단계로 알려 준다. **폰 안에서만 동작하고 어디로도 보내지 않는다(AI·인터넷 없음).**
 * 규칙에 없는 오류는 거짓으로 풀지 않고 "해결 안 됨"으로 답한다. 비밀번호·키처럼 보이는 글은 분석 전에 가린다([mask]); 화면에는 가린 뒤의 글 전체를 보여 준다.
 * 자주 틀리는 오류는 [Stats]로 세어 두었다가 복습 목록으로 보여 준다.
 */
object ErrorHelper {
    const val MAX_INPUT = 6000
    const val MASK = "●●●●"

    /** 풀이 단계. 화면은 한 단계씩 연다. */
    enum class Stage { HINT, EXPLAIN, ANSWER }

    class Rule(val id: String, val title: String, val pattern: Regex, val hint: String, val explain: String, val answer: String)

    sealed class Result {
        class Solved(val rule: Rule, val errorLine: String, val line: Int?, val hint: String, val explain: String, val answer: String) : Result()

        /** 규칙에 없다. [errorLine]은 찾았으면 마지막 오류 줄. */
        class Unsolved(val errorLine: String?, val reason: String, val tips: List<String>) : Result()
    }

    private val SECRET_ASSIGN = Regex(
        "(?i)((?:pass(?:word|wd|code)?|pwd|secret|token|api[_-]?key|access[_-]?key|private[_-]?key|auth|credential|비밀번호|비번|패스워드|인증\\s*번호|토큰)\\w*\\s*[=:]\\s*)(\"[^\"\\n]*\"|'[^'\\n]*'|[^\\s,;)]+)",
    )
    private val BEARER = Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{8,}")
    private val BEGIN_KEY = Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?(-----END [A-Z ]*PRIVATE KEY-----|\\z)")
    private val KNOWN_KEY = Regex("\\b(sk-[A-Za-z0-9_-]{16,}|AKIA[0-9A-Z]{16}|ghp_[A-Za-z0-9]{20,}|AIza[0-9A-Za-z_-]{20,}|xox[a-z]-[A-Za-z0-9-]{10,})")
    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val LONG_TOKEN = Regex("\\b(?=[A-Za-z0-9_-]*\\d)(?=[A-Za-z0-9_-]*[A-Za-z])[A-Za-z0-9_-]{24,}\\b")
    private val URL_USERINFO = Regex("(?i)(https?://)[^/\\s:@]+:[^/\\s@]+@")

    /** 비밀번호·키·토큰·이메일처럼 보이는 부분을 가린다. 완전하지 않으므로 화면에서도 가려진 글을 그대로 보여 준다. */
    fun mask(text: String): String {
        var t = text.take(MAX_INPUT)
        t = BEGIN_KEY.replace(t, "-----PRIVATE KEY $MASK-----")
        t = URL_USERINFO.replace(t) { it.groupValues[1] + MASK + "@" }
        t = SECRET_ASSIGN.replace(t) { it.groupValues[1] + MASK }
        t = BEARER.replace(t) { it.groupValues[1] + MASK }
        t = KNOWN_KEY.replace(t, MASK)
        t = EMAIL.replace(t, MASK)
        t = LONG_TOKEN.replace(t, MASK)
        return t
    }

    private val ERR_LINE = Regex("^\\s*([A-Za-z_][A-Za-z0-9_.]*(?:Error|Exception|Exit|Interrupt|Warning)|StopIteration|KeyboardInterrupt)\\b(?::\\s*(.*))?\\s*$")
    private val FILE_LINE = Regex("File \"[^\"]*\", line (\\d+)")

    /** 마지막으로 나온 `XxxError: 메시지` 줄. 없으면 null. */
    fun errorLine(text: String): String? =
        text.lines().lastOrNull { ERR_LINE.matches(it.trimEnd()) && !it.trimStart().startsWith("File ") }?.trim()

    /** 오류가 난 줄 번호(트레이스백의 마지막 `File ..., line N`). */
    fun lineNumber(text: String): Int? = FILE_LINE.findAll(text).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

    private fun r(
        id: String, title: String, p: String, hint: String, explain: String, answer: String,
    ) = Rule(id, title, Regex(p, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), hint, explain, answer)

    /** 규칙 사전. 위에 있는 것이 먼저 맞는다. 풀이 글의 {1}·{2}는 오류 글에서 뽑은 이름으로 바뀐다. */
    val RULES: List<Rule> = listOf(
        r("syntax_colon", "콜론(:)이 빠졌어요", "SyntaxError: expected ':'", "if·for·while·def·class로 시작하는 줄의 맨 끝을 보세요.", "if, for, while, def, class 같은 줄은 끝에 콜론(:)을 붙여야 그 아래 줄들이 '안쪽 내용'이 돼요. 파이썬이 콜론을 기다리다가 찾지 못했어요.", "문제 줄의 맨 끝에 :를 붙이세요. 예) if x > 3:"),
        r("syntax_unterminated", "따옴표가 닫히지 않았어요", "SyntaxError: (unterminated string literal|EOL while scanning)", "문자열을 시작한 따옴표(\" 또는 ')를 찾아 끝에도 같은 따옴표가 있는지 보세요.", "글자를 따옴표로 열었는데 같은 줄에서 닫지 않았어요. 열린 따옴표와 닫는 따옴표의 종류도 같아야 해요.", "줄 끝에 같은 따옴표를 닫아 주세요. 예) print(\"안녕\")"),
        r("syntax_never_closed", "괄호가 닫히지 않았어요", "SyntaxError: '.' was never closed", "( [ { 를 연 곳과 닫은 곳의 개수를 세어 보세요.", "여는 괄호가 있는데 짝이 되는 닫는 괄호가 없어요. 오류 줄 위쪽에서 괄호를 열고 닫지 않은 곳이 있을 수 있어요.", "빠진 ) ] } 를 짝에 맞게 추가하세요. 오류 줄이 아니라 그 위 줄을 보세요."),
        r("syntax_unmatched", "남는 닫는 괄호가 있어요", "SyntaxError: unmatched '.'", "닫는 괄호 ) ] } 가 하나 더 많지 않은지 보세요.", "여는 괄호 없이 닫는 괄호가 먼저 나왔거나, 닫는 괄호가 하나 더 있어요.", "남는 닫는 괄호를 지우거나 빠진 여는 괄호를 추가하세요."),
        r("syntax_eq", "= 와 == 를 헷갈렸어요", "SyntaxError: (invalid syntax. Maybe you meant '==' or ':=' instead of '='|cannot assign to)", "if 조건 안에서 = 를 쓰지 않았나요?", "=는 값을 넣는 기호, ==는 같은지 비교하는 기호예요. 조건에는 비교(==)를 써야 해요.", "if x == 3: 처럼 ==로 고치세요."),
        r("syntax_invalid", "문법이 맞지 않아요", "SyntaxError: invalid syntax", "오류가 가리킨 줄과 바로 위 줄의 콜론·괄호·따옴표·오타를 보세요.", "파이썬이 이해할 수 없는 모양의 글이 있어요. 흔한 원인은 콜론(:)·괄호·따옴표 빠짐, 키워드 오타예요.", "오류 줄(그리고 바로 위 줄)을 천천히 읽으며 빠진 기호와 철자를 고치세요."),
        r("indent_expected", "들여쓰기가 필요해요", "IndentationError: expected an indented block", "if·for·def 같은 줄 바로 아래 줄이 안쪽으로 들어가 있는지 보세요.", "콜론(:)으로 끝나는 줄 아래에는 안쪽(들여쓴) 줄이 최소 한 줄 있어야 해요.", "아래 줄 앞에 공백 4칸(또는 탭 한 번)을 넣으세요. 아직 내용이 없다면 pass 라고 쓰세요."),
        r("indent_unexpected", "들여쓰기가 필요 없는 곳에 있어요", "IndentationError: unexpected indent", "그 줄 앞의 공백이 위 줄보다 많지 않은지 보세요.", "위 줄이 콜론으로 끝나지 않았는데 이 줄만 안쪽으로 들어가 있어요.", "그 줄의 앞 공백을 위 줄과 같게 맞추세요."),
        r("indent_unindent", "들여쓰기 칸 수가 안 맞아요", "IndentationError: unindent does not match", "같은 덩어리의 줄들은 앞 공백 수가 모두 같아야 해요.", "안쪽 덩어리에서 나올 때 바깥 줄과 공백 수가 정확히 같지 않아요.", "문제 줄의 공백을 바깥 줄과 같은 칸 수로 맞추세요(공백만 쓰는 것을 권해요)."),
        r("tab_error", "탭과 공백이 섞였어요", "TabError", "들여쓰기에 탭 문자와 공백이 같이 쓰였을 수 있어요.", "한 파일에서 탭과 공백을 섞으면 파이썬이 칸 수를 알 수 없어요.", "편집기에서 탭을 공백 4칸으로 바꾸고 한 가지로만 쓰세요."),
        r("name_not_defined", "만들지 않은 이름을 썼어요", "NameError: name '([^']+)' is not defined", "'{1}'를 이 줄보다 먼저 만든 적이 있는지 보세요. 철자와 대소문자도요.", "'{1}'라는 이름(변수·함수)이 아직 없어요. 만들기 전에 쓰거나, 철자·대소문자가 다르거나, 문자열인데 따옴표를 빼먹었을 수 있어요.", "'{1}'를 사용하기 전에 {1} = 값 처럼 먼저 만드세요. 글자라면 \"{1}\" 처럼 따옴표로 감싸세요."),
        r("unbound_local", "함수 안에서 값을 넣기 전에 읽었어요", "UnboundLocalError: .*'([^']+)'", "함수 안에서 '{1}'에 값을 넣는 줄이 있는지 보세요.", "함수 안에서 '{1}'에 값을 넣으면 그 함수 안에서는 새 지역 변수가 돼요. 값을 넣기 전에 읽으면 오류가 나요.", "함수 안에서 '{1}'를 쓰기 전에 값을 넣거나, 바깥 변수를 바꾸려면 함수 맨 위에 global {1} 을 쓰세요."),
        r("type_concat", "글자와 숫자를 더했어요", "TypeError: (can only concatenate str|unsupported operand type\\(s\\) for \\+: '(?:int|float)' and 'str'|unsupported operand type\\(s\\) for \\+: 'str' and '(?:int|float)')", "+ 의 양쪽이 모두 글자이거나 모두 숫자인지 보세요.", "글자(str)와 숫자(int·float)는 + 로 바로 더할 수 없어요.", "숫자를 글자로 바꾸세요: \"나이: \" + str(age). 또는 f\"나이: {age}\" 를 쓰세요."),
        r("type_operand", "계산할 수 없는 종류끼리 연산했어요", "TypeError: unsupported operand type\\(s\\) for ([^:]+): '([^']+)' and '([^']+)'", "연산 기호({1})의 양쪽 값이 어떤 종류인지 보세요.", "'{2}'와 '{3}'는 {1} 연산을 할 수 없어요.", "int()·float()·str()로 종류를 맞춘 뒤 계산하세요. 값이 None이라면 그 값이 왜 비었는지 위에서 찾으세요."),
        r("type_not_callable", "값을 함수처럼 불렀어요", "TypeError: '([^']+)' object is not callable", "이름 뒤에 ( )를 붙였는데 그 이름이 함수가 맞는지 보세요.", "'{1}' 종류의 값 뒤에 ( )를 붙여서 함수처럼 부르려 했어요. 함수 이름과 같은 이름으로 변수를 만들어 덮어쓴 경우가 흔해요.", "변수 이름이 print·list·str 같은 내장 함수 이름과 겹치지 않게 바꾸세요. 곱셈이라면 * 를 쓰세요."),
        r("type_not_subscriptable", "대괄호로 열 수 없는 값이에요", "TypeError: '([^']+)' object is not subscriptable", "[ ]로 꺼내려는 값이 리스트·딕셔너리·문자열이 맞는지 보세요.", "'{1}' 종류는 x[0] 처럼 대괄호로 꺼낼 수 없어요. None인 경우는 함수가 값을 돌려주지 않은(return이 없는) 경우가 흔해요.", "값이 무엇인지 print(type(값)) 으로 확인하고, 함수라면 return이 있는지 보세요."),
        r("type_no_item_assign", "글자는 한 글자씩 바꿀 수 없어요", "TypeError: '(str|tuple)' object does not support item assignment", "s[0] = ... 처럼 한 칸만 바꾸려 하지 않았나요?", "글자(str)와 튜플은 만든 뒤에 일부만 바꿀 수 없어요.", "새 값을 만들어 다시 넣으세요: s = \"가\" + s[1:]. 바꿔야 한다면 list로 바꿔서 쓰세요."),
        r("type_missing_arg", "함수에 값이 모자라요", "TypeError: (\\w+)\\(\\) missing (\\d+) required positional argument", "{1}() 를 부르는 곳의 괄호 안 값 개수를 세어 보세요.", "{1} 함수는 값을 더 받아야 하는데 부르는 쪽에서 {2}개를 안 넣었어요.", "함수를 만든 줄(def)의 매개변수 개수만큼 값을 넣어 부르세요."),
        r("type_too_many_args", "함수에 값을 너무 많이 넣었어요", "TypeError: (\\w+)\\(\\) takes (\\d+) positional arguments? but (\\d+) (?:was|were) given", "{1}() 의 def 줄과 부르는 줄의 값 개수를 비교하세요.", "{1} 함수는 값을 {2}개 받도록 만들었는데 {3}개를 넣었어요. 클래스 안의 함수라면 self 도 하나로 세요.", "부르는 곳의 값 개수를 {2}개에 맞추거나 def 줄의 매개변수를 늘리세요."),
        r("type_not_iterable", "반복할 수 없는 값이에요", "TypeError: '([^']+)' object is not iterable", "for 문이나 list()에 넣은 값이 숫자 하나가 아닌지 보세요.", "'{1}' 종류는 for 로 하나씩 꺼낼 수 없어요. 숫자 하나를 반복하려 한 경우가 흔해요.", "숫자만큼 반복하려면 for i in range(n): 을 쓰세요."),
        r("type_str_int", "글자를 숫자처럼 썼어요", "TypeError: (?:'<'|'>'|'<='|'>=') not supported between instances of '(str|int|float)' and '(str|int|float)'", "input()으로 받은 값은 글자예요. 비교하는 양쪽이 같은 종류인지 보세요.", "글자와 숫자를 크기 비교(<, >)할 수 없어요. input()은 항상 글자를 돌려줘요.", "n = int(input()) 처럼 숫자로 바꾼 뒤 비교하세요."),
        r("value_int", "숫자로 바꿀 수 없는 글이에요", "ValueError: invalid literal for (int|float)\\(\\)(?: with base \\d+)?: (.*)", "{1}()에 넣은 글에 숫자가 아닌 글자·공백·소수점이 있는지 보세요.", "{1}()은 \"123\" 처럼 숫자로만 된 글만 바꿀 수 있어요. 입력 값에 글자나 빈 줄이 들어왔어요.", "바꾸기 전에 값을 print로 찍어 보고, 숫자만 있을 때만 바꾸세요. 소수는 float()를 쓰세요."),
        r("value_unpack", "풀어 담을 개수가 안 맞아요", "ValueError: (not enough|too many) values to unpack", "= 왼쪽 변수 개수와 오른쪽 값 개수를 세어 보세요.", "a, b = 값 처럼 한 번에 담을 때 변수 개수와 값 개수가 같아야 해요.", "변수 개수와 값 개수를 맞추세요. input().split() 이라면 입력을 몇 개 했는지 확인하세요."),
        r("index_range", "번호가 범위를 벗어났어요", "IndexError: (list|string|tuple) (index )?out of range", "리스트 길이(len)와 쓰려는 번호를 비교해 보세요. 번호는 0부터 시작해요.", "길이가 n인 리스트는 0부터 n-1번까지만 있어요. 없는 번호를 꺼내려 했어요.", "번호를 len(리스트) - 1 이하로 하거나, 마지막 값은 [-1]로 꺼내세요. 비어 있는 리스트인지도 확인하세요."),
        r("key_error", "딕셔너리에 없는 키예요", "KeyError: (.*)", "딕셔너리에 {1} 키가 실제로 있는지 print(딕셔너리) 로 보세요.", "딕셔너리에 {1} 라는 키가 없는데 꺼내려 했어요. 철자·대소문자·글자/숫자 종류가 다르면 다른 키예요.", "꺼내기 전에 if 키 in 딕셔너리: 로 확인하거나, 딕셔너리.get(키, 기본값) 을 쓰세요."),
        r("zero_div", "0으로 나눴어요", "ZeroDivisionError", "나누는 쪽(/, //, % 뒤)의 값이 0이 될 수 있는지 보세요.", "어떤 수도 0으로 나눌 수 없어요. 나누는 변수가 0이거나 계산 결과가 0이었어요.", "나누기 전에 if b != 0: 로 확인하세요."),
        r("attr_none", "비어 있는 값(None)에 점(.)을 썼어요", "AttributeError: 'NoneType' object has no attribute '([^']+)'", "점(.) 앞에 있는 값이 None이 된 이유를 위에서 찾으세요.", "점 앞의 값이 None(없음)이라 '{1}'를 쓸 수 없어요. 값을 돌려주지 않는 함수(예: list.sort(), print())의 결과를 변수에 넣은 경우가 흔해요.", "함수에 return이 있는지, 변수에 넣은 함수가 None을 돌려주는 종류(sort·append 등)가 아닌지 확인하세요."),
        r("attr_no", "그런 기능이 없어요", "AttributeError: '([^']+)' object has no attribute '([^']+)'", "'{1}' 종류에 정말 {2} 가 있는지, 철자와 대소문자를 보세요.", "'{1}' 종류의 값에는 {2} 라는 기능(속성·메서드)이 없어요. 철자가 틀렸거나 다른 종류의 값이에요.", "print(type(값)) 과 dir(값) 으로 쓸 수 있는 기능을 확인하고 이름을 고치세요."),
        r("module_not_found", "모듈을 찾지 못했어요", "(?:ModuleNotFoundError|ImportError): No module named '([^']+)'", "'{1}' 철자가 맞는지, 설치했는지 보세요.", "'{1}' 모듈이 이 파이썬에 설치돼 있지 않거나 이름이 틀렸어요. 내 파일 이름을 모듈 이름과 같게 지었을 수도 있어요.", "철자를 고치거나 터미널에서 pip install {1} 로 설치하세요(패키지 이름이 다르면 검색해 보세요). 내 파일 이름이 {1}.py 라면 바꾸세요."),
        r("import_name", "가져오려는 이름이 없어요", "ImportError: cannot import name '([^']+)'", "'{1}' 철자와 그 모듈에 실제로 있는지 보세요.", "모듈은 있는데 그 안에 '{1}' 가 없어요. 철자 오류나 버전 차이가 흔해요.", "철자를 고치고 모듈 설명서에서 이름을 확인하세요."),
        r("file_not_found", "파일을 찾지 못했어요", "FileNotFoundError: .*'([^']*)'", "파일 이름·확장자·폴더 위치를 보세요.", "'{1}' 파일이 지금 프로그램이 실행되는 폴더에 없어요. 이름 철자나 확장자가 다르거나 다른 폴더에 있어요.", "파일을 프로그램과 같은 폴더에 두거나 전체 경로를 쓰세요. import os; print(os.getcwd()) 로 현재 폴더를 확인하세요."),
        r("permission", "파일을 쓸 권한이 없어요", "PermissionError", "그 파일이 다른 프로그램에서 열려 있거나 폴더가 보호돼 있지 않은지 보세요.", "이 파일이나 폴더를 읽거나 쓸 권한이 없어요. 폴더 경로를 파일처럼 열었을 수도 있어요.", "다른 프로그램에서 파일을 닫고, 내가 쓸 수 있는 폴더(바탕화면·문서)에 두세요."),
        r("recursion", "함수가 끝없이 자기 자신을 불러요", "RecursionError", "함수가 자기 자신을 부르는 줄과 멈추는 조건(if)이 있는지 보세요.", "함수가 스스로를 계속 불러서 한계(약 1000번)를 넘었어요. 멈추는 조건이 없거나 도달하지 못해요.", "맨 앞에 멈추는 조건을 넣고(예: if n == 0: return 1), 부를 때 값이 그 조건에 가까워지게 하세요."),
        r("eof", "입력이 끝났어요", "EOFError", "input()을 부르는 횟수와 실제로 줄 입력 개수를 비교하세요.", "input()이 입력을 기다렸는데 더 읽을 입력이 없어요. 입력 없이 실행했거나 입력이 모자라요.", "실행할 때 입력을 줄 수 있게 하거나, 입력 개수에 맞게 input() 호출 수를 줄이세요."),
        r("unicode", "글자 인코딩이 맞지 않아요", "Unicode(?:Decode|Encode)Error", "파일을 열 때 encoding을 지정했는지 보세요.", "파일을 저장한 글자 방식과 읽는 방식이 달라서 글자를 해석하지 못했어요. 한글 파일에서 흔해요.", "open(\"파일\", encoding=\"utf-8\") 로 열어 보고, 안 되면 encoding=\"cp949\" 를 써 보세요."),
        r("stop_iter", "꺼낼 값이 더 없어요", "StopIteration", "next()를 부른 횟수가 값의 개수보다 많지 않은지 보세요.", "next()로 더 꺼내려는데 남은 값이 없어요.", "for 문으로 돌리거나 next(값들, 기본값) 처럼 기본값을 주세요."),
        r("assert", "확인 조건이 거짓이에요", "AssertionError", "assert 줄의 조건이 왜 거짓이 됐는지 값을 찍어 보세요.", "assert 는 '이건 참이어야 한다'는 검사인데 참이 아니었어요.", "조건에 쓰인 변수의 값을 print로 확인해 원인을 고치세요."),
    )

    private val KNOWN_TYPES = Regex("(?:SyntaxError|IndentationError|TabError|NameError|TypeError|ValueError|IndexError|KeyError|AttributeError|ZeroDivisionError|ImportError|ModuleNotFoundError|FileNotFoundError|OSError|RecursionError|UnboundLocalError)")

    private fun fill(t: String, g: List<String>): String {
        var o = t
        for (i in 1..4) o = o.replace("{$i}", g.getOrNull(i)?.trim()?.take(60) ?: "")
        return o
    }

    /**
     * 오류 글을 푼다. 먼저 [mask]로 가린 글에서 찾는다. 오류 줄이 아예 없으면 안내하고, 있는데 규칙에 없으면 "해결 안 됨".
     * 같은 글을 넣으면 항상 같은 답이 나온다(AI가 아니다).
     */
    fun solve(raw: String): Result {
        val text = mask(raw)
        if (text.isBlank()) return Result.Unsolved(null, "오류 글을 붙여 넣어 주세요.", listOf("실행 창에 빨간 글씨로 나온 맨 아래 줄(예: NameError: name 'x' is not defined)을 붙여 넣으면 돼요."))
        val el = errorLine(text) ?: text.lines().map { it.trim() }.lastOrNull { it.isNotEmpty() }
        val hay = if (el != null && ERR_LINE.matches(el)) el else text
        val line = lineNumber(text)
        for (rule in RULES) {
            val m = rule.pattern.find(hay) ?: continue
            val g = m.groupValues
            return Result.Solved(rule, el.orEmpty(), line, fill(rule.hint, g), fill(rule.explain, g), fill(rule.answer, g))
        }
        val known = el?.let { KNOWN_TYPES.find(it)?.value }
        val reason = if (known != null) "$known 이긴 한데, 이 앱의 규칙 사전에 없는 모양이라 정확히 풀지 못했어요." else "파이썬 오류 줄을 찾지 못했거나 이 앱의 규칙 사전에 없는 오류예요."
        return Result.Unsolved(el, reason, listOf(
            "오류 마지막 줄을 그대로 검색해 보세요(비밀번호·개인 정보는 지우고요).",
            "오류가 가리킨 줄 번호${line?.let { "(${it}번째 줄)" } ?: ""}와 그 바로 위 줄을 읽어 보세요.",
            "의심 가는 줄에 print()로 값을 찍어 어떤 값이 들어 있는지 확인하세요.",
            "선생님이나 친구에게 보여 줄 때는 오류 글 전체와 코드 몇 줄을 함께 보여 주세요.",
        ))
    }

    /** 다음에 열 단계. 마지막이면 null. */
    fun next(s: Stage?): Stage? = when (s) { null -> Stage.HINT; Stage.HINT -> Stage.EXPLAIN; Stage.EXPLAIN -> Stage.ANSWER; Stage.ANSWER -> null }

    /** 자주 틀리는 오류 세기(규칙 번호별 횟수). 폰 안에 저장한다. */
    object Stats {
        const val MAX_IDS = 60

        fun add(m: Map<String, Int>, id: String): Map<String, Int> =
            (m + (id to ((m[id] ?: 0) + 1))).entries.sortedByDescending { it.value }.take(MAX_IDS).associate { it.key to it.value }

        fun top(m: Map<String, Int>, n: Int = 5): List<Pair<Rule, Int>> =
            m.entries.sortedByDescending { it.value }.mapNotNull { e -> RULES.firstOrNull { it.id == e.key }?.let { it to e.value } }.take(n)

        fun encode(m: Map<String, Int>): String = m.entries.joinToString(",") { "${it.key}=${it.value}" }
        fun decode(t: String?): Map<String, Int> = t.orEmpty().split(',').mapNotNull {
            val p = it.split('=')
            if (p.size == 2 && RULES.any { r -> r.id == p[0] }) p[0] to (p[1].toIntOrNull()?.coerceIn(1, 9999) ?: return@mapNotNull null) else null
        }.toMap()
    }
}
