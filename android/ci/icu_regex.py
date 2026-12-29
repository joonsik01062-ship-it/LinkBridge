"""regex-check.sh 의 도구. hook: JDK 의 Pattern 에 '만들어진 것 적기'를 끼운다. check: 모은 것을 ICU 로 컴파일한다."""
import ctypes, glob, os, re, sys

HOOK = '''
    private static final java.util.HashSet<String> LB_SEEN = new java.util.HashSet<>();
    private static synchronized Pattern lbSeen(Pattern p) {
        String to = System.getenv("LB_RX_OUT");
        if (to == null || LB_SEEN.contains(p.pattern())) return p;
        for (StackTraceElement e : new Throwable().getStackTrace()) {
            String c = e.getClassName();
            if (c.startsWith("app.linkbridge.") && !c.contains("Test")) {
                LB_SEEN.add(p.pattern());
                try (java.io.FileOutputStream o = new java.io.FileOutputStream(to, true)) {
                    o.write((p.pattern() + "\\0").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } catch (java.io.IOException x) { throw new java.io.UncheckedIOException(x); }
                break;
            }
        }
        return p;
    }
'''

def hook(path):
    s = open(path, encoding='utf-8').read()
    s, n = re.subn(r'return (new Pattern\([^;]*\));', r'return lbSeen(\1);', s)
    assert n >= 2, 'Pattern.compile 을 못 찾았다(JDK 가 바뀌었나)'
    i = s.rindex('\n}')
    open(path, 'w', encoding='utf-8').write(s[:i] + HOOK + s[i:])

def icu():
    so = sorted(glob.glob('/usr/lib/*/libicui18n.so.[0-9]*'), key=len)[0]
    v = re.search(r'\.so\.(\d+)', so).group(1)
    lib = ctypes.CDLL(so)
    op, close = getattr(lib, 'uregex_open_' + v), getattr(lib, 'uregex_close_' + v)
    op.restype = ctypes.c_void_p
    close.argtypes = [ctypes.c_void_p]
    def bad(p):
        b = p.encode('utf-16-le')
        st = ctypes.c_int(0)
        h = op(ctypes.c_char_p(b), ctypes.c_int(len(b) // 2), ctypes.c_uint(0), None, ctypes.byref(st))
        if h: close(h)
        return st.value if st.value > 0 else 0
    return bad

LITERAL = re.compile(r'(?:\bRegex|Pattern\.compile)\(\s*(?:"""([\s\S]*?)"""|"((?:[^"\\\n]|\\.)*)")(?=\s*[),])')  # 뒤에 + 로 잇는 조각은 뺀다(통째로는 실행 중에 모은다)
TEMPLATE = re.compile(r'(?<!\\)\$[A-Za-z_{]')
ESC = {'n': '\n', 't': '\t', 'r': '\r'}

def literals(root):
    for f in glob.glob(root + '/**/*.*', recursive=True):
        if not f.endswith(('.kt', '.java')): continue
        s = open(f, encoding='utf-8').read()
        for m in LITERAL.finditer(s):
            raw, q = m.group(1), m.group(2)
            text = raw if raw is not None else q
            if TEMPLATE.search(text): continue  # 끼워 만드는 것은 실행 중에 모은다
            if raw is None:
                text = re.sub(r'\\u([0-9a-fA-F]{4})|\\(.)', lambda x: chr(int(x[1], 16)) if x[1] else ESC.get(x[2], x[2]), q)
            yield '%s:%d' % (f, s.count('\n', 0, m.start()) + 1), text

def check(seen, roots):
    bad = icu()
    # 검사가 살아 있는지: 앱을 꺼뜨렸던 꼴은 반드시 거부되어야 한다.
    assert bad(r'(?<=a_\s??)x') and not bad(r'(?<=a_\s?)x'), 'ICU 검사가 제대로 돌지 않는다'
    ran = [p for p in open(seen, encoding='utf-8').read().split('\0') if p]
    assert len(ran) >= 400, '실행 중에 모은 정규식이 %d개뿐이다' % len(ran)
    lit = [x for r in roots for x in literals(r)]
    wrong = [('시험 중 만들어짐', p) for p in ran if bad(p)] + [(w, p) for w, p in lit if bad(p)]
    for w, p in wrong: print('안드로이드(ICU)가 거부하는 정규식 [%s]\n  %s' % (w, p[:600]))
    print('실행 중 모은 것 %d개, 소스에 적힌 것 %d개, 거부 %d개' % (len(ran), len(lit), len(wrong)))
    sys.exit(1 if wrong else 0)

if __name__ == '__main__':
    if sys.argv[1] == 'hook': hook(sys.argv[2])
    else: check(sys.argv[2], sys.argv[3:])
