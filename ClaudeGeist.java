package geist;

import com.google.gson.*;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import javax.sound.sampled.*;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public class ClaudeGeist implements ClientModInitializer {
    private static final String API = "https://api.groq.com/openai/v1/";
    private static final String SYSTEM = """
        Du bist ein kleiner, freundlicher Claude-Geist in Minecraft und hilfst dem Spieler, auf DonutSMP reich zu werden.
        Antworte auf Deutsch, kurz (maximal 3 Sätze), ohne Markdown.
        Du kennst KEINE aktuellen Preise: erfinde nie welche. Frag nach den Werten aus /ah oder /orders und rechne damit
        Gewinn pro Stück, pro Stack und pro Stunde aus. Empfiehl nichts, was gegen Serverregeln verstößt
        (Cheats, Makros, Dupes), und warne vor Scams.""";

    private final HttpClient http = HttpClient.newHttpClient();
    private final Properties cfg = new Properties();
    private final Deque<JsonObject> history = new ArrayDeque<>();
    private KeyMapping talk, auto, show;
    private volatile boolean pushHeld, autoMode, speaking, busy;
    private boolean visible = true;
    private volatile String bubble = "";
    private volatile long bubbleUntil;

    @Override
    public void onInitializeClient() {
        loadConfig();
        talk = key("talk", InputConstants.KEY_V);
        auto = key("auto", InputConstants.KEY_B);
        show = key("show", InputConstants.KEY_J);

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            pushHeld = talk.isDown();
            while (auto.consumeClick()) {
                autoMode = !autoMode;
                say(autoMode ? "Ich höre jetzt automatisch zu." : "Nur noch Push-to-Talk.", false);
            }
            while (show.consumeClick()) visible = !visible;
        });

        // "!c frage" geht an den Geist und wird NICHT an den Server geschickt
        ClientSendMessageEvents.ALLOW_CHAT.register(msg -> {
            if (!msg.startsWith("!c ")) return true;
            String question = msg.substring(3);
            new Thread(() -> ask(question)).start();
            return false;
        });

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("claudegeist", "ghost"),
                (g, delta) -> draw(g));

        Thread mic = new Thread(this::listen, "claude-geist-mic");
        mic.setDaemon(true);
        mic.start();
    }

    private KeyMapping key(String name, int code) {
        return KeyMappingHelper.registerKeyMapping(new KeyMapping("key.claudegeist." + name,
                InputConstants.Type.KEYBOARD, code, KeyMapping.Category.MISC));
    }

    private void loadConfig() {
        Path file = FabricLoader.getInstance().getConfigDir().resolve("claudegeist.properties");
        try {
            if (!Files.exists(file))
                Files.writeString(file, "apiKey=\nmodel=openai/gpt-oss-120b\nvoice=true\n");
            try (Reader r = Files.newBufferedReader(file)) { cfg.load(r); }
        } catch (IOException e) {
            System.err.println("[ClaudeGeist] Config-Fehler: " + e.getMessage());
        }
    }

    private void draw(GuiGraphicsExtractor g) {
        if (!visible) return;
        Minecraft mc = Minecraft.getInstance();
        long now = System.currentTimeMillis();
        int x = 12, y = 40 + (int) (Math.sin(now / 350.0) * 3);
        int orange = 0xFFD97757, dark = 0xFF2B1B14;
        g.fill(x + 4, y, x + 16, y + 3, orange);
        g.fill(x + 2, y + 3, x + 18, y + 6, orange);
        g.fill(x, y + 6, x + 20, y + 20, orange);
        for (int i = 0; i < 4; i++) g.fill(x + i * 6, y + 20, x + i * 6 + 2, y + 24, orange);
        g.fill(x + 5, y + 8, x + 8, y + 12, dark);
        g.fill(x + 12, y + 8, x + 15, y + 12, dark);

        String status = pushHeld ? "hört zu..." : busy ? "denkt..." : autoMode ? "Auto" : "";
        g.text(mc.font, status, x, y + 28, 0xFFFFFFFF);
        if (now < bubbleUntil) {
            int line = 0;
            StringBuilder sb = new StringBuilder();
            for (String word : (bubble + " \u0000").split("\\s+")) {
                boolean end = word.equals("\u0000");
                if (sb.length() > 0 && (end || mc.font.width(sb + " " + word) > 180)) {
                    g.fill(x + 25, y + line * 11 - 2, x + 215, y + line * 11 + 9, 0xB0000000);
                    g.text(mc.font, sb.toString(), x + 28, y + line * 11, 0xFFFFFFFF);
                    line++;
                    sb.setLength(0);
                }
                if (!end) sb.append(sb.length() > 0 ? " " : "").append(word);
            }
        }
    }

    private void say(String text, boolean aloud) {
        bubble = text;
        bubbleUntil = System.currentTimeMillis() + 6000 + text.length() * 50L;
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) mc.player.sendSystemMessage(Component.literal("§6[Claude] §f" + text));
        });
        if (aloud && Boolean.parseBoolean(cfg.getProperty("voice", "true"))) speak(text);
    }

    private void speak(String text) {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        ProcessBuilder pb;
        if (os.contains("win")) pb = new ProcessBuilder("powershell", "-NoProfile", "-Command",
                "[Console]::InputEncoding=[Text.Encoding]::UTF8; Add-Type -AssemblyName System.Speech; "
                + "$s=New-Object System.Speech.Synthesis.SpeechSynthesizer; "
                + "$s.SelectVoiceByHints('NotSet','NotSet',0,[Globalization.CultureInfo]'de-DE'); "
                + "$s.Speak([Console]::In.ReadToEnd())");
        else if (os.contains("mac")) pb = new ProcessBuilder("say");
        else return;
        speaking = true;
        try {
            Process p = pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (OutputStream out = p.getOutputStream()) { out.write(text.getBytes(StandardCharsets.UTF_8)); }
            p.waitFor();
        } catch (Exception e) {
            System.err.println("[ClaudeGeist] Sprachausgabe: " + e.getMessage());
        } finally {
            speaking = false;
        }
    }

    private void listen() {
        AudioFormat format = new AudioFormat(16000, 16, 1, true, false);
        TargetDataLine line = null;
        ByteArrayOutputStream rec = new ByteArrayOutputStream();
        byte[] buf = new byte[1600];
        int silent = 0;
        while (true) {
            try {
                boolean active = (pushHeld || autoMode) && !speaking && !busy;
                if (!active && rec.size() == 0) {
                    if (line != null) { line.close(); line = null; }
                    Thread.sleep(30);
                    continue;
                }
                boolean finished = !active;
                if (active) {
                    if (line == null) {
                        line = AudioSystem.getTargetDataLine(format);
                        line.open(format);
                        line.start();
                    }
                    int n = line.read(buf, 0, buf.length);
                    boolean loud = false;
                    for (int i = 0; i + 1 < n; i += 2) {
                        int sample = (short) ((buf[i] & 0xFF) | (buf[i + 1] << 8));
                        if (Math.abs(sample) > 1500) { loud = true; break; }
                    }
                    silent = loud ? 0 : silent + 1;
                    if (pushHeld || loud || rec.size() > 0) rec.write(buf, 0, n);
                    // Auto: Ende nach 1 s Stille; Maximum ca. 20 s
                    finished = (!pushHeld && silent >= 20) || rec.size() > 640_000;
                }
                if (finished && rec.size() > 0) {
                    byte[] pcm = rec.toByteArray();
                    rec.reset();
                    if (line != null) { line.close(); line = null; }
                    if (pcm.length > 16000) {
                        String heard = transcribe(pcm, format);
                        if (!heard.isBlank()) ask(heard);
                    }
                }
            } catch (Exception e) {
                rec.reset();
                autoMode = false;
                say("Mikrofon-/Sprachfehler: " + e.getMessage(), false);
                try { Thread.sleep(3000); } catch (InterruptedException ignored) { return; }
            }
        }
    }

    private String transcribe(byte[] pcm, AudioFormat format) throws Exception {
        ByteArrayOutputStream wav = new ByteArrayOutputStream();
        AudioSystem.write(new AudioInputStream(new ByteArrayInputStream(pcm), format, pcm.length / 2),
                AudioFileFormat.Type.WAVE, wav);
        String b = "----geist" + System.nanoTime();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (String[] field : new String[][]{{"model", "whisper-large-v3-turbo"}, {"language", "de"}})
            body.write(("--" + b + "\r\nContent-Disposition: form-data; name=\"" + field[0]
                    + "\"\r\n\r\n" + field[1] + "\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(("--" + b + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(wav.toByteArray());
        body.write(("\r\n--" + b + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return post("audio/transcriptions", "multipart/form-data; boundary=" + b, body.toByteArray())
                .get("text").getAsString();
    }

    private synchronized void ask(String question) {
        busy = true;
        try {
            Minecraft mc = Minecraft.getInstance();
            String inventory = mc.submit(() -> {
                if (mc.player == null) return "";
                StringBuilder sb = new StringBuilder("In der Hand: ")
                        .append(mc.player.getMainHandItem().getHoverName().getString()).append(". Inventar: ");
                var inv = mc.player.getInventory();
                for (int i = 0; i < inv.getContainerSize(); i++) {
                    var s = inv.getItem(i);
                    if (!s.isEmpty()) sb.append(s.getCount()).append("x ").append(s.getHoverName().getString()).append(", ");
                }
                return sb.toString();
            }).get();

            JsonArray messages = new JsonArray();
            messages.add(message("system", SYSTEM + "\n" + inventory));
            history.forEach(messages::add);
            JsonObject user = message("user", question);
            messages.add(user);

            JsonObject req = new JsonObject();
            req.addProperty("model", cfg.getProperty("model", "openai/gpt-oss-120b"));
            req.addProperty("reasoning_effort", "low");
            req.add("messages", messages);
            String answer = post("chat/completions", "application/json", req.toString().getBytes(StandardCharsets.UTF_8))
                    .getAsJsonArray("choices").get(0).getAsJsonObject()
                    .getAsJsonObject("message").get("content").getAsString().trim();

            history.add(user);
            history.add(message("assistant", answer));
            while (history.size() > 8) history.removeFirst();
            busy = false;
            say(answer, true);
        } catch (Exception e) {
            say("Fehler: " + e.getMessage(), false);
        } finally {
            busy = false;
        }
    }

    private static JsonObject message(String role, String content) {
        JsonObject o = new JsonObject();
        o.addProperty("role", role);
        o.addProperty("content", content);
        return o;
    }

    private JsonObject post(String path, String type, byte[] body) throws Exception {
        String key = cfg.getProperty("apiKey", "").trim();
        if (key.isEmpty()) throw new IOException("Kein API-Key in config/claudegeist.properties");
        HttpRequest request = HttpRequest.newBuilder(URI.create(API + path))
                .header("Authorization", "Bearer " + key)
                .header("Content-Type", type)
                .timeout(java.time.Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("Groq HTTP " + response.statusCode());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }
}
