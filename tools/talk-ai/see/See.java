// 폰 안의 AI가 화면 사진의 이름 없는 단추를 말로 고를 수 있는지 재는 시험 도구. 앱에는 들어가지 않는다. 돌리는 법: .github/workflows/see-ai.yml
// 쓰는 법: java See <AI 파일> <화면 폴더(set.tsv)> <practice|hidden> <방법들> <그림 토큰 수 또는 0>
import com.google.ai.edge.litertlm.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import javax.imageio.ImageIO;

public class See {
    record Item(String id, Rectangle r) {}
    record Q(String q, String want, String where) {}
    record Screen(String name, BufferedImage img, List<Item> items, List<Q> qs) {}

    static Engine engine;

    static String ask(String system, byte[] png, String text) throws Exception { return ask(system, png, text, 12); }
    static String ask(String system, byte[] png, String text, int tokens) throws Exception {
        ConversationConfig c = new ConversationConfig(Contents.Companion.of(system), Collections.emptyList(), Collections.emptyList(),
            new SamplerConfig(1, 1.0, 1.0, 0), false, null, Collections.emptyMap(), null, false, tokens);
        try (Conversation talk = engine.createConversation(c)) {
            List<Content> parts = List.of(new Content.ImageBytes(png), new Content.Text(text));
            return talk.sendMessage(Contents.Companion.of(parts)).toString().trim().replace('\n', tokens > 12 ? '|' : ' ');
        }
    }

