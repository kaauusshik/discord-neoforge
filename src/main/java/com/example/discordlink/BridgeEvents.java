package com.example.discordlink;

import net.minecraft.advancements.DisplayInfo;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.ServerChatEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.player.AdvancementEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;

/** Minecraft -> Discord. */
public class BridgeEvents {

    private static void send(String text) {
        DiscordBot bot = DiscordLink.bot();
        if (bot != null) bot.send(text);
    }

    private static String fmt(String template, String player, String message, String advancement) {
        return template
                .replace("{player}", player == null ? "" : DiscordBot.escape(player))
                .replace("{message}", message == null ? "" : message)
                .replace("{advancement}", advancement == null ? "" : advancement);
    }

    @SubscribeEvent
    public void onChat(ServerChatEvent event) {
        if (!Config.CHAT_BRIDGE.get()) return;
        DiscordBot bot = DiscordLink.bot();
        if (bot == null) return;
        String name = event.getPlayer().getGameProfile().getName();
        if (bot.hasWebhook()) {
            String avatar = Config.AVATAR_URL.get()
                    .replace("{uuid}", event.getPlayer().getUUID().toString())
                    .replace("{name}", name);
            bot.sendAsPlayer(name, avatar, event.getRawText());
        } else {
            bot.send(fmt(Config.FMT_CHAT.get(), name, event.getRawText(), null));
        }
    }

    @SubscribeEvent
    public void onJoin(PlayerEvent.PlayerLoggedInEvent event) {
        if (!Config.JOIN_LEAVE.get()) return;
        send(fmt(Config.FMT_JOIN.get(), event.getEntity().getGameProfile().getName(), null, null));
    }

    @SubscribeEvent
    public void onLeave(PlayerEvent.PlayerLoggedOutEvent event) {
        if (!Config.JOIN_LEAVE.get()) return;
        send(fmt(Config.FMT_LEAVE.get(), event.getEntity().getGameProfile().getName(), null, null));
    }

    // LOWEST + default receiveCanceled=false: skips deaths cancelled by e.g. totems
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onDeath(LivingDeathEvent event) {
        if (!Config.DEATHS.get()) return;
        if (!(event.getEntity() instanceof ServerPlayer player)) return;
        String msg = event.getSource().getLocalizedDeathMessage(player).getString();
        // death text already contains the player name; escape markdown in it
        send(fmt(Config.FMT_DEATH.get(), player.getGameProfile().getName(), DiscordBot.escape(msg), null));
    }

    @SubscribeEvent
    public void onAdvancement(AdvancementEvent.AdvancementEarnEvent event) {
        if (!Config.ADVANCEMENTS.get()) return;
        if (!(event.getEntity() instanceof ServerPlayer player)) return;
        DisplayInfo display = event.getAdvancement().value().display().orElse(null);
        if (display == null || !display.shouldAnnounceChat()) return;
        send(fmt(Config.FMT_ADVANCEMENT.get(), player.getGameProfile().getName(), null,
                DiscordBot.escape(display.getTitle().getString())));
    }
}
