# DiscordLink (NeoForge 1.21.1)

Two-way chat bridge between a NeoForge **server** and a Discord channel. Server-side only — clients don't need it.

**Features**
- Minecraft chat ⇄ Discord, join/leave, deaths, advancements, server start/stop
- **Slash commands:** `/players` (who's online + ping) and `/status` (TPS, MSPT, memory, uptime, version)
- **Webhook mode:** in-game chat shows up in Discord as the player, with their skin head as the avatar
- **Role colors:** Discord names appear in Minecraft in the member's highest colored role (hover shows the role)
- **GIF / image / sticker previews:** `previewMode` in the config picks how they appear in Minecraft chat:
  - `PIXEL` (default): drawn right in chat as colored blocks. Works for every player with no mods. It is low-resolution and static (a GIF shows its first frame). Needs a full JDK (the `java.desktop` module). Only images hosted by Discord are downloaded.
  - `CHATIMAGE`: sends `[[CICode,url=...]]` so players who installed the ChatImage client mod see the real image. Players without it see the raw code text.
  - `LINK`: a clickable `[GIF]` / `[Image]` label.
  - Tenor/Giphy links are previewed once Discord unfurls them (about a second later). WebP images can't be drawn and fall back to a link.
  - Tune with `previewWidth`, `previewMaxRows` and `maxPreviews`. If a preview looks broken, the player's chat window is probably narrower than `previewWidth`.
- Pasting a Tenor/Giphy/image link in Minecraft chat embeds as a preview in Discord (also works in webhook mode), and `:emoji:` shortcodes render as emoji
- Discord mentions, role pings, channel links and custom emoji are turned into readable text
- In-game `/discordlink status|reconnect` (OP level 3). `@everyone`/pings from in-game text are never triggered.

## Discord setup
1. https://discord.com/developers/applications → **New Application** → **Bot** → **Reset Token** (copy it).
2. On the Bot page enable **Message Content Intent** (required to read Discord messages).
3. **OAuth2 → URL Generator**: scope `bot`, permissions *View Channels* + *Send Messages*. Open the URL and add the bot to your server.
4. In Discord enable *Settings → Advanced → Developer Mode*, right-click your chat channel → **Copy Channel ID**.

## Optional: webhook mode (skin avatars)
Channel Settings → Integrations → Webhooks → New Webhook → pick the **same channel** → Copy Webhook URL, then set `webhookUrl` in the config.
Avatars default to `https://mc-heads.net/avatar/{uuid}/128`; on offline-mode servers change `{uuid}` to `{name}`. Treat the URL like a password.

## Slash commands
Registered automatically at startup (set `slashCommands = false` to disable). They work in any channel the bot can see.
Global commands can take a few minutes to appear the first time. No extra permissions or intents are needed.

## Get the jar without installing anything
1. Create a new GitHub repo and upload this project's contents (including the hidden `.github` folder).
2. Open the **Actions** tab → **Build jar** (it runs on every push, or click *Run workflow*).
3. When it finishes, download **discordlink-jar** from the run's *Artifacts* section. The jar is inside.

## Build locally
Requires JDK 21.
```
gradle wrapper      # once, if you don't have the wrapper (or open in IntelliJ and import)
./gradlew build     # jar -> build/libs/discordlink-1.0.0.jar
./gradlew runServer # dev server
```

## Install
Drop the jar in your server's `mods/` folder, start once, then edit `config/discordlink-common.toml`:
```
[discord]
botToken = "YOUR_TOKEN"
channelId = "123456789012345678"
```
Restart. Formats and feature toggles are in the same file. Keep the token private.

## Changing versions
Edit `gradle.properties` (`minecraft_version`, `neo_version`). For 1.20.x / older NeoForge the event and mods.toml APIs differ.
