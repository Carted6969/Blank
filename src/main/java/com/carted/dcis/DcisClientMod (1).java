package com.carted.dcis;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

public class DcisClientMod implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("dcis-bridge");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("dcis-bridge.json");

    private static final int VIDEO_FPS = 5;
    private static final int VIDEO_DURATION_SEC = 5;
    private static final int VIDEO_TOTAL_FRAMES = VIDEO_FPS * VIDEO_DURATION_SEC; // 25 frames = 5.0s
    private static final int VIDEO_TICK_INTERVAL = 20 / VIDEO_FPS;                // every 4 ticks
    private static final int VIDEO_MAX_DIM = 320;

    public static class Config {
        public String wsUrl = "";
        public String secret = "";
        public String prefix = "[Discord]";
        public String discordView = "on";
        public boolean allowRemoteCapture = true;
    }

    private static class CachedVideo {
        final String author;
        final String name;
        final int totalCount;
        final int width;
        final int height;
        final int fps;
        final int expectedFrames;
        final List<byte[]> frames = new ArrayList<>();
        volatile boolean complete = false;

        CachedVideo(String author, String name, int totalCount, int width, int height, int fps, int expectedFrames) {
            this.author = author;
            this.name = name;
            this.totalCount = totalCount;
            this.width = width;
            this.height = height;
            this.fps = Math.max(1, fps);
            this.expectedFrames = Math.max(1, expectedFrames);
        }

        synchronized void setFrame(int idx, byte[] rgb) {
            while (frames.size() <= idx) {
                frames.add(null);
            }
            frames.set(idx, rgb);
        }

        synchronized int loadedCount() {
            int c = 0;
            for (byte[] f : frames) {
                if (f != null) c++;
            }
            return c;
        }

        synchronized byte[] getFrame(int idx) {
            if (idx < 0 || idx >= frames.size()) return null;
            return frames.get(idx);
        }

        synchronized int size() {
            return frames.size();
        }
    }

    private static Config config = new Config();
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    private static volatile WebSocket ws;
    private static volatile boolean connecting = false;
    private static long lastAttemptMs = 0;
    private static long tickCounter = 0;

    // Attachment viewer caches
    private static final Map<String, Integer> attachCounts = new ConcurrentHashMap<>();
    private static final Map<String, byte[]> imageCache = new ConcurrentHashMap<>();
    private static final Map<String, String> imageNames = new ConcurrentHashMap<>();
    private static final Map<String, String> imageAuthors = new ConcurrentHashMap<>();
    private static final Map<String, CachedVideo> videoCache = new ConcurrentHashMap<>();
    private static final AtomicInteger textureSeq = new AtomicInteger(0);
    private static volatile MediaViewerScreen activeViewer = null;

    // 5-second MC recording state
    private static volatile boolean recordingVideo = false;
    private static String videoId = "";
    private static String videoCaption = "";
    private static int videoWidth = 0;
    private static int videoHeight = 0;
    private static int videoFrameIndex = 0;
    private static long videoNextTick = 0;
    private static final AtomicInteger videoPendingUploads = new AtomicInteger(0);
    private static volatile boolean videoCaptureFinished = false;

    @Override
    public void onInitializeClient() {
        loadConfig();

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommands.literal("dcis-msg")
                .then(ClientCommands.argument("text", StringArgumentType.greedyString()).executes(ctx -> {
                    String text = StringArgumentType.getString(ctx, "text");
                    JsonObject pkt = new JsonObject();
                    pkt.addProperty("type", "chat");
                    pkt.addProperty("text", text);
                    sendPacket(pkt);
                    return 1;
                })));

            dispatcher.register(ClientCommands.literal("dcis-view")
                .then(ClientCommands.argument("mode", StringArgumentType.word()).executes(ctx -> {
                    String mode = StringArgumentType.getString(ctx, "mode").toLowerCase();
                    if (!"on".equals(mode) && !"off".equals(mode)) {
                        localMsg("Use: /dcis-view on or /dcis-view off");
                        return 0;
                    }
                    config.discordView = mode;
                    saveConfig();
                    localMsg("Discord view: " + mode);
                    return 1;
                })));

            dispatcher.register(ClientCommands.literal("dcis-capture")
                .executes(ctx -> {
                    captureAndSend("");
                    return 1;
                })
                .then(ClientCommands.argument("caption", StringArgumentType.greedyString()).executes(ctx -> {
                    captureAndSend(StringArgumentType.getString(ctx, "caption"));
                    return 1;
                })));

            dispatcher.register(ClientCommands.literal("dcis-video")
                .executes(ctx -> {
                    startVideoRecording("");
                    return 1;
                })
                .then(ClientCommands.argument("caption", StringArgumentType.greedyString()).executes(ctx -> {
                    startVideoRecording(StringArgumentType.getString(ctx, "caption"));
                    return 1;
                })));

            dispatcher.register(ClientCommands.literal("dcis-open")
                .then(ClientCommands.argument("id", StringArgumentType.word()).executes(ctx -> {
                    openAttachmentViewer(StringArgumentType.getString(ctx, "id"));
                    return 1;
                })));
        });

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            loadConfig();
            if (ws != null) {
                sendAuth();
            } else {
                connectIfNeeded();
            }
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            tickCounter++;
            if (tickCounter % 40 == 0) {
                connectIfNeeded();
            }
            if (recordingVideo && client.player != null && tickCounter >= videoNextTick) {
                tickVideoCapture(client);
            }
        });

        connectIfNeeded();
    }

    private static void loadConfig() {
        Config loaded = new Config();
        if (Files.exists(CONFIG_PATH)) {
            try {
                Config parsed = GSON.fromJson(Files.readString(CONFIG_PATH), Config.class);
                if (parsed != null) loaded = parsed;
            } catch (Exception e) {
                LOGGER.warn("[DCIS] Could not read config: {}", e.getMessage());
            }
        }
        if (loaded.wsUrl == null) loaded.wsUrl = "";
        if (loaded.secret == null) loaded.secret = "";
        if (loaded.prefix == null || loaded.prefix.isBlank()) loaded.prefix = "[Discord]";
        if (loaded.discordView == null) loaded.discordView = "on";
        config = loaded;
        saveConfig();
    }

    private static void saveConfig() {
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            Files.writeString(CONFIG_PATH, GSON.toJson(config));
        } catch (IOException e) {
            LOGGER.warn("[DCIS] Could not save config: {}", e.getMessage());
        }
    }

    private static void connectIfNeeded() {
        if (ws != null || connecting) return;
        long now = System.currentTimeMillis();
        if (now - lastAttemptMs < 5000) return;
        lastAttemptMs = now;

        if (config.wsUrl == null || config.wsUrl.isBlank()) return;

        connecting = true;
        HTTP.newWebSocketBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .buildAsync(URI.create(config.wsUrl.trim()), new SocketListener())
            .whenComplete((socket, err) -> {
                connecting = false;
                if (err != null) {
                    LOGGER.warn("[DCIS] Connection failed: {}", err.getMessage());
                    ws = null;
                    return;
                }
                ws = socket;
                sendAuth();
            });
    }

    private static void sendAuth() {
        Minecraft mc = Minecraft.getInstance();
        String playerName = mc.player != null ? mc.player.getName().getString() : mc.getUser().getName();
        JsonObject pkt = new JsonObject();
        pkt.addProperty("type", "auth");
        pkt.addProperty("secret", config.secret);
        pkt.addProperty("player", playerName);
        sendPacket(pkt);
    }

    private static boolean sendPacket(JsonObject obj) {
        WebSocket socket = ws;
        if (socket == null) {
            localMsg("Not connected to bridge.");
            return false;
        }
        try {
            socket.sendText(obj.toString(), true);
            return true;
        } catch (Exception e) {
            LOGGER.warn("[DCIS] Send failed: {}", e.getMessage());
            ws = null;
            return false;
        }
    }

    private static void captureAndSend(String caption) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> Screenshot.takeScreenshot(mc.getMainRenderTarget(), image -> {
            CompletableFuture.runAsync(() -> {
                try (NativeImage img = image) {
                    Path tmp = Files.createTempFile("dcis-cap-", ".png");
                    img.writeToFile(tmp);
                    byte[] bytes = Files.readAllBytes(tmp);
                    Files.deleteIfExists(tmp);

                    JsonObject pkt = new JsonObject();
                    pkt.addProperty("type", "capture");
                    pkt.addProperty("caption", caption == null ? "" : caption);
                    pkt.addProperty("image", Base64.getEncoder().encodeToString(bytes));
                    sendPacket(pkt);
                } catch (Exception e) {
                    LOGGER.warn("[DCIS] Screenshot failed: {}", e.getMessage());
                }
            });
        }));
    }

    private static void startVideoRecording(String caption) {
        if (ws == null) {
            localMsg("Not connected to bridge.");
            return;
        }
        if (recordingVideo) {
            localMsg("Already recording a video.");
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player == null) return;
            int srcW = Math.max(2, mc.getWindow().getWidth());
            int srcH = Math.max(2, mc.getWindow().getHeight());
            double scale = Math.min(1.0, (double) VIDEO_MAX_DIM / Math.max(srcW, srcH));
            int outW = Math.max(16, ((int) Math.round(srcW * scale)) & ~1);
            int outH = Math.max(16, ((int) Math.round(srcH * scale)) & ~1);

            videoId = UUID.randomUUID().toString().substring(0, 8);
            videoCaption = caption == null ? "" : caption;
            videoWidth = outW;
            videoHeight = outH;
            videoFrameIndex = 0;
            videoPendingUploads.set(0);
            videoCaptureFinished = false;
            videoNextTick = tickCounter;
            recordingVideo = true;

            JsonObject startPkt = new JsonObject();
            startPkt.addProperty("type", "video_start");
            startPkt.addProperty("id", videoId);
            startPkt.addProperty("width", outW);
            startPkt.addProperty("height", outH);
            startPkt.addProperty("fps", VIDEO_FPS);
            startPkt.addProperty("caption", videoCaption);
            if (!sendPacket(startPkt)) {
                recordingVideo = false;
                return;
            }
            localMsg("Recording 5s video...");
        });
    }

    private static void tickVideoCapture(Minecraft mc) {
        if (!recordingVideo) return;
        final int idx = videoFrameIndex++;
        final String curId = videoId;
        final int outW = videoWidth;
        final int outH = videoHeight;
        videoNextTick = tickCounter + VIDEO_TICK_INTERVAL;

        if (videoFrameIndex >= VIDEO_TOTAL_FRAMES) {
            recordingVideo = false;
            videoCaptureFinished = true;
        }

        videoPendingUploads.incrementAndGet();
        Screenshot.takeScreenshot(mc.getMainRenderTarget(), image -> {
            CompletableFuture.runAsync(() -> {
                try (NativeImage img = image) {
                    byte[] rgb = resizeToRgb24(img, outW, outH);
                    byte[] compressed = deflateBytes(rgb);

                    JsonObject pkt = new JsonObject();
                    pkt.addProperty("type", "video_frame");
                    pkt.addProperty("id", curId);
                    pkt.addProperty("index", idx);
                    pkt.addProperty("data", Base64.getEncoder().encodeToString(compressed));
                    sendPacket(pkt);
                } catch (Exception e) {
                    LOGGER.warn("[DCIS] Video frame {} failed: {}", idx, e.getMessage());
                } finally {
                    if (videoPendingUploads.decrementAndGet() == 0 && videoCaptureFinished) {
                        JsonObject endPkt = new JsonObject();
                        endPkt.addProperty("type", "video_end");
                        endPkt.addProperty("id", curId);
                        sendPacket(endPkt);
                    }
                }
            });
        });
    }

    private static byte[] resizeToRgb24(NativeImage img, int outW, int outH) {
        int srcW = img.getWidth();
        int srcH = img.getHeight();
        byte[] rgb = new byte[outW * outH * 3];
        int pos = 0;
        for (int y = 0; y < outH; y++) {
            int sy = (int) (((long) y * srcH) / outH);
            if (sy >= srcH) sy = srcH - 1;
            for (int x = 0; x < outW; x++) {
                int sx = (int) (((long) x * srcW) / outW);
                if (sx >= srcW) sx = srcW - 1;
                int argb = img.getPixel(sx, sy);
                rgb[pos++] = (byte) ((argb >>> 16) & 0xFF);
                rgb[pos++] = (byte) ((argb >>> 8) & 0xFF);
                rgb[pos++] = (byte) (argb & 0xFF);
            }
        }
        return rgb;
    }

    private static byte[] deflateBytes(byte[] input) {
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        deflater.setInput(input);
        deflater.finish();
        ByteArrayOutputStream baos = new ByteArrayOutputStream(input.length / 2);
        byte[] buf = new byte[8192];
        while (!deflater.finished()) {
            int n = deflater.deflate(buf);
            if (n > 0) baos.write(buf, 0, n);
        }
        deflater.end();
        return baos.toByteArray();
    }

    private static byte[] inflateBytes(byte[] input) throws Exception {
        Inflater inflater = new Inflater();
        inflater.setInput(input);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(input.length * 3);
        byte[] buf = new byte[8192];
        try {
            while (!inflater.finished()) {
                int n = inflater.inflate(buf);
                if (n > 0) {
                    baos.write(buf, 0, n);
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break;
                }
            }
        } finally {
            inflater.end();
        }
        return baos.toByteArray();
    }

    private static void openAttachmentViewer(String attachId) {
        int total = attachCounts.getOrDefault(attachId, 1);
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            MediaViewerScreen screen = new MediaViewerScreen(attachId, total);
            activeViewer = screen;
            mc.setScreen(screen);
            screen.requestAttachment(0);
        });
    }

    private static void requestAttachmentFromBot(String attachId, int index) {
        JsonObject pkt = new JsonObject();
        pkt.addProperty("type", "fetch_attach");
        pkt.addProperty("id", attachId);
        pkt.addProperty("index", index);
        sendPacket(pkt);
    }

    private static void localMsg(String text) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.sendSystemMessage(Component.literal(config.prefix + " " + text));
            }
        });
    }

    private static class SocketListener implements WebSocket.Listener {
        private final StringBuilder buf = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String raw = buf.toString();
                buf.setLength(0);
                handleIncoming(raw);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            ws = null;
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            ws = null;
        }
    }

    private static String getStr(JsonObject obj, String key, String fallback) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : fallback;
    }

    private static int getInt(JsonObject obj, String key, int fallback) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsInt() : fallback;
    }

    private static void handleIncoming(String raw) {
        JsonObject msg;
        try {
            msg = JsonParser.parseString(raw).getAsJsonObject();
        } catch (Exception e) {
            return;
        }

        String type = getStr(msg, "type", "");

        if ("authed".equals(type)) {
            localMsg("Connected.");
            return;
        }

        if ("system".equals(type) && msg.has("text")) {
            localMsg(getStr(msg, "text", ""));
            return;
        }

        if ("discord_chat".equals(type)) {
            if ("off".equalsIgnoreCase(config.discordView)) return;
            String author = getStr(msg, "author", "Discord");
            String text = getStr(msg, "text", "");
            String attachId = getStr(msg, "attachId", "");
            int attachCount = getInt(msg, "attachCount", 0);
            String attachLabel = getStr(msg, "attachLabel", "");

            if (attachCount > 0 && !attachId.isBlank()) {
                attachCounts.put(attachId, attachCount);
            }

            Minecraft mc = Minecraft.getInstance();
            mc.execute(() -> {
                if (mc.player == null) return;
                MutableComponent line = Component.literal(config.prefix + " <" + author + ">");
                if (!text.isBlank()) {
                    line.append(Component.literal(" " + text));
                }
                if (attachCount > 0 && !attachId.isBlank()) {
                    String label = attachLabel.isBlank()
                        ? ("[" + attachCount + " " + (attachCount == 1 ? "Attachment" : "Attachments") + "]")
                        : attachLabel;
                    String hover = "Click to view in Minecraft";
                    Style linkStyle = Style.EMPTY
                        .withColor(ChatFormatting.AQUA)
                        .withUnderlined(true)
                        .withClickEvent(new ClickEvent.RunCommand("/dcis-open " + attachId))
                        .withHoverEvent(new HoverEvent.ShowText(Component.literal(hover)));
                    line.append(Component.literal(" "))
                        .append(Component.literal(label).withStyle(linkStyle));
                }
                mc.player.sendSystemMessage(line);
            });
            return;
        }

        if ("attach_data".equals(type)) {
            String id = getStr(msg, "id", "");
            int idx = getInt(msg, "index", 0);
            int total = getInt(msg, "total", 1);
            String name = getStr(msg, "name", "image.png");
            String author = getStr(msg, "author", "Discord");
            String b64 = getStr(msg, "data", "");

            attachCounts.put(id, total);
            CompletableFuture.runAsync(() -> {
                byte[] bytes = Base64.getDecoder().decode(b64);
                String key = id + ":" + idx;
                if (imageCache.size() > 30) imageCache.clear();
                imageCache.put(key, bytes);
                imageNames.put(key, name);
                imageAuthors.put(key, author);

                Minecraft mc = Minecraft.getInstance();
                mc.execute(() -> {
                    MediaViewerScreen viewer = activeViewer;
                    if (viewer != null && id.equals(viewer.attachId) && idx == viewer.currentIndex) {
                        viewer.loadPngBytes(bytes, author, name, total);
                    }
                });
            });
            return;
        }

        if ("attach_video_start".equals(type)) {
            String id = getStr(msg, "id", "");
            int idx = getInt(msg, "index", 0);
            int total = getInt(msg, "total", 1);
            String name = getStr(msg, "name", "video.mp4");
            String author = getStr(msg, "author", "Discord");
            int width = getInt(msg, "width", 320);
            int height = getInt(msg, "height", 180);
            int fps = getInt(msg, "fps", 8);
            int frameCount = getInt(msg, "frameCount", 1);

            attachCounts.put(id, total);
            String key = id + ":" + idx;
            if (videoCache.size() > 6) videoCache.clear();
            CachedVideo vid = new CachedVideo(author, name, total, width, height, fps, frameCount);
            videoCache.put(key, vid);

            Minecraft mc = Minecraft.getInstance();
            mc.execute(() -> {
                MediaViewerScreen viewer = activeViewer;
                if (viewer != null && id.equals(viewer.attachId) && idx == viewer.currentIndex) {
                    viewer.startVideoPlayback(vid);
                }
            });
            return;
        }

        if ("attach_video_frame".equals(type)) {
            String id = getStr(msg, "id", "");
            int idx = getInt(msg, "index", 0);
            int frameIndex = getInt(msg, "frameIndex", 0);
            String b64 = getStr(msg, "data", "");
            String key = id + ":" + idx;
            CachedVideo vid = videoCache.get(key);
            if (vid == null || b64.isEmpty()) return;

            CompletableFuture.runAsync(() -> {
                try {
                    byte[] compressed = Base64.getDecoder().decode(b64);
                    byte[] rgb = inflateBytes(compressed);
                    if (rgb.length == vid.width * vid.height * 3) {
                        vid.setFrame(frameIndex, rgb);
                    }
                } catch (Exception e) {
                    LOGGER.warn("[DCIS] Video frame decode error: {}", e.getMessage());
                }
            });
            return;
        }

        if ("attach_video_end".equals(type)) {
            String id = getStr(msg, "id", "");
            int idx = getInt(msg, "index", 0);
            CachedVideo vid = videoCache.get(id + ":" + idx);
            if (vid != null) {
                vid.complete = true;
            }
            return;
        }

        if ("attach_error".equals(type)) {
            String id = getStr(msg, "id", "");
            String err = getStr(msg, "error", "Failed to load attachment.");
            Minecraft mc = Minecraft.getInstance();
            mc.execute(() -> {
                MediaViewerScreen viewer = activeViewer;
                if (viewer != null && id.equals(viewer.attachId)) {
                    viewer.setStatus(err);
                } else {
                    localMsg(err);
                }
            });
            return;
        }

        if ("capture_req".equals(type)) {
            if (!config.allowRemoteCapture) return;
            captureAndSend(getStr(msg, "caption", ""));
            return;
        }

        if ("video_req".equals(type)) {
            if (!config.allowRemoteCapture) return;
            startVideoRecording(getStr(msg, "caption", ""));
        }
    }

    private static class MediaViewerScreen extends Screen {
        final String attachId;
        int totalCount;
        int currentIndex = 0;

        // Shared GPU texture state
        private Identifier currentTexId = null;
        private DynamicTexture videoDynTex = null;
        private int mediaWidth = 0;
        private int mediaHeight = 0;
        private String headerText = "Loading...";
        private String statusText = "Loading...";

        // Video playback state
        private CachedVideo playingVideo = null;
        private boolean paused = false;
        private int playFrame = 0;
        private int lastUploadedFrame = -1;
        private long lastFrameAdvanceMs = 0L;

        private Button prevBtn;
        private Button nextBtn;
        private Button playPauseBtn;

        MediaViewerScreen(String attachId, int totalCount) {
            super(Component.literal("Discord Media Viewer"));
            this.attachId = attachId;
            this.totalCount = Math.max(1, totalCount);
        }

        @Override
        protected void init() {
            this.clearWidgets();
            int btnY = this.height - 28;
            int centerX = this.width / 2;

            boolean isVideo = playingVideo != null;

            if (totalCount > 1) {
                prevBtn = Button.builder(Component.literal("< Prev"), btn -> {
                    if (currentIndex > 0) requestAttachment(currentIndex - 1);
                }).bounds(centerX - (isVideo ? 160 : 115), btnY, 64, 20).build();

                nextBtn = Button.builder(Component.literal("Next >"), btn -> {
                    if (currentIndex < totalCount - 1) requestAttachment(currentIndex + 1);
                }).bounds(centerX + (isVideo ? 96 : 51), btnY, 64, 20).build();

                this.addRenderableWidget(prevBtn);
                this.addRenderableWidget(nextBtn);
            } else {
                prevBtn = null;
                nextBtn = null;
            }

            if (isVideo) {
                playPauseBtn = Button.builder(Component.literal(paused ? "Play" : "Pause"), btn -> {
                    paused = !paused;
                    lastFrameAdvanceMs = System.currentTimeMillis();
                    btn.setMessage(Component.literal(paused ? "Play" : "Pause"));
                }).bounds(centerX - 88, btnY, 80, 20).build();
                this.addRenderableWidget(playPauseBtn);

                this.addRenderableWidget(Button.builder(Component.literal("Close"), btn -> this.onClose())
                    .bounds(centerX + 8, btnY, 80, 20)
                    .build());
            } else {
                playPauseBtn = null;
                this.addRenderableWidget(Button.builder(Component.literal("Close"), btn -> this.onClose())
                    .bounds(centerX - 40, btnY, 80, 20)
                    .build());
            }

            updateNavButtons();
        }

        private void updateNavButtons() {
            if (prevBtn != null) prevBtn.active = currentIndex > 0;
            if (nextBtn != null) nextBtn.active = currentIndex < totalCount - 1;
        }

        void requestAttachment(int index) {
            this.currentIndex = Math.max(0, Math.min(totalCount - 1, index));
            String key = attachId + ":" + this.currentIndex;

            CachedVideo cachedVid = videoCache.get(key);
            if (cachedVid != null) {
                startVideoPlayback(cachedVid);
                return;
            }

            byte[] cachedImg = imageCache.get(key);
            if (cachedImg != null) {
                loadPngBytes(
                    cachedImg,
                    imageAuthors.getOrDefault(key, "Discord"),
                    imageNames.getOrDefault(key, "image.png"),
                    totalCount
                );
                return;
            }

            clearMedia();
            this.statusText = "Loading attachment " + (this.currentIndex + 1) + " / " + totalCount + "...";
            this.headerText = "Attachment (" + (this.currentIndex + 1) + " / " + totalCount + ")";
            if (this.width > 0) this.init();
            requestAttachmentFromBot(attachId, this.currentIndex);
        }

        void loadPngBytes(byte[] pngBytes, String author, String name, int total) {
            if (total > 0) this.totalCount = total;
            clearMedia();
            try {
                NativeImage img = NativeImage.read(pngBytes);
                Identifier id = Identifier.fromNamespaceAndPath("dcis-bridge", "media_" + textureSeq.incrementAndGet());
                DynamicTexture dyn = new DynamicTexture(() -> id.toString(), img);
                Minecraft.getInstance().getTextureManager().register(id, dyn);

                this.currentTexId = id;
                this.mediaWidth = img.getWidth();
                this.mediaHeight = img.getHeight();
                this.headerText = author + " - " + name + " (" + (currentIndex + 1) + " / " + totalCount + ")";
                this.statusText = "";
                if (this.width > 0) this.init();
            } catch (Exception e) {
                LOGGER.warn("[DCIS] Failed to decode image: {}", e.getMessage());
                this.statusText = "Could not display image (" + e.getMessage() + ")";
            }
        }

        void startVideoPlayback(CachedVideo vid) {
            if (vid.totalCount > 0) this.totalCount = vid.totalCount;
            clearMedia();

            Identifier id = Identifier.fromNamespaceAndPath("dcis-bridge", "video_" + textureSeq.incrementAndGet());
            DynamicTexture dyn = new DynamicTexture(() -> id.toString(), vid.width, vid.height, false);
            Minecraft.getInstance().getTextureManager().register(id, dyn);

            this.playingVideo = vid;
            this.videoDynTex = dyn;
            this.currentTexId = id;
            this.mediaWidth = vid.width;
            this.mediaHeight = vid.height;
            this.paused = false;
            this.playFrame = 0;
            this.lastUploadedFrame = -1;
            this.lastFrameAdvanceMs = System.currentTimeMillis();
            this.headerText = vid.author + " - " + vid.name + " (" + (currentIndex + 1) + " / " + totalCount + ")";
            this.statusText = "Buffering video...";
            if (this.width > 0) this.init();
        }

        void setStatus(String text) {
            clearMedia();
            this.statusText = text;
            if (this.width > 0) this.init();
        }

        private void clearMedia() {
            this.playingVideo = null;
            this.videoDynTex = null;
            this.lastUploadedFrame = -1;
            if (currentTexId != null) {
                Minecraft.getInstance().getTextureManager().release(currentTexId);
                currentTexId = null;
                mediaWidth = 0;
                mediaHeight = 0;
            }
        }

        private void tickVideoFrame() {
            CachedVideo vid = playingVideo;
            if (vid == null || videoDynTex == null) return;

            int available = vid.size();
            if (available == 0) return;

            long now = System.currentTimeMillis();
            long frameIntervalMs = Math.max(40L, 1000L / vid.fps);

            if (!paused && lastUploadedFrame >= 0 && (now - lastFrameAdvanceMs) >= frameIntervalMs) {
                int next = playFrame + 1;
                if (next < available && vid.getFrame(next) != null) {
                    playFrame = next;
                    lastFrameAdvanceMs = now;
                } else if (vid.complete && available > 0) {
                    playFrame = 0;
                    lastFrameAdvanceMs = now;
                }
            }

            if (playFrame != lastUploadedFrame) {
                byte[] rgb = vid.getFrame(playFrame);
                if (rgb != null) {
                    NativeImage px = videoDynTex.getPixels();
                    if (px != null) {
                        int w = vid.width;
                        int h = vid.height;
                        int p = 0;
                        for (int y = 0; y < h; y++) {
                            for (int x = 0; x < w; x++) {
                                int r = rgb[p++] & 0xFF;
                                int g = rgb[p++] & 0xFF;
                                int b = rgb[p++] & 0xFF;
                                px.setPixel(x, y, 0xFF000000 | (r << 16) | (g << 8) | b);
                            }
                        }
                        videoDynTex.upload();
                        lastUploadedFrame = playFrame;
                        this.statusText = "";
                    }
                }
            }
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
            super.extractRenderState(graphics, mouseX, mouseY, delta);

            if (playingVideo != null) {
                tickVideoFrame();
            }

            graphics.centeredText(this.font, headerText, this.width / 2, 10, 0xFFFFFFFF);

            boolean readyToDraw = currentTexId != null && mediaWidth > 0 && mediaHeight > 0
                && (playingVideo == null || lastUploadedFrame >= 0);

            if (readyToDraw) {
                int bottomReserve = playingVideo != null ? 82 : 68;
                int maxW = Math.max(40, this.width - 40);
                int maxH = Math.max(40, this.height - bottomReserve);
                float scale = Math.min(maxW / (float) mediaWidth, maxH / (float) mediaHeight);
                int drawW = Math.max(16, Math.round(mediaWidth * scale));
                int drawH = Math.max(16, Math.round(mediaHeight * scale));
                int x = (this.width - drawW) / 2;
                int y = 26 + (maxH - drawH) / 2;

                graphics.fill(x - 2, y - 2, x + drawW + 2, y + drawH + 2, 0xFF30363D);
                graphics.blit(RenderPipelines.GUI_TEXTURED, currentTexId, x, y, 0.0F, 0.0F, drawW, drawH, drawW, drawH);

                if (playingVideo != null) {
                    int totalFrames = Math.max(1, playingVideo.expectedFrames);
                    int loaded = playingVideo.loadedCount();
                    int barY = this.height - 44;
                    int barW = Math.min(260, this.width - 40);
                    int barX = (this.width - barW) / 2;

                    graphics.fill(barX, barY, barX + barW, barY + 4, 0xFF1F2937);
                    int bufW = (int) (barW * Math.min(1.0f, loaded / (float) totalFrames));
                    graphics.fill(barX, barY, barX + bufW, barY + 4, 0xFF475569);
                    int playW = (int) (barW * Math.min(1.0f, (playFrame + 1) / (float) totalFrames));
                    graphics.fill(barX, barY, barX + playW, barY + 4, 0xFF38BDF8);

                    String info = playingVideo.complete
                        ? String.format("%s  %.1fs / %.1fs", paused ? "PAUSED" : "PLAYING",
                            (playFrame + 1) / (float) playingVideo.fps,
                            totalFrames / (float) playingVideo.fps)
                        : ("Buffering " + loaded + "/" + totalFrames + " frames...");
                    graphics.centeredText(this.font, info, this.width / 2, barY - 11, 0xFFCBD5E1);
                }
            } else if (!statusText.isEmpty()) {
                graphics.centeredText(this.font, statusText, this.width / 2, this.height / 2 - 4, 0xFFCBD5E1);
            }
        }

        @Override
        public void onClose() {
            clearMedia();
            if (activeViewer == this) activeViewer = null;
            super.onClose();
        }
    }
}
