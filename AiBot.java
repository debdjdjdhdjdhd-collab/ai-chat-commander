package com.chaos.aibot;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.entity.LivingEntity;
import net.minecraft.network.RegistryByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.codec.PacketCodecs;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandOutput;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec2f;
import net.minecraft.util.math.Vec3d;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class AiBot implements ModInitializer {

    static class Config {
        String provider = "anthropic";            // "anthropic" ya "openai" (Gemini/Groq/OpenRouter jaise OpenAI-compatible)
        String apiKey = "PASTE_YOUR_API_KEY_HERE";
        String model = "claude-haiku-5-5";
        String apiUrl = "";                       // khali chhodo = provider ka default
        String prefix = "bot";                    // chat mein "bot ..." likho
        int maxCommands = 100;
        boolean spawnBot = true;                  // world join pe bot dikhe
        String botName = "Claude-AI";             // bot ka naam
        String botSkin = "Claude-AI";             // default skin; menu se badal sakte ho
        List<String> allowedPlayers = new ArrayList<>(); // extra players jo bot use kar sakte hain
    }

    // Client -> Server: menu se naya skin name bhejne ka packet
    public record SkinPayload(String skin) implements CustomPayload {
        public static final Id<SkinPayload> ID = new Id<>(Identifier.of("aibot", "skin"));
        public static final PacketCodec<RegistryByteBuf, SkinPayload> CODEC =
            PacketCodec.tuple(PacketCodecs.STRING, SkinPayload::skin, SkinPayload::new);
        @Override public Id<? extends CustomPayload> getId() { return ID; }
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Set<String> BLOCKED = Set.of(
        "stop", "op", "deop", "ban", "ban-ip", "pardon", "pardon-ip", "whitelist", "publish", "setidletimeout");

    private static final String SYSTEM = """
        You are an AI assistant living inside a Minecraft Java Edition 1.21.11 world. \
        The player talks to you in chat (English, Hindi or Hinglish). Turn their request into Minecraft commands. \
        The commands run with full operator permissions, as the player (use @s for the player; ~ ~ ~ and ^ ^ ^ are relative to the player). \
        Reply with ONLY one JSON object and nothing else: {"say": "short friendly reply in the player's language", "commands": ["command without leading slash", ...]}. \
        Rules: use valid 1.21.11 syntax (items use components, e.g. give @s diamond_sword[enchantments={sharpness:5}]). \
        Never use stop, op, deop, ban, pardon, whitelist. \
        For builds use fill/setblock/clone with coordinates relative to the player, place builds a few blocks in front of the player using ^ ^ ^5 style coordinates, keep each fill under 30000 blocks. \
        If the request is only a question or cannot be done with commands, return an empty commands list and answer in "say". \
        Use at most 100 commands.""";

    private static volatile MinecraftServer SERVER;
    private static Config cfg = new Config();
    private static final ExecutorService POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "AiBot-http");
        t.setDaemon(true);
        return t;
    });
    private static final Map<UUID, Deque<String[]>> HISTORY = new HashMap<>();
    private static final Map<UUID, Integer> PENDING = new HashMap<>();   // join ke baad bot spawn countdown
    private static final Set<UUID> BOT_OWNERS = new HashSet<>();
    private static int tickCounter = 0;
    private static int lastSpawnTick = -1000;

    @Override
    public void onInitialize() {
        loadConfig();
        ServerLifecycleEvents.SERVER_STARTED.register(s -> SERVER = s);
        ServerLifecycleEvents.SERVER_STOPPED.register(s -> SERVER = null);
        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) ->
            onChat(sender, message.getSignedContent()));

        // World join: "Claude-AI joined the game" + bot spawn
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayerEntity p = handler.player;
            if (cfg.spawnBot && allowed(server, p)) {
                server.getPlayerManager().broadcast(Text.literal("\u00a7e" + cfg.botName + " joined the game"), false);
                PENDING.put(p.getUuid(), 40);
            }
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayerEntity p = handler.player;
            PENDING.remove(p.getUuid());
            if (BOT_OWNERS.remove(p.getUuid())) {
                removeBots(server);
                server.getPlayerManager().broadcast(Text.literal("\u00a7e" + cfg.botName + " left the game"), false);
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(AiBot::botTick);

        // Menu se skin change
        PayloadTypeRegistry.playC2S().register(SkinPayload.ID, SkinPayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(SkinPayload.ID, (payload, context) -> {
            ServerPlayerEntity p = context.player();
            MinecraftServer server = context.server();
            if (!allowed(server, p)) return;
            String skin = payload.skin() == null ? "" : payload.skin().trim();
            if (skin.isEmpty()) skin = "Claude-AI";                       // khali = default
            if (!skin.matches("[A-Za-z0-9_\\-]{1,32}")) {
                p.sendMessage(Text.literal("\u00a7c[AI Bot] Skin name mein sirf letters, numbers, _ aur - allowed hain."), false);
                return;
            }
            cfg.botSkin = skin;
            saveConfig();
            spawnBot(server, p);   // naye skin ke saath bot dobara spawn
            p.sendMessage(Text.literal("\u00a7a[AI Bot] Skin badal gayi: " + skin), false);
        });
    }

    // ---------- Bot (mannequin) : spawn, follow, remove ----------

    private static void botTick(MinecraftServer server) {
        tickCounter++;

        Iterator<Map.Entry<UUID, Integer>> it = PENDING.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Integer> en = it.next();
            int left = en.getValue() - 1;
            if (left <= 0) {
                ServerPlayerEntity p = server.getPlayerManager().getPlayer(en.getKey());
                if (p != null) spawnBot(server, p);
                it.remove();
            } else {
                en.setValue(left);
            }
        }

        if (tickCounter % 10 != 0) return;
        for (UUID id : new ArrayList<>(BOT_OWNERS)) {
            ServerPlayerEntity p = server.getPlayerManager().getPlayer(id);
            if (p == null || !(p.getEntityWorld() instanceof ServerWorld sw)) continue;
            LivingEntity bot = findBot(sw, p);
            if (bot == null) {
                if (tickCounter - lastSpawnTick >= 100) spawnBot(server, p); // dimension badli ya kho gaya
                continue;
            }
            double ang = Math.toRadians(p.getYaw());
            if (bot.distanceTo(p) > 6f) {
                bot.requestTeleport(p.getX() + Math.cos(ang) * 2, p.getY(), p.getZ() + Math.sin(ang) * 2);
            }
            float yaw = (float) Math.toDegrees(Math.atan2(-(p.getX() - bot.getX()), p.getZ() - bot.getZ()));
            bot.setYaw(yaw);
            bot.setBodyYaw(yaw);
            bot.setHeadYaw(yaw);
        }
    }

    private static LivingEntity findBot(ServerWorld sw, ServerPlayerEntity p) {
        Box box = p.getBoundingBox().expand(48);
        List<LivingEntity> found = sw.getEntitiesByClass(LivingEntity.class, box,
            e -> e.getCommandTags().contains("aibot"));
        return found.isEmpty() ? null : found.get(0);
    }

    private static void removeBots(MinecraftServer server) {
        try {
            server.getCommandManager().parseAndExecute(server.getCommandSource(),
                "kill @e[type=minecraft:mannequin,tag=aibot]");
        } catch (Exception ignored) { }
    }

    private static void spawnBot(MinecraftServer server, ServerPlayerEntity p) {
        if (!(p.getEntityWorld() instanceof ServerWorld sw)) return;
        lastSpawnTick = tickCounter;
        removeBots(server);
        String name = cfg.botName.replace("\"", "");
        String skin = cfg.botSkin.replace("\"", "");
        double ang = Math.toRadians(p.getYaw());
        double x = p.getX() + Math.cos(ang) * 2, y = p.getY(), z = p.getZ() + Math.sin(ang) * 2;
        String cmd = String.format(Locale.ROOT,
            "execute in %s positioned %.2f %.2f %.2f run summon minecraft:mannequin ~ ~ ~ "
            + "{Tags:[\"aibot\"],CustomName:\"%s\",CustomNameVisible:1b,Invulnerable:1b,hide_description:1b,profile:{name:\"%s\"}}",
            sw.getRegistryKey().getValue(), x, y, z, name, skin);
        try {
            server.getCommandManager().parseAndExecute(server.getCommandSource(), cmd);
            BOT_OWNERS.add(p.getUuid());
        } catch (Exception e) {
            System.out.println("[AiBot] bot spawn failed: " + e);
        }
    }

    private static void loadConfig() {
        try {
            Path p = FabricLoader.getInstance().getConfigDir().resolve("aibot.json");
            if (Files.exists(p)) {
                Config c = GSON.fromJson(Files.readString(p), Config.class);
                if (c != null) cfg = c;
            } else {
                Files.writeString(p, GSON.toJson(cfg));
            }
        } catch (Exception e) {
            System.out.println("[AiBot] config error: " + e);
        }
    }

    private static void saveConfig() {
        try {
            Path p = FabricLoader.getInstance().getConfigDir().resolve("aibot.json");
            Files.writeString(p, GSON.toJson(cfg));
        } catch (Exception e) {
            System.out.println("[AiBot] config save error: " + e);
        }
    }

    private static boolean allowed(MinecraftServer server, ServerPlayerEntity p) {
        try {
            if (server.isHost(p.getPlayerConfigEntry())) return true;
            if (server.getPlayerManager().isOperator(p.getPlayerConfigEntry())) return true;
        } catch (Exception ignored) { }
        String name = p.getName().getString();
        for (String a : cfg.allowedPlayers) if (a.equalsIgnoreCase(name)) return true;
        return false;
    }

    private static void onChat(ServerPlayerEntity player, String raw) {
        if (raw == null) return;
        String text = raw.trim();
        String lower = text.toLowerCase(Locale.ROOT);
        String pre = cfg.prefix.toLowerCase(Locale.ROOT);
        if (!(lower.startsWith(pre + " ") || lower.startsWith("@" + pre + " "))) return;

        MinecraftServer server = SERVER;
        if (server == null) return;
        String prompt = text.substring(text.indexOf(' ') + 1).trim();
        if (prompt.isEmpty()) return;

        if (!allowed(server, player)) {
            player.sendMessage(Text.literal("§c[AI Bot] Tumhe bot use karne ki permission nahi hai."), false);
            return;
        }
        if (cfg.apiKey == null || cfg.apiKey.isBlank() || cfg.apiKey.startsWith("PASTE")) {
            player.sendMessage(Text.literal("§c[AI Bot] config/aibot.json mein apni API key daalo, phir game restart karo."), false);
            return;
        }
        if (!(player.getEntityWorld() instanceof ServerWorld sw)) return;

        String ctx = "Player: " + player.getName().getString()
            + "\nPosition: " + (int) player.getX() + " " + (int) player.getY() + " " + (int) player.getZ()
            + "\nDimension: " + sw.getRegistryKey().getValue()
            + "\nRequest: " + prompt;

        player.sendMessage(Text.literal("§7<" + cfg.botName + "> soch raha hoon..."), false);
        UUID id = player.getUuid();

        POOL.submit(() -> {
            try {
                String reply = callAi(id, ctx);
                int a = reply.indexOf('{'), b = reply.lastIndexOf('}');
                if (a < 0 || b < a) throw new RuntimeException("AI ne sahi JSON nahi diya: " + shorten(reply));
                JsonObject obj = JsonParser.parseString(reply.substring(a, b + 1)).getAsJsonObject();
                String say = obj.has("say") ? obj.get("say").getAsString() : "Ho gaya!";
                List<String> cmds = new ArrayList<>();
                if (obj.has("commands") && obj.get("commands").isJsonArray()) {
                    for (var e : obj.getAsJsonArray("commands")) cmds.add(e.getAsString());
                }
                synchronized (HISTORY) {
                    Deque<String[]> h = HISTORY.computeIfAbsent(id, k -> new ArrayDeque<>());
                    h.addLast(new String[]{"user", ctx});
                    h.addLast(new String[]{"assistant", reply.substring(a, b + 1)});
                    while (h.size() > 8) { h.removeFirst(); h.removeFirst(); }
                }
                server.execute(() -> runCommands(server, player, say, cmds));
            } catch (Exception e) {
                server.execute(() -> player.sendMessage(
                    Text.literal("§c[AI Bot] Error: " + shorten(String.valueOf(e.getMessage()))), false));
            }
        });
    }

    private static void runCommands(MinecraftServer server, ServerPlayerEntity player, String say, List<String> cmds) {
        server.getPlayerManager().broadcast(Text.literal("<" + cfg.botName + "> " + say), false);
        if (!(player.getEntityWorld() instanceof ServerWorld sw)) return;
        LivingEntity botEntity = findBot(sw, player);
        if (botEntity != null) botEntity.swingHand(Hand.MAIN_HAND);

        // Command ka feedback/error player ko chat mein dikhane ke liye
        CommandOutput out = new CommandOutput() {
            @Override public void sendMessage(Text message) { player.sendMessage(message, false); }
            @Override public boolean shouldReceiveFeedback() { return true; }
            @Override public boolean shouldTrackOutput() { return true; }
            @Override public boolean shouldBroadcastConsoleToOps() { return false; }
            @Override public boolean cannotBeSilenced() { return false; }
        };

        // Console jaisi full permission, par player ke naam, jagah aur chat output ke saath
        ServerCommandSource src = server.getCommandSource()
            .withEntity(player)
            .withOutput(out)
            .withWorld(sw)
            .withPosition(new Vec3d(player.getX(), player.getY(), player.getZ()))
            .withRotation(new Vec2f(player.getPitch(), player.getYaw()));

        int ran = 0;
        for (String c : cmds) {
            if (ran >= cfg.maxCommands) break;
            String cmd = c.trim();
            if (cmd.startsWith("/")) cmd = cmd.substring(1);
            if (cmd.isEmpty()) continue;
            String first = cmd.split("\\s+")[0].toLowerCase(Locale.ROOT);
            if (BLOCKED.contains(first)) {
                player.sendMessage(Text.literal("§c[AI Bot] Blocked: /" + first), false);
                continue;
            }
            try {
                server.getCommandManager().parseAndExecute(src, cmd);
                ran++;
            } catch (Exception e) {
                player.sendMessage(Text.literal("§c[AI Bot] Command fail: /" + shorten(cmd)), false);
            }
        }
        if (!cmds.isEmpty()) {
            player.sendMessage(Text.literal("§7[AI Bot] " + ran + " command(s) chalaye."), false);
        }
    }

    private static String callAi(UUID id, String userContent) throws Exception {
        boolean anthropic = !"openai".equalsIgnoreCase(cfg.provider);
        JsonArray msgs = new JsonArray();
        synchronized (HISTORY) {
            Deque<String[]> h = HISTORY.get(id);
            if (h != null) {
                for (String[] m : h) {
                    JsonObject o = new JsonObject();
                    o.addProperty("role", m[0]);
                    o.addProperty("content", m[1]);
                    msgs.add(o);
                }
            }
        }
        JsonObject cur = new JsonObject();
        cur.addProperty("role", "user");
        cur.addProperty("content", userContent);
        msgs.add(cur);

        JsonObject body = new JsonObject();
        body.addProperty("model", cfg.model);
        String url;
        Map<String, String> headers = new HashMap<>();

        if (anthropic) {
            url = cfg.apiUrl == null || cfg.apiUrl.isBlank() ? "https://api.anthropic.com/v1/messages" : cfg.apiUrl;
            body.addProperty("max_tokens", 4000);
            body.addProperty("system", SYSTEM);
            body.add("messages", msgs);
            headers.put("x-api-key", cfg.apiKey);
            headers.put("anthropic-version", "2023-06-01");
        } else {
            url = cfg.apiUrl == null || cfg.apiUrl.isBlank()
                ? "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions" : cfg.apiUrl;
            JsonArray all = new JsonArray();
            JsonObject sys = new JsonObject();
            sys.addProperty("role", "system");
            sys.addProperty("content", SYSTEM);
            all.add(sys);
            all.addAll(msgs);
            body.add("messages", all);
            headers.put("Authorization", "Bearer " + cfg.apiKey);
        }

        String resp = post(url, body, headers);
        JsonObject r = JsonParser.parseString(resp).getAsJsonObject();
        if (anthropic) {
            return r.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
        }
        return r.getAsJsonArray("choices").get(0).getAsJsonObject()
            .getAsJsonObject("message").get("content").getAsString();
    }

    private static String post(String url, JsonObject body, Map<String, String> headers) throws Exception {
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(15000);
        c.setReadTimeout(90000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        for (Map.Entry<String, String> h : headers.entrySet()) c.setRequestProperty(h.getKey(), h.getValue());
        try (OutputStream os = c.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String resp = is == null ? "" : new String(is.readAllBytes(), StandardCharsets.UTF_8);
        if (code >= 400) throw new RuntimeException("API error " + code + ": " + shorten(resp));
        return resp;
    }

    private static String shorten(String s) {
        if (s == null) return "";
        s = s.replace('\n', ' ');
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }
}
