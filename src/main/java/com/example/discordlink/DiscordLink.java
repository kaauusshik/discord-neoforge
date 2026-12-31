package com.example.discordlink;

import com.mojang.logging.LogUtils;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.server.MinecraftServer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import org.slf4j.Logger;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Mod(DiscordLink.MOD_ID)
public class DiscordLink {
    public static final String MOD_ID = "discordlink";
    public static final Logger LOGGER = LogUtils.getLogger();

    private static final Pattern WEBHOOK_URL =
            Pattern.compile("^https://(discord|discordapp)\\.com/api(/v\\d+)?/webhooks/\\d+/[\\w-]+$");

    private static volatile DiscordBot bot;
    private static volatile MinecraftServer server;
    private static volatile long startedAt = System.currentTimeMillis();

    public DiscordLink(IEventBus modBus, ModContainer container) {
        container.registerConfig(ModConfig.Type.COMMON, Config.SPEC);
        NeoForge.EVENT_BUS.register(this);
        NeoForge.EVENT_BUS.register(new BridgeEvents());
    }

    /** The active bot, or null if not configured/started. */
    public static DiscordBot bot() { return bot; }
    public static MinecraftServer server() { return server; }
    public static long startedAtMillis() { return startedAt; }

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        server = event.getServer();
        startedAt = System.currentTimeMillis();
        startBot();
        if (Config.SERVER_STATUS.get() && bot != null) bot.send(Config.FMT_START.get());
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        DiscordBot b = bot;
        if (b == null) return;
        try {
            if (Config.SERVER_STATUS.get()) b.send(Config.FMT_STOP.get()).get(4, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
        b.stop();
        bot = null;
        server = null;
    }

    private static void startBot() {
        String token = Config.BOT_TOKEN.get().trim();
        String channel = Config.CHANNEL_ID.get().trim();
        if (token.isEmpty() || channel.isEmpty()) {
            LOGGER.warn("DiscordLink: botToken/channelId not set in config/discordlink-common.toml - bridge disabled.");
            return;
        }

        String webhook = Config.WEBHOOK_URL.get().trim();
        if (!webhook.isEmpty() && !WEBHOOK_URL.matcher(webhook).matches()) {
            LOGGER.warn("DiscordLink: webhookUrl is not a valid Discord webhook URL - ignoring it (using plain bot messages).");
            webhook = "";
        }

        Map<String, String> commands = Config.SLASH_COMMANDS.get() ? SlashCommands.DEFINITIONS : Map.of();
        bot = new DiscordBot(token, channel, webhook, DiscordLink::handleDiscordMessage, commands, SlashCommands::handle);
        bot.start();
    }

    private static final Pattern URL = Pattern.compile("https?://[^\\s<>]+");
    private static final Set<String> GIF_HOSTS = Set.of("tenor.com", "giphy.com", "klipy.com");
    private static final Set<String> IMAGE_EXT = Set.of(".png", ".jpg", ".jpeg", ".webp", ".bmp");

    private static void handleDiscordMessage(DiscordBot.IncomingMessage msg) {
        MinecraftServer s = server;
        if (s == null || !Config.DISCORD_TO_MC.get()) return;
        final String mode = Config.PREVIEW_MODE.get();
        final int cols = Config.PREVIEW_WIDTH.get();
        final int rows = Config.PREVIEW_MAX_ROWS.get();
        final int maxPreviews = Config.MAX_PREVIEWS.get();

        String raw = msg.content().replaceAll("[\\p{Cntrl}&&[^\\n]]", "").replace('\n', ' ');
        final String text = raw.length() > 500 ? raw.substring(0, 497) + "..." : raw;

        // PIXEL mode: download + render the images first, then post ONE message so nothing interleaves
        List<DiscordBot.Media> previewable = new ArrayList<>();
        if (mode.equals("PIXEL")) {
            for (DiscordBot.Media m : msg.media()) {
                if (m.previewUrl() != null && previewable.size() < maxPreviews) previewable.add(m);
            }
        }
        List<CompletableFuture<Component>> futures = new ArrayList<>();
        for (DiscordBot.Media m : previewable) futures.add(ImagePreview.render(m.previewUrl(), cols, rows));

        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                .orTimeout(7, TimeUnit.SECONDS)
                .handle((v, err) -> null)
                .thenRun(() -> {
                    List<Component> previews = new ArrayList<>();
                    for (CompletableFuture<Component> f : futures) {
                        previews.add(f.isDone() && !f.isCompletedExceptionally() ? f.getNow(null) : null);
                    }
                    Component line = buildLine(msg, text, mode, previewable, previews);
                    s.execute(() -> s.getPlayerList().broadcastSystemMessage(line, false));
                });
    }

    private static Component buildLine(DiscordBot.IncomingMessage msg, String text, String mode,
                                       List<DiscordBot.Media> previewable, List<Component> previews) {
        MutableComponent author = Component.literal("<" + msg.author() + "> ");
        if (Config.ROLE_COLORS.get() && msg.color() > 0) {
            Style style = Style.EMPTY.withColor(msg.color());
            if (msg.roleName() != null) {
                style = style.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal(msg.roleName())));
            }
            author.withStyle(style);
        } else {
            author.withStyle(ChatFormatting.GRAY);
        }

