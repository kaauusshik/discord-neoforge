package com.example.discordlink;

import com.mojang.logging.LogUtils;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.Commands;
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

import java.util.Map;
import java.util.concurrent.TimeUnit;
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

    private static void handleDiscordMessage(DiscordBot.IncomingMessage msg) {
        MinecraftServer s = server;
        if (s == null || !Config.DISCORD_TO_MC.get()) return;
        String text = msg.content().replaceAll("[\\p{Cntrl}&&[^\\n]]", "").replace('\n', ' ');
        if (text.length() > 256) text = text.substring(0, 253) + "...";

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

        Component line = Component.literal(Config.DISCORD_PREFIX.get() + " ").withStyle(ChatFormatting.BLUE)
                .append(author)
                .append(Component.literal(text).withStyle(ChatFormatting.WHITE));
        s.execute(() -> s.getPlayerList().broadcastSystemMessage(line, false));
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
