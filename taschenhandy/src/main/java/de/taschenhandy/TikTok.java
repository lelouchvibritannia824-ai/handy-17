package de.taschenhandy;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * TikTok ueber den installierten Edge/Chrome: Das Fenster liegt ausserhalb des Bildschirms,
 * sein Bild kommt ueber die DevTools-Schnittstelle ins Handy, der Ton direkt vom Browser.
 */
public final class TikTok {
    private static final int W = 600, H = 900; // breit genug, damit TikTok nichts abschneidet
    private static final Identifier ID = Identifier.fromNamespaceAndPath("taschenhandy", "tiktok");
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final AtomicBoolean DRAWING = new AtomicBoolean();

    private static volatile int session; // zaehlt hoch, alte Verbindungen werden dann ignoriert
    private static volatile WebSocket socket;
    private static volatile Process browser;
    private static CompletableFuture<?> queue = CompletableFuture.completedFuture(null);
    private static DynamicTexture texture;
    private static boolean running, hooked, frame;
    private static int ticks, nextId;
    public static volatile String status = "";

    private TikTok() {}

    private static int width = 2, height = 3;

    public static Identifier image() { return frame ? ID : null; }
    public static int width() { return width; }
    public static int height() { return height; }

    public static void tick(Minecraft mc) {
        boolean wanted = Phone.view == Phone.View.TIKTOK && Handy.mode != Handy.Mode.CLOSED && Handy.mode != Handy.Mode.CAMERA;
        if (wanted && !running) start(mc);
        else if (!wanted && running) pause();
        else if (!wanted && socket != null && ++ticks % 40 == 0) silence(); // bleibt still im Hintergrund
        // Lautstaerke der Seitentasten auf das Video uebertragen
        else if (running && ++ticks % 10 == 0) {
            JsonObject p = new JsonObject();
            p.addProperty("expression", "document.querySelectorAll('video').forEach(v=>{v.muted=false;v.volume="
                    + Music.level() / 10.0 + "})");
            send("Runtime.evaluate", p);
        }
    }

    private static Path findBrowser() {
        for (String variable : List.of("ProgramFiles(x86)", "ProgramFiles", "LOCALAPPDATA")) {
            String root = System.getenv(variable);
            if (root == null) continue;
            for (String exe : List.of("Microsoft/Edge/Application/msedge.exe", "Google/Chrome/Application/chrome.exe")) {
                Path path = Path.of(root, exe);
                if (Files.isRegularFile(path)) return path;
            }
        }
        return null;
    }

    private static void start(Minecraft mc) {
        running = true;
        Music.stop();
        WebSocket open = socket;
        if (open != null && !open.isOutputClosed()) { // Fenster laeuft noch: weiterbenutzen
            cast();
            evaluate("document.querySelectorAll('video').forEach(v=>{const r=v.getBoundingClientRect();"
                    + "if(r.top<innerHeight/2&&r.bottom>innerHeight/2){v.muted=false;v.play()}})");
            return;
        }
        close();
        frame = false;
        int mine = ++session;
        Path exe = findBrowser();
        if (exe == null) {
            status = L.t("Edge/Chrome fehlt", "Edge/Chrome missing");
            return;
        }
        status = L.t("TikTok laedt...", "Loading TikTok...");
        if (!hooked) {
            hooked = true;
            Runtime.getRuntime().addShutdownHook(new Thread(TikTok::stop));
        }
        Path profile = mc.gameDirectory.toPath().resolve("config").resolve("taschenhandy-tiktok").toAbsolutePath();
        Thread thread = new Thread(() -> {
            try {
                Path portFile = profile.resolve("DevToolsActivePort");
                Files.createDirectories(profile);
                Files.deleteIfExists(portFile);
                Process p = new ProcessBuilder(exe.toString(), "--remote-debugging-port=0", "--user-data-dir=" + profile,
                        "--no-first-run", "--no-default-browser-check", "--window-position=-32000,-32000",
                        "--window-size=" + W + "," + H, "--autoplay-policy=no-user-gesture-required",
                        "--disable-backgrounding-occluded-windows", "--disable-renderer-backgrounding",
                        "--disable-background-timer-throttling", "--disable-features=CalculateNativeWinOcclusion",
                        "--app=https://www.tiktok.com/foryou")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                if (mine != session) { p.destroy(); return; }
                browser = p;
                String page = null;
                for (int i = 0; i < 60 && page == null && mine == session; i++) {
                    Thread.sleep(250);
                    if (Files.exists(portFile)) page = findPage(Files.readAllLines(portFile).get(0).trim());
                }
                if (mine != session) return;
                if (page == null) throw new IllegalStateException("keine Verbindung zum Browser");
                WebSocket ws = HTTP.newWebSocketBuilder().buildAsync(URI.create(page), new Frames(mine)).get(10, TimeUnit.SECONDS);
                if (mine != session) { ws.abort(); return; }
                socket = ws;
                JsonObject size = new JsonObject();
                size.addProperty("width", W);
                size.addProperty("height", H);
                size.addProperty("deviceScaleFactor", 1);
                size.addProperty("mobile", false);
                send("Emulation.setDeviceMetricsOverride", size);
                send("Page.enable", new JsonObject());
                cast();
            } catch (Exception e) {
                System.err.println("Taschenhandy TikTok: " + e);
                if (mine == session) status = L.t("TikTok startet nicht", "TikTok failed to start");
            }
        }, "taschenhandy-tiktok");
        thread.setDaemon(true);
        thread.start();
    }

