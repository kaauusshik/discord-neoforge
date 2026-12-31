package com.example.discordlink;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal Discord client: gateway (WebSocket) for events, REST for sending.
 * Uses only the JDK + Gson, so nothing needs to be shaded into the mod.
 */
public class DiscordBot {
    /** color is an RGB int of the author's highest colored role, or -1 if none. */
    /** An attachment or sticker. url may be null (e.g. animated Lottie stickers can't be linked). */
    public record Media(String label, String url, String previewUrl) {}

    /** followUp = true when this only carries previews that Discord attached to an earlier message. */
    public record IncomingMessage(String author, String content, int color, String roleName, List<Media> media, boolean followUp) {}

    private record Forwarded(String author, int color, String roleName, AtomicBoolean previewed) {}

    private record Role(String name, int color, int position) {}

    private static final Logger LOG = DiscordLink.LOGGER;
    private static final String GATEWAY = "wss://gateway.discord.gg/?v=10&encoding=json";
    private static final String API = "https://discord.com/api/v10";
    // GUILDS | GUILD_MESSAGES | MESSAGE_CONTENT (privileged: enable it in the Developer Portal)
    private static final int INTENTS = (1 << 0) | (1 << 9) | (1 << 15);

    private static final Pattern USER_MENTION = Pattern.compile("<@!?(\\d+)>");
    private static final Pattern ROLE_MENTION = Pattern.compile("<@&(\\d+)>");
    private static final Pattern CHANNEL_MENTION = Pattern.compile("<#\\d+>");
    private static final Pattern CUSTOM_EMOJI = Pattern.compile("<a?:(\\w+):\\d+>");

    private final String token;
    private final String channelId;
    private final String webhookUrl;
    private final Consumer<IncomingMessage> onMessage;
    private final Map<String, String> slashCommands;
    private final Function<String, CompletableFuture<JsonObject>> slashHandler;

    private final HttpClient http = HttpClient.newHttpClient();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(daemon("discordlink-gateway"));
    private final ExecutorService sender = Executors.newSingleThreadExecutor(daemon("discordlink-sender"));
    private final ExecutorService misc = Executors.newCachedThreadPool(daemon("discordlink-misc"));