    static byte[] png(BufferedImage i) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        ImageIO.write(i, "png", o);
        return o.toByteArray();
    }

    static BufferedImage crop(BufferedImage img, Rectangle r, int size) {
        BufferedImage out = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(img, 0, 0, size, size, r.x, r.y, r.x + r.width, r.y + r.height, null);
        g.dispose();
        return out;
    }

    /** 단추만 잘라 번호를 붙여 모은 그림. */
    static BufferedImage grid(BufferedImage img, List<Item> items) {
        int cols = Math.max(2, (int) Math.ceil(Math.sqrt(items.size()))), rows = Math.max(1, (items.size() + cols - 1) / cols);
        int side = Math.max(cols, rows), cw = 768 / side;
        BufferedImage out = new BufferedImage(768, 768, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 768, 768);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, cw / 6));
        for (int i = 0; i < items.size(); i++) {
            int x = (i % cols) * cw, y = (i / cols) * cw, pic = cw * 2 / 3;
            g.drawImage(crop(img, items.get(i).r, pic), x + (cw - pic) / 2, y + cw / 4, null);
            g.setColor(new Color(0xCC0000));
            g.drawString(String.valueOf(i + 1), x + 8, y + cw / 5);
            g.setColor(Color.LIGHT_GRAY);
            g.drawRect(x, y, cw - 1, cw - 1);
        }
        g.dispose();
        return out;
    }

    /** 화면 전체에 네모와 번호를 그린 그림. */
    static BufferedImage marked(BufferedImage img, List<Item> items) {
        BufferedImage out = new BufferedImage(img.getWidth(), img.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.drawImage(img, 0, 0, null);
        g.setStroke(new BasicStroke(2));
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 18));
        for (int i = 0; i < items.size(); i++) {
            Rectangle r = items.get(i).r;
            g.setColor(Color.RED);
            g.drawRect(r.x, r.y, r.width, r.height);
            int ly = r.y + r.height + 20 < img.getHeight() ? r.y + r.height : r.y - 20;
            g.fillRect(r.x, ly, 26, 20);
            g.setColor(Color.WHITE);
            g.drawString(String.valueOf(i + 1), r.x + 3, ly + 16);
        }
        g.dispose();
        return out;
    }

    /** "오른쪽 위" 같은 자리 말은 AI에 묻기 전에 네모의 자리로 거른다. */
    static boolean in(Rectangle r, String where, int w, int h) {
        double x = r.getCenterX() / w, y = r.getCenterY() / h;
        return switch (where) {
            case "tr" -> x > 0.5 && y < 0.5;
            case "tl" -> x <= 0.5 && y < 0.5;
            case "br" -> x > 0.5 && y >= 0.5;
            case "bl" -> x <= 0.5 && y >= 0.5;
            case "top" -> y < 0.5;
            case "bottom" -> y >= 0.5;
            case "left" -> x < 0.5;
            case "right" -> x >= 0.5;
            default -> true;
        };
    }

    static int number(String a) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\d+").matcher(a);
        return m.find() ? Integer.parseInt(m.group()) : 0;
    }

    static final String GRID = "너는 단추를 고르는 도구다. 그림에는 빨간 번호가 붙은 작은 단추 그림들이 있다. 사용자가 말한 모양의 단추를 찾아 그 번호만 숫자로 답한다. 말한 모양과 맞는 그림이 하나도 없으면 0 이라고 답한다. 비슷하기만 한 것은 고르지 않는다. 설명하지 않는다.";
    static final String FULL = "너는 단추를 고르는 도구다. 화면 사진의 단추마다 빨간 네모와 번호가 있다. 사용자가 말한 모양의 단추를 찾아 그 번호만 숫자로 답한다. 말한 모양과 맞는 단추가 하나도 없으면 0 이라고 답한다. 비슷하기만 한 것은 고르지 않는다. 설명하지 않는다.";
    static final String YES = "그림은 컴퓨터 화면의 단추 하나다. 사용자가 말한 모양이 이 그림이 맞으면 '예', 다르면 '아니오'라고만 답한다.";
    static final String NAME = "The image is one button from a computer screen. Name the icon on it in one to three English words. Answer only the name.";

    static final String LIST = "The image shows small icon buttons, each with a red number. For every number write one line 'number: icon name' using one to three English words. Do not skip any number. No other text.";

    static final Map<String, int[]> score = new LinkedHashMap<>();

    /** @param pick 고른 단추 이름, 없으면 "-"(누르지 않음). */
    static void mark(String method, Screen s, Q q, String pick, String raw, long ms) {
        int[] t = score.computeIfAbsent(method, k -> new int[6]); // 있는 것: 맞음, 잘못, 안 누름 / 없는 것: 안 누름, 잘못 / 시간
        boolean there = !q.want.equals("-");
        String how;
        if (there) { if (pick.equals(q.want)) { t[0]++; how = "맞음"; } else if (pick.equals("-")) { t[2]++; how = "안누름"; } else { t[1]++; how = "잘못"; } }
        else if (pick.equals("-")) { t[3]++; how = "없음맞음"; } else { t[4]++; how = "잘못"; }
        t[5] += (int) ms;
        System.out.println("SEE\t" + method + "\t" + s.name + "\t" + q.q + "\t" + q.want + "\t" + pick + "\t" + how + "\t" + raw + "\t" + ms);
    }

    /** 앱이 하는 차례 그대로: 한꺼번에 이름 붙이기 → 하나면 크게 다시 → 하나도 없으면 헷갈릴 만한 것만 크게. */
    static void app(Screen s) throws Exception {
        var look = app.linkbridge.core.VoiceLook.INSTANCE;
        List<kotlin.Pair<Integer, Integer>> at = new ArrayList<>();
        for (Item i : s.items) at.add(new kotlin.Pair<>((int) (i.r.getCenterX() * 100 / s.img.getWidth()), (int) (i.r.getCenterY() * 100 / s.img.getHeight())));
        var pic = new app.linkbridge.core.VoiceLook.Pic("x", at, Set.of(), 5, 64, new byte[0]);
        long t0 = System.currentTimeMillis();
        String raw = ask(LIST, png(grid(s.img, s.items)), "List every icon.", 300);
        long list = System.currentTimeMillis() - t0;
        System.out.println("LIST\t" + s.name + "\t" + String.join(",", s.items.stream().map(Item::id).toList()) + "\t" + raw + "\t" + list);
        var names = look.names(raw, s.items.size());
        for (Q q : s.qs) {
            t0 = System.currentTimeMillis();
            var want = look.said("이지스 " + q.q);
            if (want == null) { mark("A", s, q, "-", "말을 모름", list); continue; }
            var pick = look.pick(want, pic, names);
            List<Integer> see = new ArrayList<>(), hit = new ArrayList<>();
            if (pick instanceof app.linkbridge.core.VoiceLook.Pick.Check c) see.add(c.getNo());
            else if (((app.linkbridge.core.VoiceLook.Pick.Ask) pick).getSome().isEmpty()) see.addAll(look.more(want, pic, names));
            StringBuilder said = new StringBuilder();
            for (int no : see) { String n = ask(NAME, png(crop(s.img, s.items.get(no - 1).r, 256)), "Icon name?"); said.append(no).append('=').append(n).append(' '); if (look.sure(want, pic, no, n) != null) hit.add(no); }
            // 지우기·보내기·사기 단추는 앱이 누르지 않고 "N번 맞나요"로 묻는다: 번호가 맞으면 맞은 것으로 센다.
            mark("A", s, q, hit.size() == 1 ? s.items.get(hit.get(0) - 1).id : "-", said.toString(), list + System.currentTimeMillis() - t0);
        }
    }

    public static void main(String[] a) throws Exception {
        String dir = a[1], part = a[2], methods = a[3];
        int budget = Integer.parseInt(a[4]);
        List<Screen> screens = new ArrayList<>();
        Screen s = null;
        for (String line : Files.readAllLines(Path.of(dir, "set.tsv"))) {
            String[] f = line.split("\t");
            if (f[0].equals("S")) {
                s = new Screen(f[2], ImageIO.read(new File(dir, f[2] + ".png")), new ArrayList<>(), new ArrayList<>());
                if (f[1].equals(part)) screens.add(s);
            } else if (f[0].equals("I")) {
                int x = Integer.parseInt(f[2]), y = Integer.parseInt(f[3]);
                s.items.add(new Item(f[1], new Rectangle(x, y, Integer.parseInt(f[4]) - x, Integer.parseInt(f[5]) - y)));
            } else s.qs.add(new Q(f[1], f[2], f[3]));
        }
        Engine.Companion.setNativeMinLogSeverity(LogSeverity.ERROR);
        if (budget > 0) ExperimentalFlags.INSTANCE.setVisualTokenBudget(budget);
        engine = new Engine(new EngineConfig(a[0], new Backend.CPU(), new Backend.CPU(), null, 4096, 1, null));
        engine.initialize();
        for (Screen sc : screens) {
            if (methods.contains("N")) for (Item it : sc.items) {
                long t0 = System.currentTimeMillis();
                String r = ask(NAME, png(crop(sc.img, it.r, 256)), "Icon name?");
                System.out.println("NAME\t" + sc.name + "\t" + it.id + "\t" + r + "\t" + (System.currentTimeMillis() - t0));
            }
            if (methods.contains("L")) {
                long t0 = System.currentTimeMillis();
                String r = ask(LIST, png(grid(sc.img, sc.items)), "List every icon.", 300);
                System.out.println("LIST\t" + sc.name + "\t" + String.join(",", sc.items.stream().map(Item::id).toList()) + "\t" + r + "\t" + (System.currentTimeMillis() - t0));
            }
            if (methods.contains("A")) app(sc);
            for (Q q : sc.qs) {
                List<Item> c = sc.items.stream().filter(i -> in(i.r, q.where, sc.img.getWidth(), sc.img.getHeight())).toList();
                if (methods.contains("G")) {
                    long t0 = System.currentTimeMillis();
                    String raw = ask(GRID, png(grid(sc.img, c)), q.q);
                    int n = number(raw);
                    String g = n >= 1 && n <= c.size() ? c.get(n - 1).id : "-";
                    long t1 = System.currentTimeMillis();
                    mark("G", sc, q, g, raw, t1 - t0);
                    // 되묻기 1: 고른 것 하나만 크게 보여 주고 맞는지 다시 묻는다.
                    String v = g, vr = "";
                    if (!g.equals("-")) { vr = ask(YES, png(crop(sc.img, c.get(n - 1).r, 256)), q.q); if (!vr.startsWith("예")) v = "-"; }
                    long t2 = System.currentTimeMillis();
                    mark("G+V", sc, q, v, raw + "/" + vr, t2 - t0);
                    // 되묻기 2: 차례를 뒤집어 다시 골라 같을 때만.
                    String r2 = "", b = g;
                    if (!g.equals("-")) {
                        List<Item> back = new ArrayList<>(c);
                        Collections.reverse(back);
                        r2 = ask(GRID, png(grid(sc.img, back)), q.q);
                        int m = number(r2);
                        if (!(m >= 1 && m <= back.size() && back.get(m - 1).id.equals(g))) b = "-";
                    }
                    mark("G+R", sc, q, b, raw + "/" + r2, t1 - t0 + System.currentTimeMillis() - t2);
                    mark("G+V+R", sc, q, v.equals("-") || b.equals("-") ? "-" : g, "", System.currentTimeMillis() - t0);
                }
                if (methods.contains("F")) {
                    long t0 = System.currentTimeMillis();
                    String raw = ask(FULL, png(marked(sc.img, c)), q.q);
                    int n = number(raw);
                    mark("F", sc, q, n >= 1 && n <= c.size() ? c.get(n - 1).id : "-", raw, System.currentTimeMillis() - t0);
                }
            }
        }
        score.forEach((m, t) -> {
            int there = t[0] + t[1] + t[2], none = t[3] + t[4];
            System.out.printf("SEESUM %s %s 토큰%d: 있는 것 %d개 중 맞음 %d · 잘못 누름 %d · 안 누름 %d / 없는 것 %d개 중 안 누름 %d · 잘못 %d / 하나에 %.1f초%n",
                part, m, budget, there, t[0], t[1], t[2], none, t[3], t[4], t[5] / 1000.0 / (there + none));
        });
        engine.close();
    }
}
