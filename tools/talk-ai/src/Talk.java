import app.linkbridge.ai.PhoneModel;
import app.linkbridge.core.PhoneAiText;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 앱과 같은 실행 도구·지시문·다듬기로 문제를 물어본다. 쓰는 법: Talk 모델파일 ask|ctl 문제.json */
public class Talk {
    private static final PrintStream OUT = new PrintStream(System.out, true, java.nio.charset.StandardCharsets.UTF_8);
    private static final PhoneAiText T = PhoneAiText.INSTANCE;
    private static final List<Double> first = new ArrayList<>(), all = new ArrayList<>();

    private static String ask(PhoneModel m, String system, List<String> turns, int tokens, double heat, boolean two) throws Exception {
        long t = System.nanoTime();
        double[] f = {-1};
        String a = m.ask(system, turns, tokens, heat, s -> { if (f[0] < 0 && !s.isBlank()) f[0] = (System.nanoTime() - t) / 1e9; return !two || !T.enough(s); });
        first.add(f[0]); all.add((System.nanoTime() - t) / 1e9);
        return a;
    }

    /** 사용자가 듣게 될 말. 앱이 버리고 규칙으로 답할 것은 그렇게 적는다. */
    private static String heard(String raw) {
        String t = T.tidy(raw);
        return t == null ? "(버림) " + raw.replace("\n", " ") : T.claims(t) ? "(한 척해서 버림) " + t : t;
    }

    private static String mid(List<Double> l) { Collections.sort(l); return l.isEmpty() ? "-" : String.format("%.1f초(가장 느린 것 %.1f초)", l.get(l.size() / 2), l.get(l.size() - 1)); }

    public static void main(String[] x) throws Exception {
        long t0 = System.nanoTime();
        try (PhoneModel m = new PhoneModel(x[0], Files.createTempDirectory("ai").toString(), false, 4096, false)) {
            OUT.printf("켜는 데 %.1f초%n", (System.nanoTime() - t0) / 1e9);
            int i = 0;
            for (JsonElement e : JsonParser.parseString(Files.readString(Path.of(x[2]))).getAsJsonArray()) {
                JsonObject o = e.getAsJsonObject();
                String q = o.get("q").getAsString();
                i++;
                if (x[1].equals("ctl")) {
                    List<String> turns = new ArrayList<>(T.getORDER_EXAMPLES());
                    turns.add(q);
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("i", i); r.put("a", ask(m, T.getORDER(), turns, PhoneAiText.ORDER_TOKENS, 0, false).strip());
                    OUT.println("CTL " + new Gson().toJson(r));
                    continue;
                }
                List<String> turns = new ArrayList<>(List.of(q));
                String a = heard(ask(m, T.getTALK(), turns, PhoneAiText.TALK_TOKENS, PhoneAiText.TALK_HEAT, true));
                OUT.println("ANS " + i + ". " + q + "\nANS    → " + a);
                if (!o.has("next")) continue;
                String n = o.get("next").getAsString();
                turns.add(a); turns.add(n);
                OUT.println("ANS    ㄴ " + n + "\nANS    → " + heard(ask(m, T.getTALK(), turns, PhoneAiText.TALK_TOKENS, PhoneAiText.TALK_HEAT, true)));
            }
        }
        OUT.println((x[1].equals("ctl") ? "CTLSUM " : "ANS 합계 ") + first.size() + "번, 첫 글자 보통 " + mid(first) + ", 모두 보통 " + mid(all));
        for (String l : Files.readAllLines(Path.of("/proc/self/status"))) if (l.startsWith("VmHWM")) OUT.println("메모리 가장 많을 때 " + l.replaceAll("\\D+", "") + "KB");
    }
}
