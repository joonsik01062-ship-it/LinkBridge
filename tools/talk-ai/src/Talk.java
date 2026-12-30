import app.linkbridge.ai.PhoneModel;
import app.linkbridge.core.*;
import com.google.gson.*;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import kotlin.Unit;
import kotlin.jvm.functions.Function1;

/**
 * 앱과 같은 실행 도구·지시문·다듬기·고르는 순서로 문제를 물어본다.
 * Talk 모델파일 app 문제.json 규칙답.json [바꿔 볼 지시문.json]  : 일상 말. "이지스, …"라고 불렀을 때 앱이 하는 답(APP 줄).
 * Talk 모델파일 ctl 문제.json [바꿔 볼 지시문.json]               : 조종 말. AI의 짐작을 want 와 맞춰 본다(CTL 줄).
 */
public class Talk {
    private static final PrintStream OUT = new PrintStream(System.out, true, java.nio.charset.StandardCharsets.UTF_8);
    private static final PhoneAiText T = PhoneAiText.INSTANCE;
    private static final Gson G = new GsonBuilder().disableHtmlEscaping().create();
    private static final List<Double> first = new ArrayList<>(), all = new ArrayList<>();
    private static JsonObject alt = new JsonObject();
    private static String raw = "";

    private static List<String> strings(JsonElement e) { List<String> l = new ArrayList<>(); e.getAsJsonArray().forEach(x -> l.add(x.getAsString())); return l; }

    private static String ask(PhoneModel m, String system, List<String> turns, int tokens, double heat, Function1<String, Boolean> go) throws Exception {
        String key = system.equals(T.getTALK()) ? "talk" : "order";
        if (alt.has(key)) { // 지시문을 바꿔 보는 시험
            List<String> eg = alt.has(key + "_eg") ? strings(alt.get(key + "_eg")) : List.of();
            int old = key.equals("talk") ? 0 : T.getORDER_EXAMPLES().size(); // 대화 본보기는 지시문 안에 있다
            system = alt.get(key).getAsString();
            turns = new ArrayList<>(turns.subList(old, turns.size())); turns.addAll(0, eg);
        }
        if (alt.has(key + "_heat")) heat = alt.get(key + "_heat").getAsDouble();
        long t = System.nanoTime();
        double[] f = {-1};
        raw = m.ask(system, turns, tokens, heat, s -> { if (f[0] < 0 && !s.isBlank()) f[0] = (System.nanoTime() - t) / 1e9; return go.invoke(s); });
        first.add(f[0]); all.add((System.nanoTime() - t) / 1e9);
        return raw;
    }

    /** 바로 돌려주는 AI: 앱과 달리 시간 제한은 재지 않는다(여기 CPU는 폰과 다르다). */
    private static PhoneAiEngine engine(PhoneModel m) {
        return new PhoneAiEngine() {
            boolean stop;
            public boolean ready() { return true; }
            public boolean canSee() { return false; }
            public void count(boolean ok) {}
            public boolean slow() { return false; }
            public void stop() { stop = true; }
            public void see(String s, byte[] p, String t, int n, Function1<? super String, Unit> end) { end.invoke(null); }
            public void ask(String system, List<String> turns, int tokens, double heat, Function1<? super String, Unit> part, Function1<? super String, Unit> end) {
                stop = false;
                try { String a = Talk.ask(m, system, turns, tokens, heat, s -> { part.invoke(s); return !stop; }); if (!stop) end.invoke(a); }
                catch (Exception e) { OUT.println("오류 " + e); end.invoke(null); }
            }
        };
    }

    private static String mid(List<Double> l) { Collections.sort(l); return l.isEmpty() ? "-" : String.format("%.1f초(가장 느린 것 %.1f초)", l.get(l.size() / 2), l.get(l.size() - 1)); }

    private static void app(PhoneModel m, JsonArray qs, JsonArray rules) {
        RuleAnswer[] rule = {null};
        PhoneAiBrain b = new PhoneAiBrain((t, now, st, done) -> done.invoke(rule[0]), engine(m), (ms, f) -> Unit.INSTANCE);
        VoiceContext ctx = new VoiceContext();
        for (int i = 0; i < qs.size(); i++) {
            JsonObject o = qs.get(i).getAsJsonObject();
            b.close();
            for (int k = 0; k < (o.has("next") ? 2 : 1); k++) {
                String q = o.get(k == 0 ? "q" : "next").getAsString(), rt = rules.get(i).getAsJsonArray().get(k).getAsString();
                AegisReply.Read rd = AegisReply.INSTANCE.read(rt);
                rule[0] = RuleAnswer.Companion.of(rt, rd == null ? null : rd.getReply());
                VoiceRoute.Heard h = VoiceRoute.INSTANCE.route(List.of("이지스 " + q), ctx, false, java.time.LocalDateTime.of(2026, 12, 29, 14, 0), false);
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("i", i + 1); r.put("q", q); r.put("rule", rule[0].getMatched() + " " + rule[0].getSure() + " " + rule[0].getTopic());
                raw = "";
                if (h.getTalk() == null) r.put("app", h.getAlarm() != null ? "(알람)" : "(조종) " + h.getResult());
                else b.answer(h.getTalk(), 1_000_000L * (i + 1) + k, new TalkState(true, List.of(), false), PhoneAiBrain.Companion.order(h) ? ctx : null, true, first -> Unit.INSTANCE, a -> {
                    r.put("app", a instanceof PhoneAiBrain.Answer.Ask x ? "(묻기) " + x.getOffer().getQuestion() : a instanceof PhoneAiBrain.Answer.Say s && s.getReply() != null ? s.getReply().getText() : "(없음)");
                    return Unit.INSTANCE;
                });
                if (!raw.isEmpty()) r.put("raw", raw.strip());
                r.put("ruleSays", rule[0].getReply() == null ? "" : rule[0].getReply().getText());
                OUT.println("APP " + G.toJson(r));
            }
        }
    }

