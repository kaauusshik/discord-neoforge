package com.example.discordlink;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Discord slash commands. Game state is read on the server thread. */
public final class SlashCommands {
    public static final Map<String, String> DEFINITIONS = new LinkedHashMap<>();

    static {
        DEFINITIONS.put("players", "Show who is online right now");
        DEFINITIONS.put("status", "Show server TPS, memory, uptime and player count");
    }

    private SlashCommands() {}

    public static CompletableFuture<JsonObject> handle(String command) {
        MinecraftServer server = DiscordLink.server();
        if (server == null) return CompletableFuture.completedFuture(text("The server is not ready yet."));
        return switch (command) {
            case "players" -> CompletableFuture.supplyAsync(() -> players(server), server);
            case "status" -> CompletableFuture.supplyAsync(() -> status(server), server);
            default -> CompletableFuture.completedFuture(text("Unknown command."));
        };
    }

    private static JsonObject players(MinecraftServer server) {
        List<ServerPlayer> list = server.getPlayerList().getPlayers();
        int max = server.getPlayerList().getMaxPlayers();

        StringBuilder sb = new StringBuilder();
        for (ServerPlayer p : list) {
            sb.append("• **").append(DiscordBot.escape(p.getGameProfile().getName())).append("**")
              .append(" — ").append(p.connection.latency()).append(" ms\n");
        }
        if (list.isEmpty()) sb.append("Nobody is online right now.");

        JsonObject embed = new JsonObject();
        embed.addProperty("title", "Players online (" + list.size() + "/" + max + ")");
        embed.addProperty("description", sb.toString());
        embed.addProperty("color", list.isEmpty() ? 0x99AAB5 : 0x57F287);
        return embeds(embed);
    }

    private static JsonObject status(MinecraftServer server) {
        double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
        double tps = Math.min(20.0, 1000.0 / Math.max(mspt, 0.001));
        Runtime rt = Runtime.getRuntime();
        long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
        long maxMb = rt.maxMemory() / (1024 * 1024);

        JsonArray fields = new JsonArray();
        fields.add(field("TPS", String.format(Locale.ROOT, "%.1f", tps), true));
        fields.add(field("MSPT", String.format(Locale.ROOT, "%.1f ms", mspt), true));
        fields.add(field("Players", server.getPlayerList().getPlayerCount() + "/" + server.getPlayerList().getMaxPlayers(), true));
        fields.add(field("Memory", usedMb + " / " + maxMb + " MB", true));
        fields.add(field("Uptime", uptime(), true));
        fields.add(field("Version", server.getServerVersion(), true));

        JsonObject embed = new JsonObject();
        embed.addProperty("title", "Server status");
        embed.addProperty("color", tps >= 19 ? 0x57F287 : tps >= 15 ? 0xFEE75C : 0xED4245);
        embed.add("fields", fields);
        return embeds(embed);
    }

    private static String uptime() {
        Duration d = Duration.ofMillis(System.currentTimeMillis() - DiscordLink.startedAtMillis());
        long days = d.toDays();
        return (days > 0 ? days + "d " : "") + d.toHoursPart() + "h " + d.toMinutesPart() + "m";
    }

    private static JsonObject field(String name, String value, boolean inline) {
        JsonObject f = new JsonObject();
        f.addProperty("name", name);
        f.addProperty("value", value);
        f.addProperty("inline", inline);
        return f;
    }

    private static JsonObject embeds(JsonObject embed) {
        JsonArray arr = new JsonArray();
        arr.add(embed);
        JsonObject data = new JsonObject();
        data.add("embeds", arr);
        return data;
    }

    private static JsonObject text(String content) {
        JsonObject data = new JsonObject();
        data.addProperty("content", content);
        data.addProperty("flags", 64); // only visible to the caller
        return data;
    }
}
