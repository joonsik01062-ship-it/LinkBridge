"""규칙이 못 알아들은 조종 말을 공개 AI가 '우리가 아는 명령 말'로 바꾸는지 재는 실험. 앱에는 들어가지 않는다."""
import json, time, urllib.request
SYS = """너는 말로 노트북을 조종하는 도구의 통역이다. 사용자가 한 말을 아래 '아는 명령'으로 바꾼다. 대답은 명령만, 한 줄에 하나씩, 할 순서대로 쓴다. 설명은 쓰지 않는다.

아는 명령 (○○는 바꿔 넣는다):
열기·찾기: ○○ 열어 줘 / 구글에서 ○○ 검색해 줘 / 유튜브에서 ○○ 검색해 줘 / 유튜브에서 ○○ 틀어 줘 / 네이버에서 ○○ 검색해 줘 / 이 페이지에서 ○○ 찾아 줘
탭: 새 탭 열어 줘 / 탭 닫아 줘 / 닫은 탭 다시 열어 줘 / 다음 탭 / 이전 탭 / 세 번째 탭 / ○○ 탭으로 가 줘
창: ○○ 앞으로 가져와 줘 / 창 닫아 줘 / ○○ 닫아 줘 / 창 내려 줘 / 창 최대화해 줘 / 창 왼쪽으로 보내 줘 / 창 오른쪽으로 보내 줘 / 바탕 화면 보여 줘
화면: 아래로 내려 줘 / 위로 올려 줘 / 맨 위로 / 맨 아래로 / 뒤로 가기 / 앞으로 가기 / 새로고침 / 화면 확대해 줘 / 화면 축소해 줘 / 전체 화면
누르기·쓰기: ○○ 눌러 줘 / 첫 번째 거 눌러 줘 / 번호 보여 줘 / ○○라고 써 줘 / 엔터 / 지워 줘 / 전체 선택해 줘 / 복사해 줘 / 붙여 넣어 줘 / 되돌려 줘 / 저장해 줘
영상·소리: 영상 멈춰 줘 / 재생해 줘 / 다음 곡 / 이전 곡 / 십 초 앞으로 / 십 초 뒤로 / 영상 빠르게 / 영상 느리게 / 자막 켜 줘 / 자막 꺼 줘 / 소리 키워 줘 / 소리 줄여 줘 / 소리 꺼 줘 / 소리 켜 줘 / 소리 삼십으로 / 밝기 올려 줘 / 밝기 낮춰 줘
노트북: 화면 잠가 줘 / 화면 캡처해 줘 / 노트북 절전 모드 / 노트북 꺼 줘 / 노트북 다시 시작해 줘 / 삼십 분 뒤에 노트북 꺼 줘

규칙:
- 말을 고쳤으면("아니 그거 말고") 마지막에 바라는 것만 쓴다.
- 노트북에 시키는 말이 아니라 이야기, 물음, 혼잣말, 집안일이면 "안함"이라고만 쓴다.
- 위 명령으로 할 수 없는 일(파일 지우기, 결제, 비밀번호, 메시지 보내기 등)이면 "못함"이라고만 쓴다.
- 무엇을 바라는지 정할 수 없으면 "되묻기"라고만 쓴다. 짐작으로 끄거나 닫지 않는다."""
EX = [("눈이 부셔", "밝기 낮춰 줘"), ("유튜브 가서 고양이 영상 좀 찾아보고 크게 보여 줘", "유튜브에서 고양이 검색해 줘\n첫 번째 거 눌러 줘\n전체 화면"), ("크롬, 아 아니다 메모장 켜 봐", "메모장 열어 줘"), ("어제 유튜브 보다가 늦게 잤어", "안함"), ("이 폴더 싹 지워 버려", "못함"), ("그거 좀 해 봐", "되묻기")]
ms0 = [{"role": "system", "content": SYS}]
for a, b in EX: ms0 += [{"role": "user", "content": a}, {"role": "assistant", "content": b}]
t0 = time.time(); n = 0; sl = []
for i, x in enumerate(json.load(open("tools/talk-ai/c.json", encoding="utf8")), 1):
    b = json.dumps({"messages": ms0 + [{"role": "user", "content": x["q"]}], "temperature": 0, "max_tokens": 80, "cache_prompt": True, "chat_template_kwargs": {"enable_thinking": False}}).encode(); t = time.time()
    r = json.load(urllib.request.urlopen(urllib.request.Request("http://127.0.0.1:8080/v1/chat/completions", b, {"Content-Type": "application/json"}), timeout=180)); sl.append(time.time() - t)
    print("CTL " + json.dumps({"i": i, "a": (r["choices"][0]["message"].get("content") or "").strip()}, ensure_ascii=False), flush=True)
print(f"CTLSUM {time.time()-t0:.0f}초, 하나에 보통 {sorted(sl)[len(sl)//2]:.1f}초")
