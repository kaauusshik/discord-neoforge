package com.example.discordlink;

import net.neoforged.neoforge.common.ModConfigSpec;

import java.util.List;

public final class Config {
    public static final ModConfigSpec SPEC;

    public static final ModConfigSpec.ConfigValue<String> BOT_TOKEN;
    public static final ModConfigSpec.ConfigValue<String> CHANNEL_ID;
    public static final ModConfigSpec.ConfigValue<String> WEBHOOK_URL;
    public static final ModConfigSpec.ConfigValue<String> AVATAR_URL;

    public static final ModConfigSpec.BooleanValue CHAT_BRIDGE;
    public static final ModConfigSpec.BooleanValue DISCORD_TO_MC;
    public static final ModConfigSpec.BooleanValue ROLE_COLORS;
    public static final ModConfigSpec.BooleanValue CLICKABLE_LINKS;
    public static final ModConfigSpec.ConfigValue<String> PREVIEW_MODE;
    public static final ModConfigSpec.IntValue PREVIEW_WIDTH;
    public static final ModConfigSpec.IntValue PREVIEW_MAX_ROWS;
    public static final ModConfigSpec.IntValue MAX_PREVIEWS;
    public static final ModConfigSpec.BooleanValue SLASH_COMMANDS;
    public static final ModConfigSpec.BooleanValue JOIN_LEAVE;
    public static final ModConfigSpec.BooleanValue DEATHS;
    public static final ModConfigSpec.BooleanValue ADVANCEMENTS;
    public static final ModConfigSpec.BooleanValue SERVER_STATUS;

    public static final ModConfigSpec.ConfigValue<String> FMT_CHAT;
    public static final ModConfigSpec.ConfigValue<String> FMT_JOIN;
    public static final ModConfigSpec.ConfigValue<String> FMT_LEAVE;
    public static final ModConfigSpec.ConfigValue<String> FMT_DEATH;
    public static final ModConfigSpec.ConfigValue<String> FMT_ADVANCEMENT;
    public static final ModConfigSpec.ConfigValue<String> FMT_START;
    public static final ModConfigSpec.ConfigValue<String> FMT_STOP;
    public static final ModConfigSpec.ConfigValue<String> DISCORD_PREFIX;

    static {
        ModConfigSpec.Builder b = new ModConfigSpec.Builder();

        b.comment("Discord connection").push("discord");
        BOT_TOKEN = b.comment("Bot token from https://discord.com/developers/applications (keep this secret!)")
                .define("botToken", "");
        CHANNEL_ID = b.comment("ID of the channel to bridge (Developer Mode > right-click channel > Copy Channel ID)")
                .define("channelId", "");
        WEBHOOK_URL = b.comment(
                "OPTIONAL. Webhook URL of the SAME channel (Channel Settings > Integrations > Webhooks).",
                "When set, Minecraft chat is posted as the player, with their skin head as the avatar.",
                "Leave empty to post plain bot messages using the 'chat' format below. Keep this secret too!")
                .define("webhookUrl", "");
        AVATAR_URL = b.comment("Avatar image for webhook messages. Placeholders: {uuid} {name}.",
                "Use {name} instead of {uuid} if your server runs in offline mode.")
                .define("avatarUrl", "https://mc-heads.net/avatar/{uuid}/128");
        b.pop();

        b.comment("Features").push("features");
        CHAT_BRIDGE = b.comment("Send Minecraft chat to Discord").define("minecraftToDiscord", true);
        DISCORD_TO_MC = b.comment("Show Discord messages in Minecraft chat").define("discordToMinecraft", true);
        ROLE_COLORS = b.comment("Color Discord names in Minecraft with the member's highest colored role (hover shows the role)")
                .define("roleColors", true);
        CLICKABLE_LINKS = b.comment("Show links, GIFs, images and stickers from Discord as clickable [GIF] / [Image] / [Sticker: name] in Minecraft chat")
                .define("clickableLinks", true);
        PREVIEW_MODE = b.comment(
                "How GIFs, images and stickers from Discord are shown in Minecraft chat:",
                "  PIXEL     = drawn in chat as colored blocks. Works for every player, no mods. Low-res, GIFs show first frame only.",
                "  CHATIMAGE = send [[CICode,...]] so players with the ChatImage client mod see the real image. Others see the raw code.",
                "  LINK      = just a clickable [GIF]/[Image] label")
                .defineInList("previewMode", "PIXEL", List.of("PIXEL", "CHATIMAGE", "LINK"));
        PREVIEW_WIDTH = b.comment("PIXEL mode: preview width in characters (wider = sharper but players need a wide chat window)")
                .defineInRange("previewWidth", 32, 8, 64);
        PREVIEW_MAX_ROWS = b.comment("PIXEL mode: maximum preview height in chat lines")
                .defineInRange("previewMaxRows", 20, 4, 32);
        MAX_PREVIEWS = b.comment("Maximum number of previews per Discord message")
                .defineInRange("maxPreviews", 2, 1, 4);
        SLASH_COMMANDS = b.comment("Register and answer /players and /status slash commands")
                .define("slashCommands", true);
        JOIN_LEAVE = b.comment("Announce player joins/leaves").define("joinLeave", true);
        DEATHS = b.comment("Announce player deaths").define("deaths", true);
        ADVANCEMENTS = b.comment("Announce advancements").define("advancements", true);
        SERVER_STATUS = b.comment("Announce server start/stop").define("serverStatus", true);
        b.pop();

        b.comment("Message formats. Placeholders: {player} {message} {advancement}. Discord markdown/emoji allowed.").push("formats");
        FMT_CHAT = b.comment("Used for chat only when no webhook is configured").define("chat", "**{player}**: {message}");
        FMT_JOIN = b.define("join", ":green_circle: **{player}** joined the server");
        FMT_LEAVE = b.define("leave", ":red_circle: **{player}** left the server");
        FMT_DEATH = b.define("death", ":skull: {message}");
        FMT_ADVANCEMENT = b.define("advancement", ":trophy: **{player}** made the advancement **{advancement}**");
        FMT_START = b.define("serverStart", ":white_check_mark: Server started");
        FMT_STOP = b.define("serverStop", ":octagonal_sign: Server stopped");
        DISCORD_PREFIX = b.comment("Prefix shown in Minecraft for Discord messages").define("discordPrefix", "[Discord]");
        b.pop();

        SPEC = b.build();
    }

    private Config() {}
}