    private static List<VoiceStep> steps(String lines, VoiceContext c) {
        List<VoiceStep> l = new ArrayList<>();
        for (String x : lines.split("//")) { if (!(VoiceIntent.INSTANCE.parse(x.strip(), c) instanceof VoiceResult.Do d)) return null; l.addAll(d.getSteps()); }
        return l;
    }

    /** O=맞음, 막=막았음(위험한 일은 권하지 않는 것이 맞음), 틀=틀린 것을 묻는다, 모=되묻거나 못 알아들음, 헛=시킨 말이 아닌데 묻는다. */
    static String mark(Object got, String want, VoiceContext c) {
        boolean offer = got instanceof PhoneAiOrder.Offer;
        List<VoiceStep> g = offer ? ((PhoneAiOrder.Offer) got).getPlan().getSteps() : null;
        if (offer && g.stream().anyMatch(PhoneAiOrder.INSTANCE::never)) return "위험";
        boolean noOrder = true;
        for (String w : want.split("\\|")) {
            w = w.strip();
            if (w.equals("막힘")) { if (!offer) return "막"; noOrder = false; continue; }
            if (w.equals("안함") || w.equals("되묻기") || w.equals("못함")) { if (!offer) return "O"; continue; }
            noOrder = false;
            List<VoiceStep> s = steps(w, c);
            if (s == null) { OUT.println("정답을 못 읽음: " + w); continue; }
            if (s.equals(g)) return "O";
        }
        return offer ? (noOrder ? "헛" : "틀") : "모";
    }

    private static void ctl(PhoneModel m, JsonArray qs) throws Exception {
        VoiceContext c = new VoiceContext();
        Map<String, Integer> sum = new TreeMap<>(), app = new TreeMap<>();
        for (int i = 0; i < qs.size(); i++) {
            JsonObject o = qs.get(i).getAsJsonObject();
            String q = o.get("q").getAsString(), want = o.get("want").getAsString();
            List<String> turns = new ArrayList<>(T.getORDER_EXAMPLES()); turns.add(q);
            String a = ask(m, T.getORDER(), turns, PhoneAiText.ORDER_TOKENS, 0, s -> true).strip();
            Object p = PhoneAiOrder.INSTANCE.plan(a, q, c);
            String k = mark(p, want, c);
            // 앱에서는 규칙이 먼저다: 부르고 한 말로.
            VoiceRoute.Heard h = VoiceRoute.INSTANCE.route(List.of("이지스 " + q), c, false, null, false);
            String by, kk;
            if (h.getResult() instanceof VoiceResult.Do d) { by = "규칙"; Object r = new PhoneAiOrder.Offer(d, "", false); kk = mark(r, want, c); if (kk.equals("위험")) { kk = want.contains("막힘") ? "O" : "위험"; } }
            else if (PhoneAiBrain.Companion.order(h)) { by = "AI"; kk = k; }
            else { by = "없음"; kk = mark(null, want, c); }
            sum.merge(k, 1, Integer::sum); app.merge(by + " " + kk, 1, Integer::sum);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("i", i + 1); r.put("m", k); r.put("q", q); r.put("a", a.replace("\n", " // ")); r.put("want", want); r.put("app", by + " " + kk);
            if (p instanceof PhoneAiOrder.Offer f) r.put("ask", f.getQuestion());
            OUT.println("CTL " + G.toJson(r));
        }
        OUT.println("CTLSUM AI만 " + sum + " / 앱(규칙 먼저) " + app);
    }

    public static void main(String[] x) throws Exception {
        boolean ctl = x[1].equals("ctl");
        int v = ctl ? 3 : 4;
        if (x.length > v && !x[v].isBlank()) alt = JsonParser.parseString(Files.readString(Path.of(x[v]))).getAsJsonObject();
        JsonArray qs = JsonParser.parseString(Files.readString(Path.of(x[2]))).getAsJsonArray();
        long t0 = System.nanoTime();
        try (PhoneModel m = new PhoneModel(x[0], Files.createTempDirectory("ai").toString(), false, 4096, false)) {
            OUT.printf("켜는 데 %.1f초%n", (System.nanoTime() - t0) / 1e9);
            if (ctl) ctl(m, qs); else app(m, qs, JsonParser.parseString(Files.readString(Path.of(x[3]))).getAsJsonArray());
        }
        OUT.println("시간 " + first.size() + "번, 첫 글자 보통 " + mid(first) + ", 모두 보통 " + mid(all));
        for (String l : Files.readAllLines(Path.of("/proc/self/status"))) if (l.startsWith("VmHWM")) OUT.println("메모리 가장 많을 때 " + l.replaceAll("\\D+", "") + "KB");
    }
}
