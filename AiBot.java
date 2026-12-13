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
            if (skin.equals(cfg.botSkin)) return;
            cfg.botSkin = skin;
            saveConfig();
            if (PENDING.containsKey(p.getUuid())) return;   // join ke baad bot abhi spawn hoga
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
            // API key nahi hai -> offline mode (bina internet/AI ke)
            Reply r = offline(prompt);
            runCommands(server, player, r.say(), r.cmds());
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

    // ---------- Offline mode (API key ke bina) ----------

    private record Reply(String say, List<String> cmds) { }

    private static final Set<String> STOP = new HashSet<>(List.of(
        "give", "me", "mujhe", "mere", "mereko", "ko", "ek", "a", "an", "the", "de", "do", "dedo", "dena", "dijiye",
        "diye", "chahiye", "chahie", "please", "pls", "plz", "bot", "hai", "ki", "ka", "ke", "aur", "and", "some",
        "kuch", "i", "want", "need", "can", "you", "could", "tum", "tu", "kar", "karo", "kro", "to", "of", "get",
        "spawn", "summon", "bula", "bulao", "laao", "lao", "for", "my", "mera", "meri", "apna", "apni", "bhi", "na",
        "yaar", "bro", "bhai", "\u0926\u094b", "\u0926\u0947", "\u091a\u093e\u0939\u093f\u090f"));

    private static final Map<String, String> ALIAS = new HashMap<>();
    static {
        ALIAS.put("sword", "diamond_sword");   ALIAS.put("talwar", "diamond_sword");
        ALIAS.put("pickaxe", "diamond_pickaxe"); ALIAS.put("axe", "diamond_axe");
        ALIAS.put("kulhadi", "diamond_axe");   ALIAS.put("shovel", "diamond_shovel");
        ALIAS.put("food", "cooked_beef");      ALIAS.put("khana", "cooked_beef");
        ALIAS.put("wood", "oak_log");          ALIAS.put("lakdi", "oak_log");
        ALIAS.put("pathar", "cobblestone");    ALIAS.put("sona", "gold_ingot");
        ALIAS.put("gold", "gold_ingot");       ALIAS.put("loha", "iron_ingot");
        ALIAS.put("iron", "iron_ingot");       ALIAS.put("hira", "diamond");
        ALIAS.put("heera", "diamond");         ALIAS.put("gold_apple", "golden_apple");
        ALIAS.put("tir", "arrow");             ALIAS.put("bed", "red_bed");
        ALIAS.put("pani", "water_bucket");     ALIAS.put("water", "water_bucket");
        ALIAS.put("lava", "lava_bucket");      ALIAS.put("pearl", "ender_pearl");
        ALIAS.put("mashal", "torch");          ALIAS.put("table", "crafting_table");
        ALIAS.put("firework", "firework_rocket");
    }

    private static boolean anyOf(Set<String> w, String... keys) {
        for (String k : keys) if (w.contains(k)) return true;
        return false;
    }

    private static String candidate(String lower) {
        StringBuilder sb = new StringBuilder();
        for (String t : lower.split("[^\\p{L}\\p{M}\\p{N}_]+")) {
            if (t.isEmpty() || STOP.contains(t) || t.chars().allMatch(Character::isDigit)) continue;
            if (sb.length() > 0) sb.append('_');
            sb.append(t);
        }
        return sb.toString();
    }

    private static int number(String lower, int def, int max) {
        for (String t : lower.split("[^\\p{N}]+")) {
            if (!t.isEmpty() && t.length() < 6 && t.chars().allMatch(Character::isDigit)) {
                return Math.max(1, Math.min(max, Integer.parseInt(t)));
            }
        }
        return def;
    }

    private static String material(String lower, String def) {
        if (lower.contains("diamond") || lower.contains("heera")) return "minecraft:diamond_block";
        if (lower.contains("gold") || lower.contains("sona")) return "minecraft:gold_block";
        if (lower.contains("glass") || lower.contains("kaanch")) return "minecraft:glass";
        if (lower.contains("brick")) return "minecraft:bricks";
        if (lower.contains("obsidian")) return "minecraft:obsidian";
        if (lower.contains("iron") || lower.contains("loha")) return "minecraft:iron_block";
        if (lower.contains("wood") || lower.contains("lakdi")) return "minecraft:oak_planks";
        if (lower.contains("stone") || lower.contains("pathar")) return "minecraft:stone_bricks";
        return def;
    }

    private static List<String> buildCommands(String kind, String lower) {
        List<String> c = new ArrayList<>();
        switch (kind) {
            case "house" -> {
                String m = material(lower, "minecraft:oak_planks");
                c.add("fill ~-3 ~-1 ~4 ~3 ~3 ~10 " + m + " hollow");
                c.add("fill ~ ~ ~4 ~ ~1 ~4 minecraft:air");
                c.add("setblock ~-3 ~1 ~7 minecraft:glass");
                c.add("setblock ~3 ~1 ~7 minecraft:glass");
                c.add("setblock ~ ~ ~9 minecraft:torch");
            }
            case "castle" -> {
                String m = material(lower, "minecraft:stone_bricks");
                c.add("fill ~-10 ~-1 ~5 ~10 ~7 ~25 " + m + " hollow");
                c.add("fill ~-9 ~7 ~6 ~9 ~7 ~24 minecraft:air");
                c.add("fill ~-12 ~-1 ~3 ~-8 ~11 ~7 " + m + " hollow");
                c.add("fill ~8 ~-1 ~3 ~12 ~11 ~7 " + m + " hollow");
                c.add("fill ~-12 ~-1 ~23 ~-8 ~11 ~27 " + m + " hollow");
                c.add("fill ~8 ~-1 ~23 ~12 ~11 ~27 " + m + " hollow");
                c.add("fill ~-1 ~ ~5 ~1 ~3 ~5 minecraft:air");
            }
            case "tower" -> {
                String m = material(lower, "minecraft:stone_bricks");
                c.add("fill ~-2 ~-1 ~4 ~2 ~19 ~8 " + m + " hollow");
                c.add("fill ~ ~ ~5 ~ ~18 ~5 minecraft:ladder[facing=south]");
                c.add("fill ~ ~ ~8 ~ ~1 ~8 minecraft:air");
            }
            default -> {
                String m = material(lower, "minecraft:smooth_stone");
                c.add("fill ~-10 ~-1 ~-10 ~10 ~-1 ~10 " + m);
            }
        }
        return c;
    }

    private static Reply offline(String raw) {
        String lower = raw.toLowerCase(Locale.ROOT).trim();
        Set<String> w = new HashSet<>();
        for (String t : lower.split("[^\\p{L}\\p{M}\\p{N}_]+")) if (!t.isEmpty()) w.add(t);
        List<String> cmds = new ArrayList<>();
        List<String> say = new ArrayList<>();

        boolean question = anyOf(w, "what", "kya", "kaise", "how", "why", "kyu", "kyun", "kaun", "who", "when",
            "kab", "where", "kahan", "kaha", "\u0915\u094d\u092f\u093e", "\u0915\u0948\u0938\u0947", "\u0915\u094c\u0928");
        boolean mobs = anyOf(w, "mob", "mobs", "monster", "monsters", "zombie", "zombies", "creeper", "creepers",
            "skeleton", "skeletons", "spider", "spiders");

        // Time
        if (anyOf(w, "day", "din", "subah", "morning", "\u0926\u093f\u0928", "\u0938\u0941\u092c\u0939")) {
            cmds.add("time set day"); say.add("din kar diya");
        } else if (anyOf(w, "night", "raat", "midnight", "\u0930\u093e\u0924")) {
            cmds.add("time set night"); say.add("raat kar di");
        } else if (anyOf(w, "noon", "dopahar", "\u0926\u094b\u092a\u0939\u0930")) {
            cmds.add("time set noon"); say.add("dopahar kar di");
        }

        // Weather
        boolean stopWord = anyOf(w, "band", "stop", "nahi", "no", "hatao", "khatam", "\u092c\u0902\u0926");
        if (anyOf(w, "thunder", "storm", "toofan", "bijli", "\u0924\u0942\u092b\u093e\u0928", "\u092c\u093f\u091c\u0932\u0940")) {
            cmds.add("weather thunder"); say.add("toofan laa diya");
        } else if (anyOf(w, "rain", "barish", "baarish", "barsaat", "\u092c\u093e\u0930\u093f\u0936", "\u092c\u0930\u0938\u093e\u0924")) {
            if (stopWord) { cmds.add("weather clear"); say.add("barish band kar di"); }
            else { cmds.add("weather rain"); say.add("barish shuru kar di"); }
        } else if (!mobs && anyOf(w, "clear", "sunny", "dhoop", "saaf", "\u0927\u0942\u092a")) {
            cmds.add("weather clear"); say.add("mausam saaf kar diya");
        }

        // Gamemode
        if (anyOf(w, "creative", "\u0915\u094d\u0930\u093f\u090f\u091f\u093f\u0935")) {
            cmds.add("gamemode creative @s"); say.add("creative mode on");
        } else if (anyOf(w, "survival", "\u0938\u0930\u0935\u093e\u0907\u0935\u0932")) {
            cmds.add("gamemode survival @s"); say.add("survival mode on");
        } else if (anyOf(w, "adventure")) {
            cmds.add("gamemode adventure @s"); say.add("adventure mode on");
        } else if (anyOf(w, "spectator")) {
            cmds.add("gamemode spectator @s"); say.add("spectator mode on");
        }

        // Heal
        if (anyOf(w, "heal", "health", "jaan", "hp", "bhook", "bhookh", "hunger")) {
            cmds.add("effect give @s minecraft:instant_health 1 10 true");
            cmds.add("effect give @s minecraft:saturation 5 10 true");
            say.add("health aur bhook full kar di");
        }

        // Mobs hatao
        if (mobs && anyOf(w, "kill", "maar", "mar", "hatao", "clear", "remove", "khatam")) {
            for (String t : new String[]{"zombie", "skeleton", "creeper", "spider"}) {
                cmds.add("execute as @e[type=minecraft:" + t + ",distance=..40] run kill @s");
            }
            say.add("aaspaas ke monsters hata diye");
        }

        // Build
        boolean buildWord = anyOf(w, "build", "banao", "bana", "banado", "bnao", "bna", "make", "create",
            "\u092c\u0928\u093e\u0913", "\u092c\u0928\u093e");
        String kind = null;
        if (anyOf(w, "castle", "kila", "qila", "fort", "mahal", "\u0915\u093f\u0932\u093e", "\u092e\u0939\u0932")) kind = "castle";
        else if (anyOf(w, "tower", "minar", "\u092e\u0940\u0928\u093e\u0930")) kind = "tower";
        else if (anyOf(w, "house", "ghar", "home", "makaan", "makan", "hut", "\u0918\u0930", "\u092e\u0915\u093e\u0928")) kind = "house";
        else if (anyOf(w, "platform", "floor", "farsh", "\u092b\u0930\u094d\u0936")) kind = "platform";
        if (buildWord && kind != null) {
            cmds.addAll(buildCommands(kind, lower));
            say.add(kind + " bana diya (south/+Z taraf, tumse thoda aage)");
        } else if (anyOf(w, "spawn", "summon", "bula", "bulao", "laao", "lao", "\u092c\u0941\u0932\u093e", "\u092c\u0941\u0932\u093e\u0913")) {
            String id = candidate(lower);
            if (id.matches("[a-z0-9_]+")) {
                int n = number(lower, 1, 20);
                for (int i = 0; i < n; i++) cmds.add("summon minecraft:" + id + " ~ ~ ~2");
                say.add(n + " " + id.replace('_', ' ') + " bula liya");
            } else {
                say.add("Mob ka naam English me likho, jaise 'spawn 3 pig'.");
            }
        } else if (cmds.isEmpty() && !question
            && anyOf(w, "give", "de", "do", "dedo", "dena", "chahiye", "chahie", "dijiye", "get",
                "\u0926\u094b", "\u0926\u0947", "\u091a\u093e\u0939\u093f\u090f")) {
            String cand = candidate(lower);
            int n = number(lower, 1, 64);
            if (cand.isEmpty()) {
                say.add("Kya dun? Jaise: 'give 64 diamond'");
            } else if (cand.equals("armor") || cand.equals("armour") || cand.equals("kavach")) {
                for (String p : new String[]{"helmet", "chestplate", "leggings", "boots"}) {
                    cmds.add("give @s minecraft:diamond_" + p);
                }
                say.add("diamond armor ka poora set de diya");
            } else {
                String id = ALIAS.getOrDefault(cand, cand);
                if (id.matches("[a-z0-9_]+")) {
                    cmds.add("give @s minecraft:" + id + " " + n);
                    say.add(n + " " + id.replace('_', ' ') + " de diya");
                } else {
                    say.add("Item ka naam English me likho, jaise 'give 64 diamond'.");
                }
            }
        }

        if (!say.isEmpty() || !cmds.isEmpty()) {
            return new Reply(String.join(", ", say) + "!", cmds);
        }

        // Baatcheet
        if (anyOf(w, "help", "madad", "commands", "\u092e\u0926\u0926")) {
            return new Reply("Offline mode me ye kar sakta hoon: ghar/castle/tower/platform banana, item dena "
                + "('give 64 diamond'), time/weather/gamemode badalna, mobs bulana ('spawn 3 pig') ya hatana, "
                + "health full karna. Har sawal ka jawab dene ke liye AI model (API key) chahiye.", cmds);
        }
        if (lower.contains("kaun ho") || lower.contains("tum kaun") || lower.contains("who are you")
            || lower.contains("tera naam") || lower.contains("your name") || lower.contains("aap kaun")) {
            return new Reply("Main " + cfg.botName + " hoon, tumhara Minecraft helper. 'bot help' likho.", cmds);
        }
        if (anyOf(w, "thanks", "thank", "thanku", "shukriya", "dhanyavad", "\u0927\u0928\u094d\u092f\u0935\u093e\u0926", "\u0936\u0941\u0915\u094d\u0930\u093f\u092f\u093e")) {
            return new Reply("Koi baat nahi!", cmds);
        }
        if (anyOf(w, "hi", "hii", "hello", "hlo", "hey", "hola", "namaste", "salaam", "\u0928\u092e\u0938\u094d\u0924\u0947")) {
            return new Reply("Namaste! Main " + cfg.botName + " hoon. Kya banau ya du? 'bot help' likho.", cmds);
        }
        return new Reply("Ye mujhe samajh nahi aaya. Offline mode me main sirf game ke kaam kar sakta hoon "
            + "(ghar banana, item dena, time/weather). 'bot help' likho. Har sawal ka jawab AI model se aata hai.", cmds);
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
