"""말로 여는 사이트의 첫 화면을 한 번씩 열어 보고 제목과 마지막 주소를 적는다. 없는 주소(DNS·연결 실패)만 실패로 친다."""
import concurrent.futures as cf
import html
import re
import sys
import urllib.error
import urllib.request

UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
text = "".join(open(f"desktop/lb-net/src/{f}.rs", encoding="utf8").read() for f in ("voice_names", "voice_words"))
urls = sorted({u for u in re.findall(r'https://[^"\s\\]+', text) if "{}" not in u})


def one(u):
    try:
        r = urllib.request.urlopen(urllib.request.Request(u, headers={"User-Agent": UA}), timeout=20)
        t = re.search(rb"<title[^>]*>(.*?)</title>", r.read(200_000), re.S | re.I)
        t = html.unescape(t.group(1).decode("utf8", "replace")).strip()[:70] if t else ""
        return u, str(r.status), r.geturl()[:90], " ".join(t.split())
    except urllib.error.HTTPError as e:
        return u, str(e.code), (e.geturl() or "")[:90], ""
    except Exception as e:  # noqa: BLE001
        return u, "없음", type(e).__name__ + " " + str(e)[:80], ""


with cf.ThreadPoolExecutor(12) as p:
    rows = list(p.map(one, urls))
for r in rows:
    print("SITE\t" + "\t".join(r))
bad = [r for r in rows if r[1] == "없음"]
print(f"모두 {len(rows)}, 열리지 않음 {len(bad)}")
sys.exit(bool(bad))