    private static String findPage(String port) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json/list")).build();
        String body = HTTP.send(request, HttpResponse.BodyHandlers.ofString()).body();
        for (JsonElement e : JsonParser.parseString(body).getAsJsonArray()) {
            JsonObject o = e.getAsJsonObject();
            if (o.get("type").getAsString().equals("page") && o.get("url").getAsString().contains("tiktok.com"))
                return o.get("webSocketDebuggerUrl").getAsString();
        }
        return null;
    }

    private static void cast() {
        JsonObject cast = new JsonObject();
        cast.addProperty("format", "jpeg");
        cast.addProperty("quality", 70);
        cast.addProperty("maxWidth", W * 2 / 3);
        cast.addProperty("maxHeight", H * 2 / 3);
        cast.addProperty("everyNthFrame", 2);
        send("Page.startScreencast", cast);
    }

    private static void evaluate(String script) {
        JsonObject p = new JsonObject();
        p.addProperty("expression", script);
        send("Runtime.evaluate", p);
    }

    private static void silence() {
        evaluate("document.querySelectorAll('video').forEach(v=>{v.muted=true;v.pause()})");
    }

    /** App verlassen: anhalten, das Fenster bleibt fuer das naechste Mal offen. */
    public static void pause() {
        if (!running) return;
        running = false;
        silence();
        send("Page.stopScreencast", new JsonObject());
    }

    /** Browser wirklich schliessen (Spiel wird beendet). */
    public static void stop() {
        running = false;
        close();
    }

    private static void close() {
        send("Browser.close", new JsonObject());
        session++;
        socket = null;
        Process p = browser;
        browser = null;
        if (p != null) {
            try {
                if (!p.waitFor(1, TimeUnit.SECONDS)) p.destroyForcibly();
            } catch (InterruptedException e) {
                p.destroyForcibly();
            }
        }
        frame = false;
        status = "";
    }

    /** WebSocket erlaubt nur eine Sendung zur Zeit, daher nacheinander. */
    private static synchronized int send(String method, JsonObject params) {
        WebSocket ws = socket;
        if (ws == null) return -1;
        JsonObject message = new JsonObject();
        message.addProperty("id", ++nextId);
        message.addProperty("method", method);
        message.add("params", params);
        queue = queue.handle((a, b) -> null).thenCompose(x -> ws.sendText(message.toString(), true));
        return nextId;
    }

    /** Mausrad: naechstes oder vorheriges Video (Pfeiltasten der Website). */
    public static void scroll(int step) {
        String key = step > 0 ? "ArrowDown" : "ArrowUp";
        for (String type : List.of("keyDown", "keyUp")) {
            JsonObject p = new JsonObject();
            p.addProperty("type", type);
            p.addProperty("key", key);
            p.addProperty("code", key);
            p.addProperty("windowsVirtualKeyCode", step > 0 ? 40 : 38);
            send("Input.dispatchKeyEvent", p);
        }
    }

    /** Klick an die Stelle (0..1), damit sich auch Hinweisfenster schliessen lassen. */
    public static void click(double x, double y) {
        for (String type : List.of("mousePressed", "mouseReleased")) {
            JsonObject p = new JsonObject();
            p.addProperty("type", type);
            p.addProperty("x", x * W);
            p.addProperty("y", y * H);
            p.addProperty("button", "left");
            p.addProperty("clickCount", 1);
            send("Input.dispatchMouseEvent", p);
        }
    }

    private static final class Frames implements WebSocket.Listener {
        private final StringBuilder text = new StringBuilder();
        private final int mine;

        Frames(int mine) { this.mine = mine; }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                String message = text.toString();
                text.setLength(0);
                try {
                    handle(message);
                } catch (Exception e) {
                    System.err.println("Taschenhandy TikTok: " + e);
                }
            }
            ws.request(1);
            return null;
        }

        private void handle(String message) throws Exception {
            JsonObject o = JsonParser.parseString(message).getAsJsonObject();
            if (mine != session) return;
            if (!o.has("method") || !o.get("method").getAsString().equals("Page.screencastFrame")) return;
            JsonObject params = o.getAsJsonObject("params");
            JsonObject ack = new JsonObject();
            ack.add("sessionId", params.get("sessionId"));
            send("Page.screencastFrameAck", ack);
            if (!DRAWING.compareAndSet(false, true)) return; // Spiel ist noch beim letzten Bild
            BufferedImage picture = null;
            try {
                picture = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(params.get("data").getAsString())));
            } finally {
                if (picture == null) DRAWING.set(false);
            }
            if (picture == null) return;
            int w = picture.getWidth(), h = picture.getHeight();
            int[] pixels = picture.getRGB(0, 0, w, h, null, 0, w);
            Minecraft.getInstance().execute(() -> {
                try {
                    if (mine == session) show(w, h, pixels);
                } finally {
                    DRAWING.set(false);
                }
            });
        }
    }

    private static void show(int w, int h, int[] pixels) {
        if (texture == null || texture.getPixels().getWidth() != w || texture.getPixels().getHeight() != h) {
            // register ersetzt und schliesst die alte Textur
            texture = new DynamicTexture(() -> "taschenhandy_tiktok", new NativeImage(w, h, false));
            Minecraft.getInstance().getTextureManager().register(ID, texture);
        }
        NativeImage image = texture.getPixels();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) image.setPixel(x, y, pixels[y * w + x] | 0xFF000000);
        }
        texture.upload();
        width = w;
        height = h;
        frame = true;
        status = "";
    }
}
