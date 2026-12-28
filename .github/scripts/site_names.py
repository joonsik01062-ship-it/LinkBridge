"""말로 여는 사이트의 첫 화면을 한 번씩 열어 보고 제목과 마지막 주소를 적는다. 이름이 아예 없는 주소만 실패로 친다(해외 서버를 막는 곳은 시간이 다 돼도 넘어간다)."""
import concurrent.futures as cf
import html
import re
import sys
import urllib.error
import urllib.request

UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
# 시험(#[cfg(test)]) 안의 가짜 주소는 보지 않는다.
text = "".join(open(f"desktop/lb-net/src/{f}.rs", encoding="utf8").read().split("#[cfg(test)]")[0] for f in ("voice_names", "voice_words"))
urls = sorted({u for u in re.findall(r'"(https://[a-z0-9./_-]+)', text) if "{}" not in u})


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
closed = [r for r in rows if r[1] == "없음"]
bad = [r for r in closed if "Name or service not known" in r[2] or "No address" in r[2]]
print(f"모두 {len(rows)}, 열리지 않음 {len(closed)}, 없는 이름 {len(bad)}")
sys.exit(bool(bad))
