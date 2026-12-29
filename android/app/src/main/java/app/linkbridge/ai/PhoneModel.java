package app.linkbridge.ai;

import com.google.ai.edge.litertlm.Backend;
import com.google.ai.edge.litertlm.Content;
import com.google.ai.edge.litertlm.Contents;
import com.google.ai.edge.litertlm.Conversation;
import com.google.ai.edge.litertlm.ConversationConfig;
import com.google.ai.edge.litertlm.Engine;
import com.google.ai.edge.litertlm.EngineConfig;
import com.google.ai.edge.litertlm.LogSeverity;
import com.google.ai.edge.litertlm.Message;
import com.google.ai.edge.litertlm.MessageCallback;
import com.google.ai.edge.litertlm.SamplerConfig;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 받은 AI 파일을 돌리는 얇은 껍데기. 실행 도구(LiteRT-LM)를 부르는 곳은 여기뿐이다.
 * Kotlin 2.4로 만든 라이브러리라 우리 Kotlin 컴파일러가 읽지 못해 자바로 쓴다. 안드로이드를 쓰지 않아 시험(tools/talk-ai)에서도 이 파일을 그대로 쓴다.
 * 만들기·묻기·닫기는 한 스레드에서 차례로 부르고, {@link #stop}만 아무 데서나 부른다. 묻는 말마다 새 대화를 열고 닫으므로 안에 남는 말이 없다.
 */
public final class PhoneModel implements AutoCloseable {
    /** 지금까지 나온 글 전체를 준다. false 를 돌려주면 그만 만든다. */
    public interface Out { boolean text(String soFar); }

    private static final long STOP_WAIT_S = 10;
    /** 이만큼 글자가 하나도 더 안 나오면 멎은 것으로 본다. */
    private static final long STUCK_S = 120;
    private final Engine engine;
    private volatile boolean stop;

    /** 파일을 메모리에 올린다. 몇 초 걸린다. 안 되면 예외를 던진다. */
    public PhoneModel(String path, String cacheDir, boolean gpu, int tokens, boolean quiet) {
        this(path, cacheDir, gpu, tokens, quiet, false);
    }

    /** @param eyes 그림도 볼 수 있게 올린다(메모리를 더 쓴다). */
    public PhoneModel(String path, String cacheDir, boolean gpu, int tokens, boolean quiet, boolean eyes) {
        this(path, cacheDir, gpu, tokens, quiet, eyes, gpu);
    }

    /** @param eyesGpu 그림을 보는 부분만 따로 GPU(참)나 CPU(거짓)에 올린다. */
    public PhoneModel(String path, String cacheDir, boolean gpu, int tokens, boolean quiet, boolean eyes, boolean eyesGpu) {
        // 들은 말이 기록에 남지 않게 도구의 기록을 끈다.
        Engine.Companion.setNativeMinLogSeverity(quiet ? LogSeverity.INFINITY : LogSeverity.WARNING);
        engine = new Engine(new EngineConfig(path, gpu ? new Backend.GPU() : new Backend.CPU(), eyes ? (eyesGpu ? new Backend.GPU() : new Backend.CPU()) : null, null, tokens, eyes ? 1 : null, cacheDir));
        engine.initialize();
    }

    /** @param turns 나눈 말: 사용자, AI, 사용자, …의 차례이고 마지막이 지금 물을 말이다. */
    public String ask(String system, List<String> turns, int maxTokens, double temperature, Out out) throws Exception {
        List<Message> before = new ArrayList<>();
        for (int i = 0; i < turns.size() - 1; i++) before.add(i % 2 == 0 ? Message.Companion.user(turns.get(i)) : Message.Companion.model(turns.get(i)));
        return run(system, before, Contents.Companion.of(turns.get(turns.size() - 1)), maxTokens, temperature, out);
    }

    /** 그림 하나를 보고 답한다. 그림으로 올린({@code eyes}) 때만. */
    public String see(String system, byte[] png, String text, int maxTokens, Out out) throws Exception {
        List<Content> parts = new ArrayList<>();
        parts.add(new Content.ImageBytes(png));
        parts.add(new Content.Text(text));
        return run(system, Collections.emptyList(), Contents.Companion.of(parts), maxTokens, 0, out);
    }

    private String run(String system, List<Message> before, Contents now, int maxTokens, double temperature, Out out) throws Exception {
        stop = false;
        // 0이면 늘 가장 그럴듯한 낱말만 고른다.
        SamplerConfig how = temperature <= 0 ? new SamplerConfig(1, 1.0, 1.0, 0) : new SamplerConfig(40, 0.95, temperature, 0);
        ConversationConfig c = new ConversationConfig(Contents.Companion.of(system), before, Collections.emptyList(), how, false, null, Collections.emptyMap(), null, false, maxTokens);
        LinkedBlockingQueue<Object> box = new LinkedBlockingQueue<>();
        Object end = new Object();
        StringBuilder all = new StringBuilder();
        Conversation talk = engine.createConversation(c);
        try {
            talk.sendMessageAsync(now, new MessageCallback() {
                @Override public void onMessage(Message m) { box.add(m.toString()); }
                @Override public void onDone() { box.add(end); }
                @Override public void onError(Throwable e) { box.add(e); }
            });
            boolean cut = false;
            long until = 0, moved = System.nanoTime();
            while (true) {
                Object x = box.poll(50, TimeUnit.MILLISECONDS);
                if (x == end) break;
                if (x instanceof Throwable) {
                    if (cut) break; // 그만하라고 해서 끝난 것이다
                    throw new Exception(((Throwable) x).getClass().getSimpleName() + ": " + ((Throwable) x).getMessage());
                }
                if (x != null) moved = System.nanoTime();
                boolean stuck = !cut && System.nanoTime() - moved > TimeUnit.SECONDS.toNanos(STUCK_S);
                if (stuck) { talk.cancelProcess(); throw new Exception(STUCK_S + "초 동안 글자가 나오지 않음"); }
                if (x != null && !cut) { all.append((String) x); if (!out.text(all.toString())) stop = true; }
                if (stop && !cut) { cut = true; until = System.nanoTime() + TimeUnit.SECONDS.toNanos(STOP_WAIT_S); talk.cancelProcess(); }
                if (cut && System.nanoTime() > until) throw new Exception("멈추지 않음");
            }
        } finally {
            talk.close();
        }
        return all.toString();
    }

    /** 하던 답을 그만둔다. */
    public void stop() { stop = true; }

    @Override public void close() { engine.close(); }
}
