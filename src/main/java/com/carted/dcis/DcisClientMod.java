package com.carted.dcis;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public class DcisClientMod implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("dcis-bridge");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("dcis-bridge.json");

    public static class Config {
        public String wsUrl = "";
        public String secret = "";
        public String prefix = "[Discord]";
        public String discordView = "on";
        public boolean allowRemoteCapture = true;
    }

    private static Config config = new Config();
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    private static volatile WebSocket ws;
    private static volatile boolean connecting = false;
    private static long lastAttemptMs = 0;
    private static long tickCounter = 0;

    @Override
    public void onInitializeClient() {
        loadConfig();

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("dcis-msg")
                .then(ClientCommandManager.argument("text", StringArgumentType.greedyString()).executes(ctx -> {
                    String text = StringArgumentType.getString(ctx, "text");
                    JsonObject pkt = new JsonObject();
                    pkt.addProperty("type", "chat");
                    pkt.addProperty("text", text);
                    sendPacket(pkt);
                    return 1;
                })));

            dispatcher.register(ClientCommandManager.literal("dcis-view")
                .then(ClientCommandManager.argument("mode", StringArgumentType.word()).executes(ctx -> {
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

            dispatcher.register(ClientCommandManager.literal("dcis-capture")
                .executes(ctx -> {
                    captureAndSend("");
                    return 1;
                })
                .then(ClientCommandManager.argument("caption", StringArgumentType.greedyString()).executes(ctx -> {
                    captureAndSend(StringArgumentType.getString(ctx, "caption"));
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

    private static void sendPacket(JsonObject obj) {
        WebSocket socket = ws;
        if (socket == null) {
            localMsg("Not connected to bridge.");
            return;
        }
        try {
            socket.sendText(obj.toString(), true);
        } catch (Exception e) {
            LOGGER.warn("[DCIS] Send failed: {}", e.getMessage());
            ws = null;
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

    private static void handleIncoming(String raw) {
        JsonObject msg;
        try {
            msg = JsonParser.parseString(raw).getAsJsonObject();
        } catch (Exception e) {
            return;
        }

        String type = msg.has("type") ? msg.get("type").getAsString() : "";

        if ("authed".equals(type)) {
            localMsg("Connected.");
            return;
        }

        if ("system".equals(type) && msg.has("text")) {
            localMsg(msg.get("text").getAsString());
            return;
        }

        if ("discord_chat".equals(type)) {
            if ("off".equalsIgnoreCase(config.discordView)) return;
            String author = msg.has("author") ? msg.get("author").getAsString() : "Discord";
            String text = msg.has("text") ? msg.get("text").getAsString() : "";
            localMsg("<" + author + "> " + text);
            return;
        }

        if ("capture_req".equals(type)) {
            if (!config.allowRemoteCapture) return;
            String caption = msg.has("caption") && !msg.get("caption").isJsonNull()
                ? msg.get("caption").getAsString()
                : "";
            captureAndSend(caption);
        }
    }
}
