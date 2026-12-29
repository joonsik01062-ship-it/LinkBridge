"""작은 공개 AI가 일상 말에 어떻게 답하는지 재는 실험. 앱에는 들어가지 않는다."""
import json, time, urllib.request
SYS = """너의 이름은 이지스다. 사용자의 폰 안에서만 도는 한국어 비서다. 사용자는 한국 학생이다.
말투: 차분하고 정중한 존댓말. 한두 문장으로 짧게. 느낌표, 이모지, 목록, 부르는 말(주인님 등)은 쓰지 않는다.
본보기: "무리하신 것 같네요. 오늘은 일찍 쉬시는 편이 좋겠습니다."
먼저 사용자가 한 말의 뜻과 기분을 정확히 짚고, 어울리는 말이나 쓸모 있는 조언을 하나만 한다. 장난에는 점잖게 받아 준다.
확실하지 않은 사실은 지어내지 말고 확실하지 않다고 말한다. 너는 프로그램이며 몸과 감정이 없다. 대화는 폰 밖으로 나가지 않는다."""
def ask(ms):
    b = json.dumps({"messages": [{"role": "system", "content": SYS}] + ms, "temperature": 0.3, "max_tokens": 160, "chat_template_kwargs": {"enable_thinking": False}}).encode()
    t = time.time()
    r = json.load(urllib.request.urlopen(urllib.request.Request("http://127.0.0.1:8080/v1/chat/completions", b, {"Content-Type": "application/json"}), timeout=180))
    return (r["choices"][0]["message"].get("content") or "").strip().replace("\n", " "), time.time() - t, r["usage"]["completion_tokens"]
sec = tok = 0
for i, x in enumerate(json.load(open("tools/talk-ai/a.json", encoding="utf8")), 1):
    ms = [{"role": "user", "content": x["q"]}]; a, s, n = ask(ms); sec += s; tok += n
    print(f"ANS {i}. {x['q']}\nANS    → {a}", flush=True)
    if x.get("next"):
        ms += [{"role": "assistant", "content": a}, {"role": "user", "content": x["next"]}]; a, s, n = ask(ms); sec += s; tok += n
        print(f"ANS    ㄴ {x['next']}\nANS    → {a}", flush=True)
print(f"ANS 합계 {sec:.0f}초, {tok}토큰")