        MutableComponent inline = Component.literal("").withStyle(ChatFormatting.WHITE);
        appendText(inline, text, !mode.equals("LINK"));
        boolean needSpace = !text.isEmpty();

        List<Component> blocks = new ArrayList<>();
        for (DiscordBot.Media m : msg.media()) {
            int idx = previewable.indexOf(m);
            Component preview = idx >= 0 ? previews.get(idx) : null;
            if (preview != null) {
                blocks.add(preview);
                continue;
            }
            if (needSpace) inline.append(Component.literal(" "));
            needSpace = true;
            if (mode.equals("CHATIMAGE") && m.previewUrl() != null) {
                // read by the ChatImage client mod; players without it see this text
                inline.append(Component.literal("[[CICode,url=" + m.previewUrl() + ",name=Image]]"));
            } else {
                // LINK mode, or a PIXEL preview that could not be made (e.g. WebP): fall back to a link
                String url = m.url() != null ? m.url() : m.previewUrl();
                if (url != null && Config.CLICKABLE_LINKS.get()) inline.append(link("[" + m.label() + "]", url));
                else inline.append(Component.literal("[" + m.label() + "]").withStyle(ChatFormatting.GRAY));
            }
        }

        MutableComponent out = Component.literal(Config.DISCORD_PREFIX.get() + " ").withStyle(ChatFormatting.BLUE)
                .append(author)
                .append(inline);
        for (Component b : blocks) out.append(Component.literal("\n")).append(b);
        return out;
    }

    /** Appends text, turning http(s) links into clickable [GIF] / [Image] / [Link: host] labels. */
    private static void appendText(MutableComponent body, String text, boolean previewMode) {
        if (!Config.CLICKABLE_LINKS.get()) {
            body.append(Component.literal(text));
            return;
        }
        Matcher m = URL.matcher(text);
        int last = 0;
        while (m.find()) {
            String url = m.group();
            int end = m.end();
            while (!url.isEmpty() && ".,;:!?)]}'\"".indexOf(url.charAt(url.length() - 1)) >= 0) {
                url = url.substring(0, url.length() - 1);
                end--;
            }
            String label = linkLabel(url);
            if (label == null) continue; // not a valid link: leave it as plain text
            body.append(Component.literal(text.substring(last, m.start())));
            if (previewMode && (label.equals("[GIF]") || label.equals("[Image]"))) {
                // the preview follows; not a clickable link
                body.append(Component.literal(label).withStyle(ChatFormatting.GRAY));
            } else {
                body.append(link(label, url));
            }
            last = end;
        }
        body.append(Component.literal(text.substring(last)));
    }

    private static String linkLabel(String url) {
        try {
            URI u = URI.create(url);
            String host = u.getHost();
            if (host == null) return null;
            host = host.toLowerCase(Locale.ROOT);
            if (host.startsWith("www.")) host = host.substring(4);
            String path = u.getPath() == null ? "" : u.getPath().toLowerCase(Locale.ROOT);
            final String h = host;
            if (path.endsWith(".gif") || GIF_HOSTS.stream().anyMatch(g -> h.equals(g) || h.endsWith("." + g))) return "[GIF]";
            if (IMAGE_EXT.stream().anyMatch(path::endsWith)) return "[Image]";
            return "[Link: " + host + "]";
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Clickable label. The full URL is in the hover text and in vanilla's "Open link?" confirmation. */
    private static MutableComponent link(String label, String url) {
        return Component.literal(label).withStyle(Style.EMPTY
                .withColor(ChatFormatting.AQUA)
                .withUnderlined(true)
                .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal(url))));
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("discordlink")
                .requires(src -> src.hasPermission(3))
                .then(Commands.literal("status").executes(ctx -> {
                    DiscordBot b = bot;
                    String state = b == null ? "not running (check config)" : b.isReady() ? "connected" : "connecting...";
                    String mode = b != null && b.hasWebhook() ? " [webhook mode]" : "";
                    ctx.getSource().sendSuccess(() -> Component.literal("DiscordLink: " + state + mode), false);
                    return 1;
                }))
                .then(Commands.literal("reconnect").executes(ctx -> {
                    DiscordBot b = bot;
                    if (b == null) {
                        ctx.getSource().sendFailure(Component.literal("DiscordLink is not running. Set botToken/channelId and restart."));
                        return 0;
                    }
                    b.reconnect();
                    ctx.getSource().sendSuccess(() -> Component.literal("DiscordLink: reconnecting..."), true);
                    return 1;
                })));
    }
}
