"""앱과 lbcore 의 class 가 부르는 자바 기능이 minSdk 의 안드로이드에 있는지 본다. 컴퓨터(JDK 21)에는 있고 폰에는 없는 것
(예: List.removeFirst, 안드로이드 15부터)은 시험을 다 통과하고 폰에서 그 줄에 닿는 순간 앱이 꺼진다.
android/ 에서 빌드한 뒤 실행: python3 ci/api_check.py <api-versions.xml> <class 폴더...>"""
import glob, re, subprocess, sys
import xml.etree.ElementTree as ET

MIN = 29

def load(path):
    out = {}
    def since(e, d): return int(float(e.get('since', d)))
    for c in ET.parse(path).getroot().findall('class'):
        cs = since(c, '1')
        m = {x.get('name').split(')')[0] + (')' if '(' in x.get('name') else ''): since(x, cs) for x in c if x.tag in ('method', 'field')}
        out[c.get('name')] = (cs, m, [(s.get('name'), since(s, cs)) for s in c if s.tag in ('extends', 'implements')])
    return out

def find(api, cls, sig):
    """sig 가 처음 생긴 판. 없으면 None."""
    if cls not in api: return None
    cs, members, up = api[cls]
    best = max(cs, members[sig]) if sig in members else None
    for s, at in up:
        v = find(api, s, sig)
        if v is not None and (best is None or max(v, at) < best): best = max(v, at)
    return best

REF = re.compile(r'= (?:Method|InterfaceMethod|Fieldref)\s+\S+\s+// +"?([\w/$\[;]+)"?\."?([\w$<>]+)"?:(\S+)')

def main(xml, roots):
    api = load(xml)
    files = [f for r in roots for f in glob.glob(r + '/**/*.class', recursive=True)]
    assert len(files) > 500, 'class 파일이 %d개뿐이다(먼저 빌드할 것)' % len(files)
    wrong = set()
    for i in range(0, len(files), 100):
        text = subprocess.run(['javap', '-v', '-p'] + files[i:i + 100], capture_output=True, text=True, errors='replace', check=True).stdout
        this = ''
        for line in text.splitlines():
            if line.startswith('Classfile '): this = line.split('/app/linkbridge/')[-1]
            m = REF.search(line)
            if not m or not m[1].startswith(('java/', 'javax/')) or m[1] in ('java/lang/invoke/LambdaMetafactory', 'java/lang/invoke/StringConcatFactory'): continue  # 이 둘은 D8 이 바꿔 준다
            sig = m[2] + (m[3].split(')')[0] + ')' if m[3].startswith('(') else '')
            v = find(api, m[1], sig)
            if v is None or v > MIN: wrong.add((this, m[1], sig, v))
    for w in sorted(wrong, key=str): print('%s 가 %s.%s 를 부른다: 안드로이드 API %s' % (w[0], w[1], w[2], w[3] or '에 없음'))
    print('class %d개, API %d 에 없는 것 %d곳' % (len(files), MIN, len(wrong)))
    sys.exit(1 if wrong else 0)

if __name__ == '__main__': main(sys.argv[1], sys.argv[2:])