    private final Map<String, Map<String, Role>> guildRoles = new ConcurrentHashMap<>();
    private final AtomicBoolean commandsRegistered = new AtomicBoolean();
    /** Recently forwarded messages, so link previews that Discord adds a moment later can be matched up. */
    private final Map<String, Forwarded> forwarded = Collections.synchronizedMap(new LinkedHashMap<String, Forwarded>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Forwarded> eldest) {
            return size() > 200;
        }
    });

    private volatile WebSocket socket;
    private volatile boolean running;
    private volatile boolean ready;
    private volatile boolean ackReceived = true;
    private volatile int sequence = -1;
    private volatile String sessionId;
    private volatile String resumeUrl;
    private volatile ScheduledFuture<?> heartbeat;

    public DiscordBot(String token, String channelId, String webhookUrl,
                      Consumer<IncomingMessage> onMessage,
                      Map<String, String> slashCommands,
                      Function<String, CompletableFuture<JsonObject>> slashHandler) {
        this.token = token;
        this.channelId = channelId;
        this.webhookUrl = webhookUrl == null ? "" : webhookUrl;
        this.onMessage = onMessage;
        this.slashCommands = slashCommands;
        this.slashHandler = slashHandler;
    }

    private static ThreadFactory daemon(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    public boolean isReady() { return ready; }
    public boolean hasWebhook() { return !webhookUrl.isBlank(); }

    // ------------------------------------------------------------------ lifecycle

    public void start() {
        running = true;
        connect();
    }

    public void stop() {
        running = false;
        ready = false;
        cancelHeartbeat();
        WebSocket ws = socket;
        socket = null;
        if (ws != null) ws.sendClose(1000, "shutdown");
        scheduler.shutdownNow();
        sender.shutdown();
        misc.shutdown();
    }

    /** Drops the current connection and starts a fresh session. */
    public void reconnect() {
        sessionId = null;
        sequence = -1;
        resumeUrl = null;
        WebSocket ws = socket;
        if (ws != null) forceClose(ws, -1);
        else scheduleReconnect(0);
    }

    private void connect() {
        if (!running) return;
        String url = resumeUrl != null ? resumeUrl + "/?v=10&encoding=json" : GATEWAY;
        http.newWebSocketBuilder()
                .buildAsync(URI.create(url), new Listener())
                .whenComplete((ws, err) -> {
                    if (err != null) {
                        LOG.warn("Discord gateway connection failed: {}", err.toString());
                        scheduleReconnect(10);
                    }
                });
    }

    private void scheduleReconnect(int delaySeconds) {
        if (!running) return;
        try {
            scheduler.schedule(this::connect, delaySeconds, TimeUnit.SECONDS);
        } catch (RejectedExecutionException ignored) {}
    }

    private synchronized void handleClose(WebSocket ws, int code, String reason) {
        if (ws != socket) return; // stale socket
        socket = null;
        ready = false;
        cancelHeartbeat();
        if (code == 4004 || code == 4010 || code == 4011 || code == 4012 || code == 4013 || code == 4014) {
            running = false;
            LOG.error("Discord closed the connection with fatal code {} ({}). Check your bot token and that the " +
                    "Message Content intent is enabled. Not reconnecting.", code, reason);
            return;
        }
        LOG.info("Discord gateway closed ({} {}), reconnecting...", code, reason);
        scheduleReconnect(5);
    }

    private void forceClose(WebSocket ws, int code) {
        try { ws.abort(); } catch (Exception ignored) {}
        handleClose(ws, code, "forced");
    }

    // ------------------------------------------------------------------ gateway

    private final class Listener implements WebSocket.Listener {
        private final StringBuilder buffer = new StringBuilder();

        @Override
        public void onOpen(WebSocket ws) {
            socket = ws;
            ws.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                String msg = buffer.toString();
                buffer.setLength(0);
                try {
                    handle(ws, JsonParser.parseString(msg).getAsJsonObject());
                } catch (Exception e) {
                    LOG.warn("Error handling Discord gateway payload", e);
                }
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            handleClose(ws, statusCode, reason);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            LOG.warn("Discord gateway error: {}", error.toString());
            handleClose(ws, -1, "error");
        }
    }

    private void handle(WebSocket ws, JsonObject p) {
        JsonElement s = p.get("s");
        if (s != null && !s.isJsonNull()) sequence = s.getAsInt();

        switch (p.get("op").getAsInt()) {
            case 10 -> { // Hello
                long interval = p.getAsJsonObject("d").get("heartbeat_interval").getAsLong();
                startHeartbeat(ws, interval);
                if (sessionId != null && sequence >= 0) resume(ws); else identify(ws);
            }
            case 11 -> ackReceived = true;
            case 1 -> sendHeartbeat(ws);
            case 7 -> forceClose(ws, 4000); // server asked us to reconnect
            case 9 -> { // Invalid session
                if (!p.get("d").getAsBoolean()) {
                    sessionId = null;
                    sequence = -1;
                    resumeUrl = null;
                }
                forceClose(ws, 4000);
            }
            case 0 -> dispatch(p.get("t").getAsString(), p.getAsJsonObject("d"));
            default -> {}
        }
    }

    private void dispatch(String type, JsonObject d) {
        switch (type) {
            case "READY" -> {
                sessionId = d.get("session_id").getAsString();
                resumeUrl = d.get("resume_gateway_url").getAsString();
                ready = true;
                LOG.info("Discord bot connected as {}", d.getAsJsonObject("user").get("username").getAsString());
                registerSlashCommands(d.getAsJsonObject("application").get("id").getAsString());
            }
            case "RESUMED" -> ready = true;
            case "GUILD_CREATE" -> {
                Map<String, Role> roles = new ConcurrentHashMap<>();
                if (d.has("roles")) for (JsonElement e : d.getAsJsonArray("roles")) putRole(roles, e.getAsJsonObject());
                guildRoles.put(d.get("id").getAsString(), roles);
            }
            case "GUILD_ROLE_CREATE", "GUILD_ROLE_UPDATE" ->
                    putRole(guildRoles.computeIfAbsent(d.get("guild_id").getAsString(), k -> new ConcurrentHashMap<>()),
                            d.getAsJsonObject("role"));
            case "GUILD_ROLE_DELETE" -> {
                Map<String, Role> roles = guildRoles.get(d.get("guild_id").getAsString());
                if (roles != null) roles.remove(d.get("role_id").getAsString());
            }
            case "MESSAGE_CREATE" -> onMessageCreate(d);
            case "MESSAGE_UPDATE" -> onMessageUpdate(d);
            case "INTERACTION_CREATE" -> onInteraction(d);
            default -> {}
        }
    }

    private static void putRole(Map<String, Role> map, JsonObject o) {
        String name = str(o, "name");
        map.put(o.get("id").getAsString(), new Role(name == null ? "role" : name,
                o.get("color").getAsInt(), o.get("position").getAsInt()));
    }

    // ------------------------------------------------------------------ incoming chat

    private void onMessageCreate(JsonObject d) {
        if (!channelId.equals(str(d, "channel_id"))) return;
        if (d.has("webhook_id")) return; // includes our own webhook posts -> no echo loop
        JsonObject author = d.getAsJsonObject("author");
        if (author == null) return;
        if (author.has("bot") && author.get("bot").getAsBoolean()) return;

        JsonObject member = d.has("member") && d.get("member").isJsonObject() ? d.getAsJsonObject("member") : null;
        String name = member != null ? str(member, "nick") : null;
        if (name == null) name = str(author, "global_name");
        if (name == null) name = str(author, "username");
        if (name == null) name = "Unknown";

        // highest-positioned role that has a color (this is how Discord picks the name color)
        int color = -1;
        String roleName = null;
        String guildId = str(d, "guild_id");
        if (guildId != null && member != null && member.has("roles")) {
            Map<String, Role> roles = guildRoles.get(guildId);
            if (roles != null) {
                Role best = null;
                for (JsonElement r : member.getAsJsonArray("roles")) {
                    Role role = roles.get(r.getAsString());
                    if (role != null && role.color() != 0 && (best == null || role.position() > best.position())) best = role;
                }
                if (best != null) {
                    color = best.color();
                    roleName = best.name();
                }
            }
        }

        String raw = str(d, "content");
        String text = resolveMentions(raw == null ? "" : raw, d, guildId).trim();

        List<Media> media = new ArrayList<>();
        if (d.has("attachments")) {
            for (JsonElement e : d.getAsJsonArray("attachments")) {
                if (media.size() >= 5) break;
                JsonObject a = e.getAsJsonObject();
                String url = str(a, "url");
                if (url == null) continue;
                String file = str(a, "filename");
                String type = str(a, "content_type");
                String lower = file == null ? "" : file.toLowerCase(Locale.ROOT);
                String label;
                if ("image/gif".equals(type) || lower.endsWith(".gif")) label = "GIF";
                else if (type != null && type.startsWith("image/")) label = "Image";
                else if (type != null && type.startsWith("video/")) label = "Video";
                else if (type != null && type.startsWith("audio/")) label = "Audio";
                else label = "File" + (file == null ? "" : ": " + file);
                media.add(new Media(label, url, ("GIF".equals(label) || "Image".equals(label)) ? url : null));
            }
        }
        if (d.has("sticker_items")) {
            for (JsonElement e : d.getAsJsonArray("sticker_items")) {
                JsonObject st = e.getAsJsonObject();
                String stickerName = str(st, "name");
                String id = str(st, "id");
                int format = st.has("format_type") ? st.get("format_type").getAsInt() : 1;
                String url = null;
                if (id != null) {
                    if (format == 1 || format == 2) url = "https://media.discordapp.net/stickers/" + id + ".png"; // PNG / APNG
                    else if (format == 4) url = "https://media.discordapp.net/stickers/" + id + ".gif";           // GIF
                    // format 3 = Lottie (JSON animation): no viewable image, show the name only
                }
                media.add(new Media("Sticker: " + (stickerName == null ? "sticker" : stickerName), url, url));
            }
        }
        List<Media> embeds = embedMedia(d);
        for (Media em : embeds) if (media.size() < 5) media.add(em);
        if (text.isEmpty() && media.isEmpty()) return;
        String msgId = str(d, "id");
        if (msgId != null) forwarded.put(msgId, new Forwarded(name, color, roleName, new AtomicBoolean(!embeds.isEmpty())));
        onMessage.accept(new IncomingMessage(name, text, color, roleName, media, false));
    }

    /** Discord unfurls links (Tenor/Giphy/image URLs) a moment AFTER the message is created. */
    private void onMessageUpdate(JsonObject d) {
        String id = str(d, "id");
        if (id == null || !channelId.equals(str(d, "channel_id"))) return;
        Forwarded f = forwarded.get(id);
        if (f == null) return;
        List<Media> media = embedMedia(d);
        if (media.isEmpty() || !f.previewed().compareAndSet(false, true)) return;
        onMessage.accept(new IncomingMessage(f.author(), "", f.color(), f.roleName(), media, true));
    }

    /** Image/GIF embeds. previewUrl prefers Discord's proxy URL, which is what the server is allowed to fetch. */
    private static List<Media> embedMedia(JsonObject d) {
        List<Media> out = new ArrayList<>();
        if (!d.has("embeds") || !d.get("embeds").isJsonArray()) return out;
        for (JsonElement e : d.getAsJsonArray("embeds")) {
            if (out.size() >= 3 || !e.isJsonObject()) continue;
            JsonObject em = e.getAsJsonObject();
            String type = str(em, "type");
            if (!"image".equals(type) && !"gifv".equals(type)) continue;
            String src = imageOf(em.get("image"));
            if (src == null) src = imageOf(em.get("thumbnail"));
            if (src == null) continue;
            out.add(new Media("gifv".equals(type) ? "GIF" : "Image", str(em, "url"), src));
        }
        return out;
    }

    private static String imageOf(JsonElement e) {
        if (e == null || !e.isJsonObject()) return null;
        JsonObject o = e.getAsJsonObject();
        String proxy = str(o, "proxy_url");
        return proxy != null ? proxy : str(o, "url");
    }

    /** Turns <@123>, <@&123>, <#123> and <:emoji:123> into readable text. */
    private String resolveMentions(String text, JsonObject d, String guildId) {
        Map<String, String> users = new HashMap<>();
        if (d.has("mentions")) {
            for (JsonElement e : d.getAsJsonArray("mentions")) {
                JsonObject u = e.getAsJsonObject();
                String n = u.has("member") && u.get("member").isJsonObject() ? str(u.getAsJsonObject("member"), "nick") : null;
                if (n == null) n = str(u, "global_name");
                if (n == null) n = str(u, "username");
                users.put(str(u, "id"), n == null ? "user" : n);
            }
        }
        Map<String, Role> roles = guildId == null ? null : guildRoles.get(guildId);

        text = USER_MENTION.matcher(text).replaceAll(m ->
                Matcher.quoteReplacement("@" + users.getOrDefault(m.group(1), "user")));
        text = ROLE_MENTION.matcher(text).replaceAll(m -> {
            Role r = roles == null ? null : roles.get(m.group(1));
            return Matcher.quoteReplacement("@" + (r == null ? "role" : r.name()));
        });
        text = CHANNEL_MENTION.matcher(text).replaceAll("#channel");
        text = CUSTOM_EMOJI.matcher(text).replaceAll(":$1:");
        return text;
    }

    private static String str(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? null : e.getAsString();
    }

    // ------------------------------------------------------------------ slash commands

    private void registerSlashCommands(String appId) {
        if (slashCommands.isEmpty() || !commandsRegistered.compareAndSet(false, true)) return;
        JsonArray arr = new JsonArray();
        slashCommands.forEach((name, desc) -> {
            JsonObject c = new JsonObject();
            c.addProperty("type", 1);
            c.addProperty("name", name);
            c.addProperty("description", desc);
            arr.add(c);
        });
        misc.execute(() -> {
            HttpResponse<String> res = call("PUT", API + "/applications/" + appId + "/commands", arr.toString(), true);
            if (res != null && res.statusCode() < 300) {
                LOG.info("Registered Discord slash commands: {}", slashCommands.keySet());
            } else {
                commandsRegistered.set(false);
                LOG.warn("Could not register slash commands (HTTP {}): {}",
                        res == null ? "?" : res.statusCode(), res == null ? "" : res.body());
            }
        });
    }

    private void onInteraction(JsonObject d) {
        if (slashHandler == null || d.get("type").getAsInt() != 2) return; // 2 = application command
        String name = str(d.getAsJsonObject("data"), "name");
        if (name == null || !slashCommands.containsKey(name)) return;
        String url = API + "/interactions/" + d.get("id").getAsString() + "/" + d.get("token").getAsString() + "/callback";

        slashHandler.apply(name)
                .orTimeout(2500, TimeUnit.MILLISECONDS) // Discord requires an answer within 3s
                .whenCompleteAsync((data, err) -> {
                    if (err != null || data == null) {
                        data = new JsonObject();
                        data.addProperty("content", "Sorry, that took too long. Try again in a moment.");
                        data.addProperty("flags", 64); // ephemeral
                    }
                    JsonObject mentions = new JsonObject();
                    mentions.add("parse", new JsonArray());
                    data.add("allowed_mentions", mentions);
                    JsonObject body = new JsonObject();
                    body.addProperty("type", 4); // CHANNEL_MESSAGE_WITH_SOURCE
                    body.add("data", data);
                    HttpResponse<String> res = call("POST", url, body.toString(), false);
                    if (res != null && res.statusCode() >= 300) {
                        LOG.warn("Interaction response failed (HTTP {}): {}", res.statusCode(), res.body());
                    }
                }, misc);
    }

    // ------------------------------------------------------------------ gateway plumbing

    private void identify(WebSocket ws) {
        JsonObject props = new JsonObject();
        props.addProperty("os", "linux");
        props.addProperty("browser", "discordlink");
        props.addProperty("device", "discordlink");
        JsonObject d = new JsonObject();
        d.addProperty("token", token);
        d.addProperty("intents", INTENTS);
        d.add("properties", props);
        sendOp(ws, 2, d);
    }

    private void resume(WebSocket ws) {
        JsonObject d = new JsonObject();
        d.addProperty("token", token);
        d.addProperty("session_id", sessionId);
        d.addProperty("seq", sequence);
        sendOp(ws, 6, d);
    }

    private void sendOp(WebSocket ws, int op, JsonElement d) {
        JsonObject o = new JsonObject();
        o.addProperty("op", op);
        o.add("d", d);
        ws.sendText(o.toString(), true);
    }

    private void startHeartbeat(WebSocket ws, long intervalMs) {
        cancelHeartbeat();
        ackReceived = true;
        long jitter = (long) (intervalMs * ThreadLocalRandom.current().nextDouble());
        heartbeat = scheduler.scheduleAtFixedRate(() -> {
            if (!ackReceived) { // zombie connection
                forceClose(ws, 4000);
                return;
            }
            ackReceived = false;
            sendHeartbeat(ws);
        }, jitter, intervalMs, TimeUnit.MILLISECONDS);
    }

    private void sendHeartbeat(WebSocket ws) {
        JsonObject o = new JsonObject();
        o.addProperty("op", 1);
        if (sequence >= 0) o.addProperty("d", sequence); else o.add("d", JsonNull.INSTANCE);
        ws.sendText(o.toString(), true);
    }

    private void cancelHeartbeat() {
        ScheduledFuture<?> h = heartbeat;
        if (h != null) h.cancel(false);
        heartbeat = null;
    }

    // ------------------------------------------------------------------ REST

    private static JsonObject noMentions(JsonObject body) {
        JsonObject mentions = new JsonObject();
        mentions.add("parse", new JsonArray()); // never ping anyone from in-game text
        body.add("allowed_mentions", mentions);
        return body;
    }

    private static String truncate(String s, int max) {
        return s.length() > max ? s.substring(0, max - 3) + "..." : s;
    }

    /** Queues a plain bot message to the bridged channel. Messages are sent in order. */
    public CompletableFuture<Void> send(String content) {
        if (content == null || content.isBlank()) return CompletableFuture.completedFuture(null);
        JsonObject body = new JsonObject();
        body.addProperty("content", truncate(content, 2000));
        noMentions(body);
        return queue(API + "/channels/" + channelId + "/messages", body.toString(), true);
    }

    /** Posts through the webhook as the given player (name + skin avatar). Requires hasWebhook(). */
    public CompletableFuture<Void> sendAsPlayer(String username, String avatarUrl, String content) {
        if (!hasWebhook() || content == null || content.isBlank()) return CompletableFuture.completedFuture(null);
        // Discord rejects webhook names containing these words
        String safeName = username.replaceAll("(?i)discord", "D1scord").replaceAll("(?i)clyde", "Cl_yde");
        JsonObject body = new JsonObject();
        body.addProperty("content", truncate(content, 2000));
        body.addProperty("username", truncate(safeName, 80));
        body.addProperty("avatar_url", avatarUrl);
        noMentions(body);
        return queue(webhookUrl, body.toString(), false);
    }

    private CompletableFuture<Void> queue(String url, String json, boolean auth) {
        try {
            return CompletableFuture.runAsync(() -> {
                HttpResponse<String> res = call("POST", url, json, auth);
                if (res != null && res.statusCode() >= 300) {
                    LOG.warn("Discord returned HTTP {} when sending a message: {}", res.statusCode(), res.body());
                }
            }, sender);
        } catch (RejectedExecutionException e) {
            return CompletableFuture.completedFuture(null);
        }
    }

    /** One REST call with automatic 429 retry. Never logs the URL (webhook URLs are secrets). */
    private HttpResponse<String> call(String method, String url, String json, boolean auth) {
        for (int attempt = 0; attempt < 4; attempt++) {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .header("User-Agent", "DiscordBot (discordlink, 1.1)")
                        .method(method, HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
                if (auth) b.header("Authorization", "Bot " + token);
                HttpResponse<String> res = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() == 429) {
                    double wait = 1.0;
                    try { wait = JsonParser.parseString(res.body()).getAsJsonObject().get("retry_after").getAsDouble(); }
                    catch (Exception ignored) {}
                    Thread.sleep((long) (wait * 1000) + 100);
                    continue;
                }
                return res;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception e) {
                LOG.warn("Discord request failed: {}", e.getClass().getSimpleName());
                return null;
            }
        }
        return null;
    }

    /** Escapes Discord markdown so names like "Mr_Cool_" don't turn italic. */
    public static String escape(String s) {
        return s.replaceAll("([\\\\*_~`|>])", "\\\\$1");
    }
}
