// 팝업·옵션 화면 공용: 연결 상태 글자.
export const STATE_TEXT = {
  connected: ["연결됨", "LinkBridge 앱과 연결돼 있어요."],
  disconnected: ["연결 안 됨", "LinkBridge 앱이 꺼져 있거나 찾을 수 없어요. 노트북에서 앱을 켜 주세요."],
  no_token: ["연결 암호 필요", "아래에 앱의 [연결 암호]를 붙여 넣고 저장해 주세요."],
  bad_token: ["연결 암호가 달라요", "앱의 연결 암호와 달라요. 앱에서 다시 복사해 붙여 넣어 주세요."],
};

export function describeState(s, fresh) {
  if (!s || !STATE_TEXT[s.state]) return ["확인하는 중", "잠시만 기다려 주세요."];
  // 마지막 갱신이 오래됐으면(서비스 워커가 잠든 경우) 알람이 곧 깨운다.
  if (fresh === false) return ["확인하는 중", "잠시 뒤 다시 확인해요."];
  return STATE_TEXT[s.state];
}
