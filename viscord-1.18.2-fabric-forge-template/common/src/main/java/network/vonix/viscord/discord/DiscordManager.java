package network.vonix.viscord.discord;

import com.google.gson.JsonObject;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import network.vonix.viscord.Viscord;
import network.vonix.viscord.config.toml.ViscordConfigToml;
import network.vonix.viscord.discord.platform.DiscordPlatform;
import network.vonix.viscord.discord.platform.FluxerPlatform;
import network.vonix.viscord.discord.platform.TridirectionalBridge;
import network.vonix.viscord.utils.DiscordFormatter;
import network.vonix.viscord.discord.MessageConverter;
import org.javacord.api.entity.message.Message;
import org.javacord.api.entity.message.MessageFlag;
import org.javacord.api.entity.message.embed.Embed;
import org.javacord.api.entity.permission.PermissionType;
import org.javacord.api.event.interaction.SlashCommandCreateEvent;
import org.javacord.api.event.message.MessageCreateEvent;
import org.javacord.api.interaction.SlashCommandInteraction;
import org.javacord.api.interaction.callback.InteractionOriginalResponseUpdater;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Thin coordinator for all platform integrations.
 *
 * Owns: Minecraft message processing, player preferences, account linking,
 *       advancement debounce, and the public API surface.
 *
 * Delegates to: DiscordPlatform, FluxerPlatform, TridirectionalBridge.
 */
public class DiscordManager {

    private static volatile DiscordManager instance;

    // Platform delegates
    private final DiscordPlatform discordPlatform = new DiscordPlatform();
    private final FluxerPlatform fluxerPlatform = new FluxerPlatform();
    private volatile TridirectionalBridge bridge;

    // Minecraft-specific processing
    private final EventEmbedDetector eventDetector = new EventEmbedDetector();
    private final AdvancementEmbedDetector advancementDetector = new AdvancementEmbedDetector();
    private final EventDataExtractor eventExtractor = new EventDataExtractor();
    private final AdvancementDataExtractor advancementExtractor = new AdvancementDataExtractor();
    private final VanillaComponentBuilder componentBuilder = new VanillaComponentBuilder();
    private static final Pattern DISCORD_MARKDOWN_LINK =
        Pattern.compile("\\[([^\\]]+)]\\((https?://[^)]+)\\)");

    /** Strict format for /link <code>: exactly 6 ASCII digits. Anything else is rejected pre-lookup. */
    private static final Pattern LINK_CODE_FORMAT = Pattern.compile("\\d{6}");

    /** Home names are passed to one fixed Minecraft command and never accept command syntax. */
    private static final Pattern HOME_NAME_FORMAT = Pattern.compile("[A-Za-z0-9_-]{1,32}");

    /** Bot-side text-trigger rate limiter (/link, !list). Lazily initialized on first use. */
    private final DiscordCommandRateLimiter rateLimiter = new DiscordCommandRateLimiter();

    // --- Minecraft staff moderation state (per Viscord instance / server) ---
    private final java.util.Map<String, PendingModerationBan> pendingModerationBans =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong moderationConfirmSeq =
            new java.util.concurrent.atomic.AtomicLong();
    private static final Pattern MOD_PLAYER_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,32}");

    private static final class PendingModerationBan {
        final String actorId;
        final String target;
        final String reason;
        final String duration;
        final long expiresMs;
        PendingModerationBan(String actorId, String target, String reason, String duration, long expiresMs) {
            this.actorId = actorId;
            this.target = target;
            this.reason = reason;
            this.duration = duration;
            this.expiresMs = expiresMs;
        }
    }

    // Server + sub-systems
    private volatile MinecraftServer server;
    private volatile LinkedAccountsManager linkedAccountsManager;
    private volatile PlayerPreferences playerPreferences;

    private volatile boolean running = false;

    // Coalesces bursts of scheduleStatusUpdate (e.g. mass-join) into a single update
    private final java.util.concurrent.atomic.AtomicBoolean statusUpdatePending =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    // Advancement debounce cache — bounded LRU with TTL-on-read in sendAdvancementEmbed.
    // access-order LinkedHashMap evicts least-recently-used once size exceeds 256.
    private final java.util.Map<String, Long> recentAdvancements =
        java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, Long>(64, 0.75f, true) {
            @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, Long> e) {
                return size() > 256;
            }
        });

    private DiscordManager() {}

    public static synchronized DiscordManager getInstance() {
        if (instance == null) instance = new DiscordManager();
        return instance;
    }

    /** Resets the singleton so the next getInstance() returns a fresh instance. Call before reload. */
    public static synchronized void resetInstance() {
        instance = null;
    }

    // =========================================================================
    // Lifecycle
    // =========================================================================

    public void initialize(MinecraftServer server) {
        if (!ViscordConfigToml.General.ENABLED.get()) {
            Viscord.LOGGER.info("[Viscord] Disabled in config.");
            return;
        }
        if (this.running) {
            Viscord.LOGGER.warn("[Viscord] Already initialized, skipping.");
            return;
        }
        this.server = server;
        this.running = true;

        discordPlatform.setServer(server);
        discordPlatform.setSlashCommandListener(this::onDiscordSlashCommand);
        discordPlatform.setButtonClickListener(this::onDiscordButtonClick);
        ModerationService.detect(server);
        fluxerPlatform.setServer(server);

        initSubSystems();

        String platform = ViscordConfigToml.General.PLATFORM.get();
        boolean useFluxer = "fluxer".equalsIgnoreCase(platform);
        boolean useBoth = "both".equalsIgnoreCase(platform);
        boolean tridirectional = ViscordConfigToml.Tridirectional.ENABLED.get();

        if (tridirectional) {
            Viscord.LOGGER.info("[Viscord] Initializing Tridirectional Chat (Discord & Fluxer)");
            bridge = new TridirectionalBridge(discordPlatform, fluxerPlatform);
            fluxerPlatform.setMessageListener(this::onFluxerMessage);
            boolean fluxerOk = fluxerPlatform.initialize();
            if (!fluxerOk) { this.running = false; return; }
            discordPlatform.setMessageListener(this::onDiscordMessage);
            discordPlatform.initialize(false);
        } else if (useBoth) {
            Viscord.LOGGER.info("[Viscord] Initializing with Both platforms (Discord & Fluxer, no chat bridging)");
            fluxerPlatform.setMessageListener(this::onFluxerMessage);
            boolean fluxerOk = fluxerPlatform.initialize();
            if (!fluxerOk) { this.running = false; return; }
            discordPlatform.setMessageListener(this::onDiscordMessage);
            discordPlatform.initialize(false);
        } else if (useFluxer) {
            Viscord.LOGGER.info("[Viscord] Initializing with Fluxer platform");
            fluxerPlatform.setMessageListener(this::onFluxerMessage);
            boolean fluxerOk = fluxerPlatform.initialize();
            if (!fluxerOk) { this.running = false; return; }
        } else {
            Viscord.LOGGER.info("[Viscord] Initializing with Discord platform");
            discordPlatform.setMessageListener(this::onDiscordMessage);
            discordPlatform.initialize(false);
        }
    }

    private void initSubSystems() {
        Path configDir = dev.architectury.platform.Platform.getConfigFolder().resolve("viscord");
        if (!configDir.toFile().exists()) configDir.toFile().mkdirs();
        try {
            if (playerPreferences == null)
                playerPreferences = new PlayerPreferences(configDir);
            if (ViscordConfigToml.AccountLinking.ENABLED.get() && linkedAccountsManager == null)
                linkedAccountsManager = new LinkedAccountsManager(configDir);
        } catch (IOException e) {
            Viscord.LOGGER.error("[Viscord] Failed to load sub-systems", e);
        }
    }

    public void shutdown() {
        if (!running) return;
        Viscord.LOGGER.info("[Viscord] Shutting down...");
        running = false;
        try {
            String serverName = ViscordConfigToml.Server.NAME.get();

            if (usesFluxer()) {
                JsonObject embed = new JsonObject();
                EmbedFactory.createServerStatusEmbed("Server Offline", "Server is shutting down", 0xF04747, serverName, "Viscord · Server Offline").accept(embed);
                fluxerPlatform.sendEventEmbed(embed);
            }

            if (usesDiscord()) {
                CompletableFuture<?> shutdownFuture = discordPlatform.shutdown();
                if (shutdownFuture != null) {
                    try {
                        shutdownFuture.orTimeout(3, TimeUnit.SECONDS).join();
                    } catch (Exception ignored) {}
                }
            }

            fluxerPlatform.shutdown();
        } catch (Exception e) {
            Viscord.LOGGER.warn("[Viscord] Shutdown message failed: {}", e.getMessage());
            continueShutdown();
        }
    }

    private void continueShutdown() {
        discordPlatform.shutdown();
        fluxerPlatform.shutdown();
    }

    // =========================================================================
    // Native Discord application commands
    // =========================================================================

    private void onDiscordSlashCommand(SlashCommandCreateEvent event) {
        SlashCommandInteraction interaction = event.getSlashCommandInteraction();
        String command = interaction.getCommandName();

        if (server == null || !running) {
            respondEphemeral(interaction, "❌ Minecraft server integration is not ready.");
            return;
        }
        if (!isAllowedSlashCommandChannel(interaction)) {
            respondEphemeral(interaction, "❌ Viscord commands are only available in the configured server channel.");
            return;
        }

        try {
            switch (command) {
                case DiscordSlashCommandDefinitions.LINK -> handleSlashLink(interaction);
                case DiscordSlashCommandDefinitions.LIST -> handleSlashList(interaction);
                case DiscordSlashCommandDefinitions.HOME -> handleSlashHome(interaction);
                case DiscordSlashCommandDefinitions.HELP -> respondEphemeral(interaction,
                        "**Viscord commands**\n" +
                                "`/link code` — link your Minecraft account\n" +
                                "`/list` — show online players\n" +
                                "`/home name` — run the safe linked-player home action\n" +
                                "`/status` — staff: Viscord, server and moderation backend status\n" +
                                "`/players` — staff: list online players\n" +
                                "`/kick`, `/ban`, `/unban`, `/mute`, `/unmute` — admin: Minecraft player moderation\n" +
                                "`/whitelist add|remove` — admin: manage the server whitelist");
                case DiscordSlashCommandDefinitions.STATUS -> handleSlashStatus(interaction);
                case DiscordSlashCommandDefinitions.PLAYERS -> handleSlashPlayers(interaction);
                case DiscordSlashCommandDefinitions.KICK -> handleSlashModeration(interaction, "kick");
                case DiscordSlashCommandDefinitions.BAN -> handleSlashBan(interaction);
                case DiscordSlashCommandDefinitions.UNBAN -> handleSlashModeration(interaction, "unban");
                case DiscordSlashCommandDefinitions.MUTE -> handleSlashModeration(interaction, "mute");
                case DiscordSlashCommandDefinitions.UNMUTE -> handleSlashModeration(interaction, "unmute");
                case DiscordSlashCommandDefinitions.WHITELIST -> handleSlashWhitelist(interaction);
                default -> respondEphemeral(interaction, "❌ Unknown Viscord command.");
            }
        } catch (Exception e) {
            Viscord.LOGGER.error("[Discord] Error handling native /{} command", command, e);
            respondEphemeral(interaction, "❌ Viscord could not process that command.");
        }
    }

    private boolean isAllowedSlashCommandChannel(SlashCommandInteraction interaction) {
        return interaction.getChannel()
                .map(channel -> {
                    String id = channel.getIdAsString();
                    if (isInChannelList(ViscordConfigToml.Discord.CHANNEL_ID.get(), id)) return true;
                    String modChannels = ViscordConfigToml.Moderation.COMMAND_CHANNEL_IDS.get();
                    return modChannels != null && !modChannels.isBlank()
                            && isInChannelList(modChannels, id);
                })
                .orElse(false);
    }

    private void handleSlashLink(SlashCommandInteraction interaction) {
        if (!ViscordConfigToml.AccountLinking.ENABLED.get() || linkedAccountsManager == null) {
            respondEphemeral(interaction, "❌ Account linking is disabled or unavailable.");
            return;
        }
        String discordId = interaction.getUser().getIdAsString();
        if (!rateLimiter.tryConsume(DiscordCommandRateLimiter.Command.LINK, discordId)) {
            respondEphemeral(interaction, "❌ Too many link attempts. Please wait before trying again.");
            return;
        }

        String code = interaction.getArgumentStringValueByName("code").orElse("").trim();
        if (!LINK_CODE_FORMAT.matcher(code).matches()) {
            respondEphemeral(interaction, "❌ Invalid link code. Use the six-digit code from `/viscord discord link`.");
            return;
        }

        String discordUsername = interaction.getServer()
                .map(guild -> interaction.getUser().getDisplayName(guild))
                .orElse(interaction.getUser().getName());
        LinkedAccountsManager.LinkResult result = linkedAccountsManager.verifyAndLink(
                code,
                discordId,
                discordUsername);
        respondEphemeral(interaction, result.success ? "✅ " + result.message : "❌ " + result.message);
    }

    private void handleSlashList(SlashCommandInteraction interaction) {
        if (!rateLimiter.tryConsume(DiscordCommandRateLimiter.Command.LIST,
                interaction.getUser().getIdAsString())) {
            respondEphemeral(interaction, "❌ Please wait before requesting another player list.");
            return;
        }
        interaction.respondLater(true).thenAccept(updater -> {
            MinecraftServer current = server;
            if (current == null) {
                updateInteraction(updater, "❌ Minecraft server integration is not ready.");
                return;
            }
            current.execute(() -> {
                try {
                    java.util.List<ServerPlayer> players = current.getPlayerList().getPlayers();
                    int online = players.size();
                    int max = current.getPlayerList().getMaxPlayers();
                    StringBuilder message = new StringBuilder("**")
                            .append(ViscordConfigToml.Server.NAME.get())
                            .append("** — players ").append(online).append('/').append(max);
                    if (players.isEmpty()) {
                        message.append("\nNo players are currently online.");
                    } else {
                        for (ServerPlayer player : players) {
                            message.append("\n• ").append(player.getName().getString());
                        }
                    }
                    updateInteraction(updater, message.toString());
                } catch (Exception e) {
                    Viscord.LOGGER.error("[Discord] Error handling native /list command", e);
                    updateInteraction(updater, "❌ Could not read the online player list.");
                }
            });
        }).exceptionally(error -> {
            Viscord.LOGGER.error("[Discord] Failed to defer native /list response", error);
            return null;
        });
    }

    private void handleSlashHome(SlashCommandInteraction interaction) {
        if (!ViscordConfigToml.AccountLinking.ENABLED.get() || linkedAccountsManager == null) {
            respondEphemeral(interaction, "❌ Account linking is disabled or unavailable.");
            return;
        }

        String homeName = interaction.getArgumentStringValueByName("name").orElse("").trim();
        if (!HOME_NAME_FORMAT.matcher(homeName).matches()) {
            respondEphemeral(interaction, "❌ Invalid home name. Use 1–32 letters, numbers, `_`, or `-`.");
            return;
        }
        if (!rateLimiter.tryConsume(DiscordCommandRateLimiter.Command.HOME,
                interaction.getUser().getIdAsString())) {
            respondEphemeral(interaction, "❌ Too many home requests. Please wait before trying again.");
            return;
        }

        LinkedAccountsManager.LinkedAccount linked = linkedAccountsManager
                .getByDiscord(interaction.getUser().getIdAsString());
        if (linked == null) {
            respondEphemeral(interaction, "❌ Link your Minecraft account first with `/link code`.");
            return;
        }

        MinecraftServer current = server;
        if (current == null) {
            respondEphemeral(interaction, "❌ Minecraft server integration is not ready.");
            return;
        }

        interaction.respondLater(true).thenAccept(updater -> current.execute(() -> {
            try {
                // Resolve and dispatch on the Minecraft server thread. The command root is fixed to
                // "home" and the argument is strictly validated above.
                ServerPlayer player = current.getPlayerList().getPlayer(linked.minecraftUUID);
                if (player == null) {
                    updateInteraction(updater, "❌ Your linked Minecraft player is not currently online.");
                    return;
                }
                // Permission level 0 prevents Discord from becoming a console/op command bridge.
                CommandSourceStack source = current.createCommandSourceStack()
                        .withEntity(player)
                        .withPosition(player.position())
                        .withPermission(0)
                        .withSuppressedOutput();
                int result = current.getCommands().performCommand(source, "home " + homeName);
                if (result > 0) {
                    updateInteraction(updater, "✅ Sent **" + player.getName().getString() + "** to home `" + homeName + "`.");
                } else {
                    updateInteraction(updater, "❌ The server rejected `/home " + homeName + "`. Check that the home exists and the player has access.");
                }
            } catch (Exception e) {
                Viscord.LOGGER.error("[Discord] Error executing safe native /home command", e);
                updateInteraction(updater, "❌ The safe home action failed; no arbitrary command was executed.");
            }
        })).exceptionally(error -> {
            Viscord.LOGGER.error("[Discord] Failed to defer native /home response", error);
            return null;
        });
    }

    private void handleSlashStatus(SlashCommandInteraction interaction) {
        if (!hasModerationTier(interaction, false)) {
            respondEphemeral(interaction, "❌ Staff role or higher is required for `/status`.");
            return;
        }

        MinecraftServer current = server;
        if (current == null) {
            respondEphemeral(interaction, "❌ Minecraft server integration is not ready.");
            return;
        }
        interaction.respondLater(true).thenAccept(updater -> current.execute(() -> updateInteraction(
                updater,
                "**Viscord status**\n" +
                        "Integration: `" + (running ? "running" : "stopped") + "`\n" +
                        "Discord: `" + (discordPlatform.isConnected() ? "connected" : "disconnected") + "`\n" +
                        "Minecraft players: `" + current.getPlayerList().getPlayerCount() + "/" +
                        current.getPlayerList().getMaxPlayers() + "`\n" +
                        "Moderation backend: `" + ModerationService.backendId() + "` (" +
                        ModerationService.capabilitiesString() + ")"))).exceptionally(error -> {
            Viscord.LOGGER.error("[Discord] Failed to defer native /status response", error);
            return null;
        });
    }


    // =========================================================================
    // Staff moderation (per-server, Discord-native)
    // =========================================================================

    /** Tier check for slash and button interactions. adminOnly=false allows staff (Manage Messages / staff roles). */
    private boolean hasModerationTier(org.javacord.api.interaction.InteractionBase interaction, boolean adminOnly) {
        var guildOpt = interaction.getServer();
        if (guildOpt.isEmpty()) return false;
        var guild = guildOpt.get();
        var user = interaction.getUser();
        boolean staffRole = matchesConfiguredRole(guild, user, ViscordConfigToml.Moderation.STAFF_ROLE_IDS.get());
        boolean adminRole = matchesConfiguredRole(guild, user, ViscordConfigToml.Moderation.ADMIN_ROLE_IDS.get());
        return ModerationService.tierAllowed(adminOnly, guild.isOwner(user),
                guild.hasPermission(user, PermissionType.ADMINISTRATOR),
                guild.hasPermission(user, PermissionType.MANAGE_MESSAGES), staffRole, adminRole);
    }

    private static boolean matchesConfiguredRole(org.javacord.api.entity.server.Server guild,
                                                 org.javacord.api.entity.user.User user, String csv) {
        if (csv == null || csv.isBlank()) return false;
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (String piece : csv.split(",")) {
            String t = piece.trim();
            if (!t.isEmpty()) ids.add(t);
        }
        if (ids.isEmpty()) return false;
        for (org.javacord.api.entity.permission.Role role : guild.getRoles(user)) {
            if (ids.contains(role.getIdAsString())) return true;
        }
        return false;
    }

    private void handleSlashPlayers(SlashCommandInteraction interaction) {
        if (!ViscordConfigToml.Moderation.ENABLED.get()) {
            respondEphemeral(interaction, "❌ Minecraft moderation commands are disabled in Viscord config.");
            return;
        }
        if (!hasModerationTier(interaction, false)) {
            respondEphemeral(interaction, "❌ Staff role or higher is required for `/players`.");
            return;
        }
        MinecraftServer current = server;
        if (current == null) {
            respondEphemeral(interaction, "❌ Minecraft server integration is not ready.");
            return;
        }
        interaction.respondLater(true).thenAccept(updater -> current.execute(() -> {
            try {
                java.util.List<ServerPlayer> players = current.getPlayerList().getPlayers();
                int max = current.getPlayerList().getMaxPlayers();
                StringBuilder message = new StringBuilder("**")
                        .append(ViscordConfigToml.Server.NAME.get())
                        .append("** — players ").append(players.size()).append('/').append(max);
                if (players.isEmpty()) {
                    message.append("\nNo players are currently online.");
                } else {
                    for (ServerPlayer player : players) {
                        message.append("\n• ").append(player.getName().getString());
                    }
                }
                message.append("\nModeration backend: `").append(ModerationService.backendId()).append("`");
                updateInteraction(updater, message.toString());
            } catch (Exception e) {
                Viscord.LOGGER.error("[Discord] Error handling native /players command", e);
                updateInteraction(updater, "❌ Could not read the online player list.");
            }
        })).exceptionally(error -> {
            Viscord.LOGGER.error("[Discord] Failed to defer native /players response", error);
            return null;
        });
    }

    private void handleSlashModeration(SlashCommandInteraction interaction, String action) {
        if (!ViscordConfigToml.Moderation.ENABLED.get()) {
            respondEphemeral(interaction, "❌ Minecraft moderation commands are disabled in Viscord config.");
            return;
        }
        if (!hasModerationTier(interaction, true)) {
            respondEphemeral(interaction, "❌ Admin permission is required for `/" + action + "`.");
            return;
        }
        MinecraftServer current = server;
        if (current == null) {
            respondEphemeral(interaction, "❌ Minecraft server integration is not ready.");
            return;
        }
        String target = moderationArg(interaction, "player");
        target = target == null ? "" : target.trim();
        if (!MOD_PLAYER_NAME.matcher(target).matches()) {
            respondEphemeral(interaction, "❌ Player name must be 1-32 chars of A-Z a-z 0-9 _ . -");
            return;
        }
        String reasonRaw = moderationArg(interaction, "reason");
        String reason = ModerationService.cleanReason(reasonRaw);
        if ((action.equals("kick") || action.equals("ban") || action.equals("mute")) && reason == null) {
            respondEphemeral(interaction, "❌ A reason is required for `/" + action + "`.");
            return;
        }
        String duration = null;
        if (action.equals("ban") || action.equals("mute")) {
            String rawDuration = moderationArg(interaction, "duration");
            if (rawDuration != null && !rawDuration.isBlank()) {
                try {
                    ModerationService.parseDurationSeconds(rawDuration);
                    duration = rawDuration.trim();
                } catch (IllegalArgumentException e) {
                    respondEphemeral(interaction, "❌ " + e.getMessage());
                    return;
                }
            }
        }
        runModerationAction(current, interaction, action, target, reason, duration);
    }

    private void handleSlashBan(SlashCommandInteraction interaction) {
        if (!ViscordConfigToml.Moderation.ENABLED.get()) {
            respondEphemeral(interaction, "❌ Minecraft moderation commands are disabled in Viscord config.");
            return;
        }
        if (!hasModerationTier(interaction, true)) {
            respondEphemeral(interaction, "❌ Admin permission is required for `/ban`.");
            return;
        }
        MinecraftServer current = server;
        if (current == null) {
            respondEphemeral(interaction, "❌ Minecraft server integration is not ready.");
            return;
        }
        String target = moderationArg(interaction, "player");
        target = target == null ? "" : target.trim();
        if (!MOD_PLAYER_NAME.matcher(target).matches()) {
            respondEphemeral(interaction, "❌ Player name must be 1-32 chars of A-Z a-z 0-9 _ . -");
            return;
        }
        String reason = ModerationService.cleanReason(moderationArg(interaction, "reason"));
        if (reason == null) {
            respondEphemeral(interaction, "❌ A reason is required for `/ban`.");
            return;
        }
        String duration = null;
        String rawDuration = moderationArg(interaction, "duration");
        if (rawDuration != null && !rawDuration.isBlank()) {
            try {
                ModerationService.parseDurationSeconds(rawDuration);
                duration = rawDuration.trim();
            } catch (IllegalArgumentException e) {
                respondEphemeral(interaction, "❌ " + e.getMessage());
                return;
            }
        }
        long ttlSeconds = Math.max(30, ViscordConfigToml.Moderation.CONFIRM_TTL_SECONDS.get());
        long expiresMs = System.currentTimeMillis() + ttlSeconds * 1000L;
        String token = "b" + moderationConfirmSeq.incrementAndGet();
        pendingModerationBans.put(token, new PendingModerationBan(
                interaction.getUser().getIdAsString(), target, reason, duration, expiresMs));
        // Bound the pending map even if nobody clicks.
        if (pendingModerationBans.size() > 200) {
            long now = System.currentTimeMillis();
            pendingModerationBans.entrySet().removeIf(e -> e.getValue().expiresMs < now);
        }
        String serverName = ViscordConfigToml.Server.NAME.get();
        String content = "⚠️ **Confirm ban** `" + target + "` on **" + serverName + "**\n"
                + "Reason: " + reason + "\n"
                + "Duration: " + (duration == null ? "permanent" : duration) + "\n\n"
                + "Confirming applies the ban immediately. This prompt expires in " + (ttlSeconds / 60) + " minute(s).";
        try {
            interaction.createImmediateResponder()
                    .setContent(content)
                    .setFlags(MessageFlag.EPHEMERAL)
                    .addComponents(org.javacord.api.entity.message.component.ActionRow.of(
                            org.javacord.api.entity.message.component.Button.danger(
                                    "viscord_mod:ban:confirm:" + token, "Confirm ban"),
                            org.javacord.api.entity.message.component.Button.secondary(
                                    "viscord_mod:ban:cancel:" + token, "Cancel")))
                    .respond()
                    .exceptionally(error -> {
                        Viscord.LOGGER.error("[Discord] Failed to respond to /ban confirmation", error);
                        return null;
                    });
        } catch (Exception e) {
            Viscord.LOGGER.error("[Discord] Could not create /ban confirmation", e);
        }
    }

    private void handleSlashWhitelist(SlashCommandInteraction interaction) {
        if (!ViscordConfigToml.Moderation.ENABLED.get()) {
            respondEphemeral(interaction, "❌ Minecraft moderation commands are disabled in Viscord config.");
            return;
        }
        if (!hasModerationTier(interaction, true)) {
            respondEphemeral(interaction, "❌ Admin permission is required for `/whitelist`.");
            return;
        }
        MinecraftServer current = server;
        if (current == null) {
            respondEphemeral(interaction, "❌ Minecraft server integration is not ready.");
            return;
        }
        String full = interaction.getFullCommandName() == null ? "" : interaction.getFullCommandName();
        String[] parts = full.split(" ");
        String sub = parts.length > 1 ? parts[1] : "";
        String action = sub.equals("remove") ? "whitelist_remove" : sub.equals("add") ? "whitelist_add" : null;
        if (action == null) {
            respondEphemeral(interaction, "❌ Use `/whitelist add` or `/whitelist remove`.");
            return;
        }
        String target = moderationArg(interaction, "player");
        target = target == null ? "" : target.trim();
        if (!MOD_PLAYER_NAME.matcher(target).matches()) {
            respondEphemeral(interaction, "❌ Player name must be 1-32 chars of A-Z a-z 0-9 _ . -");
            return;
        }
        String reason = ModerationService.cleanReason(moderationArg(interaction, "reason"));
        runModerationAction(current, interaction, action, target, reason, null);
    }

    private void runModerationAction(MinecraftServer current, SlashCommandInteraction interaction,
                                     String action, String target, String reason, String duration) {
        String actorId = interaction.getUser().getIdAsString();
        String actorTag = interaction.getUser().getDiscriminatedName();
        String label = moderationLabel(action);
        interaction.respondLater(true).thenAccept(updater ->
                current.execute(() -> ModerationService.execute(current, action, target, reason, duration, actorTag, result -> {
                    updateInteraction(updater, formatModerationResult(result, label, ViscordConfigToml.Server.NAME.get()));
                    postModerationAudit(actorId, actorTag, label, result, duration);
                }))
        ).exceptionally(error -> {
            Viscord.LOGGER.error("[Discord] Failed to defer native moderation command", error);
            return null;
        });
    }

    private void onDiscordButtonClick(org.javacord.api.event.interaction.ButtonClickEvent event) {
        final org.javacord.api.interaction.ButtonInteraction interaction;
        try {
            interaction = event.getButtonInteraction();
        } catch (Exception e) {
            return;
        }
        String customId = interaction.getCustomId();
        if (customId == null || !customId.startsWith("viscord_mod:ban:")) return;
        String[] parts = customId.split(":", 4);
        if (parts.length < 4) return;
        String mode = parts[2];
        String token = parts[3];
        PendingModerationBan pending = pendingModerationBans.remove(token);
        if (pending == null) {
            respondComponentEphemeral(interaction, "This confirmation has expired or was already used.");
            return;
        }
        if (pending.expiresMs < System.currentTimeMillis()) {
            respondComponentEphemeral(interaction, "This confirmation has expired. Run `/ban` again.");
            return;
        }
        if (!pending.actorId.equals(interaction.getUser().getIdAsString())) {
            respondComponentEphemeral(interaction, "Only the staff member who ran `/ban` can confirm it.");
            return;
        }
        if (!hasModerationTier(interaction, true)) {
            respondComponentEphemeral(interaction, "❌ Admin permission is required to confirm this ban.");
            return;
        }
        if (mode.equals("cancel")) {
            interaction.createOriginalMessageUpdater()
                    .setContent("❌ Ban cancelled — nothing was changed.")
                    .removeAllComponents()
                    .update()
                    .exceptionally(error -> {
                        Viscord.LOGGER.error("[Discord] Failed to update cancelled ban confirmation", error);
                        return null;
                    });
            return;
        }
        if (!mode.equals("confirm")) return;
        MinecraftServer current = server;
        if (current == null) {
            respondComponentEphemeral(interaction, "❌ Minecraft server integration is not ready.");
            return;
        }
        String actorTag = interaction.getUser().getDiscriminatedName();
        current.execute(() -> ModerationService.execute(current, "ban", pending.target, pending.reason,
                pending.duration, actorTag, result -> {
                    String reply = formatModerationResult(result, "Ban", ViscordConfigToml.Server.NAME.get());
                    try {
                        interaction.createOriginalMessageUpdater()
                                .setContent(reply)
                                .removeAllComponents()
                                .update()
                                .exceptionally(error -> {
                                    Viscord.LOGGER.error("[Discord] Failed to update ban confirmation result", error);
                                    return null;
                                });
                    } catch (Exception e) {
                        Viscord.LOGGER.error("[Discord] Could not update ban confirmation result", e);
                    }
                    postModerationAudit(pending.actorId, actorTag, "Ban", result, pending.duration);
                }));
    }

    private void respondComponentEphemeral(org.javacord.api.interaction.ButtonInteraction interaction, String content) {
        try {
            interaction.createImmediateResponder()
                    .setContent(content)
                    .setFlags(MessageFlag.EPHEMERAL)
                    .respond()
                    .exceptionally(error -> {
                        Viscord.LOGGER.error("[Discord] Failed to respond to moderation button", error);
                        return null;
                    });
        } catch (Exception e) {
            Viscord.LOGGER.error("[Discord] Could not respond to moderation button", e);
        }
    }

    private static String moderationArg(SlashCommandInteraction interaction, String name) {
        return findModerationArg(interaction.getOptions(), name);
    }

    private static String findModerationArg(java.util.List<org.javacord.api.interaction.SlashCommandInteractionOption> options,
                                            String name) {
        if (options == null) return null;
        for (org.javacord.api.interaction.SlashCommandInteractionOption opt : options) {
            if (opt.getName().equals(name)) {
                return opt.getStringValue().orElse(opt.getStringRepresentationValue().orElse(null));
            }
            if (opt.isSubcommandOrGroup()) {
                String nested = findModerationArg(opt.getOptions(), name);
                if (nested != null) return nested;
            }
        }
        return null;
    }

    private static String moderationLabel(String action) {
        return switch (action) {
            case "kick" -> "Kick";
            case "ban" -> "Ban";
            case "unban" -> "Unban";
            case "mute" -> "Mute";
            case "unmute" -> "Unmute";
            case "whitelist_add" -> "Whitelist add";
            case "whitelist_remove" -> "Whitelist remove";
            default -> action;
        };
    }

    private static String formatModerationResult(ModerationService.Result result, String label, String serverName) {
        String icon = result.ok ? "✅" : "❌";
        StringBuilder sb = new StringBuilder(icon).append(" **").append(label).append("**");
        if (result.target != null && !result.target.isEmpty()) {
            sb.append(" `").append(result.target).append("`");
        }
        sb.append(" on **").append(serverName).append("** — ").append(result.message);
        sb.append("\nBackend: `").append(result.backend).append("`");
        if (result.backendRecordId != null) {
            sb.append(" · Backend record: `#").append(result.backendRecordId).append("`");
        }
        return sb.toString();
    }

    private void postModerationAudit(String actorId, String actorTag, String label,
                                     ModerationService.Result result, String durationRaw) {
        try {
            String channelId = resolveModerationAuditChannel();
            if (channelId == null || channelId.isEmpty()) {
                Viscord.LOGGER.warn("[Discord] No moderation audit channel configured; audit embed skipped");
                return;
            }
            com.google.gson.JsonObject embed = new com.google.gson.JsonObject();
            embed.addProperty("title", (result.ok ? "🛡️ " : "⚠️ ") + label + " — "
                    + (result.target == null ? ViscordConfigToml.Server.NAME.get() : result.target));
            int color;
            if (!result.ok) color = 0xdc2626;
            else color = switch (result.action) {
                case "ban" -> 0xdc2626;
                case "kick" -> 0xef4444;
                case "mute" -> 0xf97316;
                case "unmute", "whitelist_add", "whitelist_remove" -> 0x22c55e;
                case "unban" -> 0x60a5fa;
                default -> 0x64748b;
            };
            embed.addProperty("color", color);
            com.google.gson.JsonArray fields = new com.google.gson.JsonArray();
            addModerationAuditField(fields, "Who", "<@" + actorId + "> (" + actorTag + ")", true);
            addModerationAuditField(fields, "Action", label, true);
            addModerationAuditField(fields, "Server", ViscordConfigToml.Server.NAME.get(), true);
            addModerationAuditField(fields, "Target", result.target == null ? "—" : result.target, true);
            addModerationAuditField(fields, "Reason", result.reason == null ? "—" : result.reason, false);
            addModerationAuditField(fields, "Result", (result.ok ? "✅ " : "❌ ") + result.message, false);
            addModerationAuditField(fields, "Backend", result.backend == null ? "—" : result.backend, true);
            addModerationAuditField(fields, "Backend record",
                    result.backendRecordId == null ? "—" : "#" + result.backendRecordId, true);
            if (durationRaw != null && !durationRaw.isBlank()) {
                addModerationAuditField(fields, "Duration", durationRaw, true);
            }
            embed.add("fields", fields);
            com.google.gson.JsonObject footer = new com.google.gson.JsonObject();
            footer.addProperty("text", "Viscord staff moderation audit");
            embed.add("footer", footer);
            discordPlatform.getBotClient().sendEmbed(channelId, embed).whenComplete((msg, error) -> {
                if (error != null) Viscord.LOGGER.error("[Discord] Failed to post moderation audit embed", error);
            });
        } catch (Exception e) {
            Viscord.LOGGER.error("[Discord] Failed to build moderation audit embed", e);
        }
    }

    private static void addModerationAuditField(com.google.gson.JsonArray fields, String name, String value, boolean inline) {
        com.google.gson.JsonObject field = new com.google.gson.JsonObject();
        field.addProperty("name", name);
        field.addProperty("value", value);
        field.addProperty("inline", inline);
        fields.add(field);
    }

    private String resolveModerationAuditChannel() {
        String configured = ViscordConfigToml.Moderation.AUDIT_CHANNEL_ID.get();
        if (configured != null && !configured.isBlank()) return configured.trim();
        String main = ViscordConfigToml.Discord.CHANNEL_ID.get();
        if (main == null) return null;
        for (String piece : main.split(",")) {
            if (!piece.trim().isEmpty()) return piece.trim();
        }
        return null;
    }

    private void respondEphemeral(SlashCommandInteraction interaction, String content) {
        try {
            interaction.createImmediateResponder()
                    .setContent(content)
                    .setFlags(MessageFlag.EPHEMERAL)
                    .respond()
                    .exceptionally(error -> {
                        Viscord.LOGGER.error("[Discord] Failed to respond to native /{} command", interaction.getCommandName(), error);
                        return null;
                    });
        } catch (Exception e) {
            Viscord.LOGGER.error("[Discord] Could not create native /{} response", interaction.getCommandName(), e);
        }
    }

    private void updateInteraction(InteractionOriginalResponseUpdater updater, String content) {
        updater.setContent(content).update().exceptionally(error -> {
            Viscord.LOGGER.error("[Discord] Failed to update native command response", error);
            return null;
        });
    }

    // =========================================================================
    // Incoming message handlers
    // =========================================================================

    private void onDiscordMessage(MessageCreateEvent event) {
        if (server == null) return;
        Message message = event.getMessage();
        String msgChannelId = message.getChannel().getIdAsString();
        String mainChannelId = ViscordConfigToml.Discord.CHANNEL_ID.get();
        String evtChannelId = ViscordConfigToml.Discord.Events.CHANNEL_ID.get();

        boolean isMainChannel = isInChannelList(mainChannelId, msgChannelId);
        boolean isEventChannel = evtChannelId != null && !evtChannelId.isEmpty()
            && isInChannelList(evtChannelId, msgChannelId);

        if (!isMainChannel && !isEventChannel) return;

        // Always block messages originating from this server (webhook ID, bot ID, or prefix match)
        // regardless of IGNORE_BOTS / IGNORE_WEBHOOKS / FILTER_BY_PREFIX settings.
        if (isSelfOriginated(message)) return;

        if (message.getContent().trim().equalsIgnoreCase("!list")) {
            handleTextListCommand(event); return;
        }
        if (message.getContent().startsWith("/link ")) {
            handleLinkCommand(event); return;
        }
        if (isEventChannel && !ViscordConfigToml.Filters.SHOW_OTHER_SERVER_EVENTS.get()) return;
        boolean trusted = isTrustedAuthor(message.getAuthor());
        if (!trusted && ViscordConfigToml.Filters.IGNORE_BOTS.get() && message.getAuthor().isBotUser()) return;
        if (!trusted && ViscordConfigToml.Filters.IGNORE_WEBHOOKS.get() && message.getAuthor().isWebhook()) return;

        String authorName = resolveAuthorName(message.getAuthor());
        String content = message.getContent();

        processDiscordMessageForMinecraft(event);

        if (bridge != null && ViscordConfigToml.Tridirectional.ENABLED.get()
                && ViscordConfigToml.Tridirectional.DISCORD_TO_FLUXER.get()) {
            bridge.discordToFluxer(authorName, content, message);
        }
    }

    private void onFluxerMessage(String username, String message, String avatarUrl) {
        if (server == null) return;

        // Echo suppression via bridge cache
        if (bridge != null && bridge.checkAndSuppressEcho(username, message)) return;

        // In "both" mode, cross-server messages are read from Discord only to avoid duplicates
        if (isBoth() && isOtherServerUsername(username)) return;

        // Handle !list command from Fluxer
        if (message.trim().equalsIgnoreCase("!list")) {
            handleFluxerListCommand();
            return;
        }

        if (ViscordConfigToml.Filters.FILTER_BY_PREFIX.get()) {
            String prefix = ViscordConfigToml.Server.PREFIX.get();
            if (prefix != null && !prefix.isEmpty() && username.startsWith(prefix)) return;
        }

        String converted = DiscordFormatter.convertDiscordToMinecraftFormatting(message);
        String rawFormat = ViscordConfigToml.Messages.DISCORD_TO_MINECRAFT.get()
            .replace("{username}", username).replace("{message}", converted);
        String formatted = rawFormat.replace("[Discord]", "[Fluxer]");

        Component component = toMinecraftComponentWithLinks(formatted);
        server.execute(() -> broadcastSystemMessageRespectingFilters(component));

        if (bridge != null && ViscordConfigToml.Tridirectional.ENABLED.get()
                && ViscordConfigToml.Tridirectional.FLUXER_TO_DISCORD.get()) {
            bridge.fluxerToDiscord(username, formatted, avatarUrl);
        }
    }

    // =========================================================================
    // Discord message → Minecraft processing (unchanged logic, same file)
    // =========================================================================

    private void processDiscordMessageForMinecraft(MessageCreateEvent event) {
        if (server == null) return;
        Message message = event.getMessage();
        String msgChannelId = message.getChannel().getIdAsString();
        String mainChannelId = ViscordConfigToml.Discord.CHANNEL_ID.get();
        String evtChannelId = ViscordConfigToml.Discord.Events.CHANNEL_ID.get();

        boolean isMainChannel = isInChannelList(mainChannelId, msgChannelId);
        boolean isEventChannel = evtChannelId != null && !evtChannelId.isEmpty()
            && isInChannelList(evtChannelId, msgChannelId);

        if (!isMainChannel && !isEventChannel) return;

        if (isEventChannel && !ViscordConfigToml.Filters.SHOW_OTHER_SERVER_EVENTS.get()) return;
        boolean trusted = isTrustedAuthor(message.getAuthor());
        if (!trusted && ViscordConfigToml.Filters.IGNORE_BOTS.get() && message.getAuthor().isBotUser()) return;
        if (!trusted && ViscordConfigToml.Filters.IGNORE_WEBHOOKS.get() && message.getAuthor().isWebhook()) return;

        if (ViscordConfigToml.Filters.FILTER_BY_PREFIX.get() && (message.getAuthor().isWebhook() || message.getAuthor().isBotUser())) {
            String serverPrefix = ViscordConfigToml.Server.PREFIX.get();
            if (serverPrefix != null && !serverPrefix.isEmpty()) {
                String authorName = message.getAuthor().getDisplayName();
                if (authorName.startsWith(serverPrefix)) return;
                String webhookFormat = ViscordConfigToml.Messages.WEBHOOK_USERNAME.get();
                if (webhookFormat != null && webhookFormat.contains("{prefix}")) {
                    String expectedStart = webhookFormat.split("\\{prefix\\}", 2)[0] + serverPrefix;
                    if (authorName.startsWith(expectedStart) || authorName.startsWith(serverPrefix)) return;
                }
            }
        }

        boolean isWebhook = message.getAuthor().isWebhook();
        String authorName = resolveAuthorName(message.getAuthor());
        String content = message.getContent();

        if (!message.getEmbeds().isEmpty()) {
            for (Embed embed : message.getEmbeds()) {
                if (advancementDetector.isAdvancementEmbed(embed)) { processAdvancementEmbed(embed, event); return; }
                if (eventDetector.isEventEmbed(embed)) { processEventEmbed(embed, event); return; }
                if (isPlayerListEmbed(embed)) { processPlayerListEmbed(embed, event); return; }
            }
        }

        if (content.isEmpty() && !message.getEmbeds().isEmpty()) {
            Embed embed = message.getEmbeds().get(0);
            MutableComponent converted = convertEmbedToMinecraftComponent(embed, event);
            if (converted != null) {
                StringBuilder embedContent = new StringBuilder();
                embed.getAuthor().ifPresent(a -> embedContent.append(a.getName()).append(" "));
                embed.getTitle().ifPresent(t -> {
                    String s = t.replaceAll("[^a-zA-Z ]", "").trim();
                    if (!s.equalsIgnoreCase("Player Joined") && !s.equalsIgnoreCase("Player Left")
                            && !s.equalsIgnoreCase("Player Died")) embedContent.append(t).append(" ");
                });
                embed.getDescription().ifPresent(d -> embedContent.append(d).append(" "));
                for (org.javacord.api.entity.message.embed.EmbedField field : embed.getFields()) {
                    String fn = field.getName();
                    if ((fn.equalsIgnoreCase("Server") || fn.equalsIgnoreCase("Message")) &&
                            !embed.getTitle().map(t -> t.contains("List") || t.contains("Status")).orElse(false) &&
                            !embed.getFooter().map(f -> f.getText().map(text -> text.contains("Player List")).orElse(false)).orElse(false))
                        continue;
                    embedContent.append("[").append(fn).append(": ").append(field.getValue()).append("] ");
                }
                content = embedContent.toString().trim();
            }
        }

        MutableComponent finalComponent = new TextComponent("");
        if (isWebhook) {
            String cleanedContent = content;
            if (content.startsWith(authorName + ": ")) cleanedContent = content.substring(authorName.length() + 2);
            else if (content.startsWith(authorName + " ")) cleanedContent = content.substring(authorName.length() + 1);
            cleanedContent = DiscordFormatter.convertDiscordToMinecraftFormatting(cleanedContent);

            String formattedMessage;
            if (authorName.startsWith("[") && authorName.contains("]")) {
                int end = authorName.indexOf("]");
                String prefix = authorName.substring(0, end + 1);
                String remaining = authorName.substring(end + 1).trim();
                String eventChanId = ViscordConfigToml.Discord.Events.CHANNEL_ID.get();
                boolean isEvt = eventChanId != null && !eventChanId.isEmpty() && eventChanId.equals(msgChannelId);
                if (isEvt || remaining.isEmpty() || remaining.toLowerCase().contains("server"))
                    formattedMessage = "§a" + prefix + " §f" + cleanedContent;
                else
                    formattedMessage = "§a" + prefix + " §f" + remaining + "§7: §f" + cleanedContent;
            } else {
                formattedMessage = "§a[Cross-Server] §f" + authorName + "§7: §f" + cleanedContent;
            }
            finalComponent.append(toMinecraftComponentWithLinks(formattedMessage));
        } else {
            String inviteUrl = ViscordConfigToml.Discord.INVITE_URL.get();
            String convertedContent = DiscordFormatter.convertDiscordToMinecraftFormatting(content);
            String rawFormat = ViscordConfigToml.Messages.DISCORD_TO_MINECRAFT.get()
                .replace("{username}", authorName).replace("{message}", convertedContent);

            if (rawFormat.contains("[Discord]") && inviteUrl != null && !inviteUrl.isEmpty()) {
                String[] parts = rawFormat.split("\\[Discord\\]", 2);
                if (parts.length > 0 && !parts[0].isEmpty())
                    finalComponent.append(toMinecraftComponentWithLinks(parts[0]));
                finalComponent.append(new TextComponent("[Discord]").setStyle(Style.EMPTY
                    .withColor(ChatFormatting.AQUA)
                    .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, inviteUrl))
                    .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                        new TextComponent("Click to join our Discord!")))));
                if (parts.length > 1 && !parts[1].isEmpty())
                    finalComponent.append(toMinecraftComponentWithLinks(parts[1]));
            } else {
                finalComponent.append(toMinecraftComponentWithLinks(rawFormat));
            }
        }

        server.execute(() -> broadcastSystemMessageRespectingFilters(finalComponent));
    }

    // =========================================================================
    // Embed processing (Discord → Minecraft)
    // =========================================================================

    private void processEventEmbed(Embed embed, MessageCreateEvent event) {
        try {
            EventData data = eventExtractor.extractFromEmbed(embed);
            String prefix = extractServerPrefixFromAuthor(event.getMessageAuthor().getDisplayName());
            MutableComponent comp = componentBuilder.buildEventMessage(data, prefix);
            if (server != null) server.execute(() -> broadcastEventMessageRespectingFilters(comp));
        } catch (ExtractionException e) {
            Viscord.LOGGER.warn("[Discord] Failed to extract event data: {}", e.getMessage());
            handleEmbedFallback(embed, event);
        } catch (Exception e) {
            Viscord.LOGGER.error("[Discord] Error processing event embed", e);
            handleEmbedFallback(embed, event);
        }
    }

    private void processAdvancementEmbed(Embed embed, MessageCreateEvent event) {
        try {
            AdvancementData data = advancementExtractor.extractFromEmbed(embed);
            String prefix = extractServerPrefixFromAuthor(event.getMessageAuthor().getDisplayName());
            MutableComponent comp = componentBuilder.buildAdvancementMessage(data, prefix);
            if (server != null) server.execute(() -> broadcastEventMessageRespectingFilters(comp));
        } catch (ExtractionException e) {
            Viscord.LOGGER.warn("[Discord] Failed to extract advancement data: {}", e.getMessage());
            handleEmbedFallback(embed, event);
        } catch (Exception e) {
            Viscord.LOGGER.error("[Discord] Error processing advancement embed", e);
            handleEmbedFallback(embed, event);
        }
    }

    private void handleEmbedFallback(Embed embed, MessageCreateEvent event) {
        try {
            MutableComponent comp = convertEmbedToMinecraftComponent(embed, event);
            if (comp != null && server != null) {
                server.execute(() -> broadcastEventMessageRespectingFilters(comp)); return;
            }
        } catch (Exception e) {
            Viscord.LOGGER.warn("[Discord] Embed conversion fallback failed: {}", e.getMessage());
        }
        try {
            Component fallback = MessageConverter.toMinecraft(event.getMessage());
            if (server != null) server.execute(() -> broadcastEventMessageRespectingFilters(fallback));
        } catch (Exception e) {
            Viscord.LOGGER.error("[Discord] All fallback strategies failed for embed", e);
        }
    }

    private MutableComponent convertEmbedToMinecraftComponent(Embed embed, MessageCreateEvent event) {
        if (embed == null) return null;
        try {
            StringBuilder content = new StringBuilder();
            embed.getAuthor().ifPresent(a -> { if (a.getName() != null && !a.getName().trim().isEmpty()) content.append(a.getName().trim()).append(" "); });
            embed.getTitle().ifPresent(t -> { if (!t.trim().isEmpty()) content.append(t.trim()).append(" "); });
            for (org.javacord.api.entity.message.embed.EmbedField field : embed.getFields()) {
                if (field.getName() != null && field.getValue() != null && !field.getName().trim().isEmpty() && !field.getValue().trim().isEmpty())
                    content.append("[").append(field.getName().trim()).append(": ").append(field.getValue().trim()).append("] ");
            }
            embed.getDescription().ifPresent(d -> { if (!d.trim().isEmpty()) content.append(d.trim()); });
            String text = content.toString().trim();
            if (text.isEmpty()) return null;
            String authorName = resolveAuthorName(event.getMessageAuthor());
            String formatted;
            if (authorName != null && authorName.startsWith("[") && authorName.contains("]")) {
                int end = authorName.indexOf("]");
                formatted = "§a" + authorName.substring(0, end + 1) + " §f" + text;
            } else {
                formatted = "§a[" + ViscordConfigToml.Server.PREFIX.get() + "] §f" + text;
            }
            return (MutableComponent) toMinecraftComponentWithLinks(formatted);
        } catch (Exception e) {
            Viscord.LOGGER.error("[Discord] Error converting embed to component: {}", e.getMessage());
            return null;
        }
    }

    private String extractServerPrefixFromAuthor(String authorName) {
        if (authorName == null) return "Cross-Server";
        if (authorName.startsWith("[")) {
            int end = authorName.indexOf("]");
            if (end > 1) return authorName.substring(1, end);
        }
        return "Cross-Server";
    }

    private Component toMinecraftComponentWithLinks(String text) {
        if (text == null || text.isEmpty()) return new TextComponent("");
        Matcher matcher = DISCORD_MARKDOWN_LINK.matcher(text);
        MutableComponent result = new TextComponent("");
        int lastEnd = 0;
        boolean hasLink = false;
        while (matcher.find()) {
            if (matcher.start() > lastEnd) result.append(new TextComponent(text.substring(lastEnd, matcher.start())));
            result.append(new TextComponent(matcher.group(1)).withStyle(style -> style
                .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, matcher.group(2)))
                .withUnderlined(true).withColor(ChatFormatting.AQUA)));
            lastEnd = matcher.end();
            hasLink = true;
        }
        if (lastEnd < text.length()) result.append(new TextComponent(text.substring(lastEnd)));
        return hasLink ? result : new TextComponent(text);
    }

    private void broadcastSystemMessageRespectingFilters(Component message) {
        if (server == null) return;
        for (ServerPlayer p : server.getPlayerList().getPlayers())
            if (!hasServerMessagesFiltered(p.getUUID())) p.sendMessage(message, net.minecraft.Util.NIL_UUID);
    }

    private void broadcastEventMessageRespectingFilters(Component message) {
        if (server == null) return;
        for (ServerPlayer p : server.getPlayerList().getPlayers())
            if (!hasEventsFiltered(p.getUUID())) p.sendMessage(message, net.minecraft.Util.NIL_UUID);
    }

    private void broadcastServerSystemMessageRespectingFilters(Component message) {
        if (server == null) return;
        for (ServerPlayer p : server.getPlayerList().getPlayers())
            if (!hasServerSystemMessagesFiltered(p.getUUID())) p.sendMessage(message, net.minecraft.Util.NIL_UUID);
    }

    // =========================================================================
    // Public API — Minecraft → Platform sending
    // =========================================================================

    public void sendMinecraftMessage(String username, String message) {
        sendChatMessage(username, message, null);
    }

    public void sendChatMessage(String username, String message, String uuid) {
        if (!running) return;
        String prefix = ViscordConfigToml.Server.PREFIX.get();
        String cleanUsername = DiscordFormatter.stripFormatting(username);
        String realUsername = cleanUsername;
        String resolvedUuid = uuid != null ? uuid.replace("-", "") : null;
        if (server != null) {
            ServerPlayer player = null;
            if (uuid != null && !uuid.isEmpty()) {
                try { player = server.getPlayerList().getPlayer(java.util.UUID.fromString(uuid)); }
                catch (IllegalArgumentException ignored) {}
            }
            if (player == null) player = server.getPlayerList().getPlayerByName(cleanUsername);
            if (player != null) {
                realUsername = player.getName().getString();
                resolvedUuid = player.getUUID().toString().replace("-", "");
            }
        }
        String formattedUsername = ViscordConfigToml.Messages.WEBHOOK_USERNAME.get()
            .replace("{prefix}", prefix).replace("{username}", cleanUsername);
        String avatarUrl = buildAvatarUrl(realUsername, resolvedUuid);
        String formattedMessage = DiscordFormatter.convertToDiscordFormatting(message);
        if (usesFluxer()) fluxerPlatform.sendChatMessage(formattedUsername, avatarUrl, formattedMessage);
        if (usesDiscord()) discordPlatform.sendChatMessage(formattedUsername, avatarUrl, formattedMessage);
    }

    // =========================================================================
    // Public API — Event embeds
    // =========================================================================

    public void sendStartupEmbed(String serverName) {
        if (usesFluxer()) {
            JsonObject embed = new JsonObject();
            EmbedFactory.createServerStatusEmbed("Server Online", "Server is now online", 0x43B581, serverName, "Viscord · Server Online").accept(embed);
            fluxerPlatform.sendEventEmbed(embed);
        }
        if (usesDiscord()) {
            discordPlatform.sendStartupEmbed(serverName);
        }
    }

    public CompletableFuture<org.javacord.api.entity.message.Message> sendShutdownEmbed(String serverName) {
        if (usesFluxer()) {
            JsonObject embed = new JsonObject();
            EmbedFactory.createServerStatusEmbed("Server Offline", "Server is shutting down", 0xF04747, serverName, "Viscord · Server Offline").accept(embed);
            fluxerPlatform.sendEventEmbed(embed);
        }
        if (usesDiscord()) {
            return discordPlatform.sendShutdownEmbed(serverName);
        }
        return CompletableFuture.completedFuture(null);
    }

    public void sendJoinEmbed(String username, String uuid) {
        if (!isRunning()) return;
        scheduleStatusUpdate(500);
        if (!ViscordConfigToml.Messages.Events.JOIN.get()) return;
        String avatarUrl = buildAvatarUrl(username, uuid != null ? uuid.replace("-", "") : null);
        if (usesFluxer()) {
            JsonObject embed = new JsonObject();
            EmbedFactory.createPlayerEventEmbed("Player Joined", username + " joined the game", 0x5865F2, username, ViscordConfigToml.Server.NAME.get(), "Viscord · Player Join", avatarUrl).accept(embed);
            fluxerPlatform.sendEventEmbed(embed);
        }
        if (usesDiscord()) {
            discordPlatform.sendJoinEmbed(username, avatarUrl);
        }
    }

    public void sendLeaveEmbed(String username, String uuid) {
        if (!isRunning()) return;
        scheduleStatusUpdate(500);
        if (!ViscordConfigToml.Messages.Events.LEAVE.get()) return;
        String avatarUrl = buildAvatarUrl(username, uuid != null ? uuid.replace("-", "") : null);
        if (usesFluxer()) {
            JsonObject embed = new JsonObject();
            EmbedFactory.createPlayerEventEmbed("Player Left", username + " left the game", 0x99AAB5, username, ViscordConfigToml.Server.NAME.get(), "Viscord · Player Leave", avatarUrl).accept(embed);
            fluxerPlatform.sendEventEmbed(embed);
        }
        if (usesDiscord()) {
            discordPlatform.sendLeaveEmbed(username, avatarUrl);
        }
    }

    public void sendJoinEmbed(String username) { sendJoinEmbed(username, null); }
    public void sendLeaveEmbed(String username) { sendLeaveEmbed(username, null); }

    public void sendDeathEmbed(String message) {
        if (!ViscordConfigToml.Messages.Events.DEATH.get() || !isRunning()) return;
        if (usesFluxer()) {
            JsonObject embed = new JsonObject();
            embed.addProperty("title", "Player Died");
            embed.addProperty("description", message);
            embed.addProperty("color", 0xF04747);
            JsonObject footer = new JsonObject();
            footer.addProperty("text", "Viscord · Player Death");
            embed.add("footer", footer);
            fluxerPlatform.sendEventEmbed(embed);
        }
        if (usesDiscord())
            discordPlatform.sendDeathEmbed(message);
    }

    public void sendAdvancementEmbed(String username, String title, String desc) {
        if (!ViscordConfigToml.Messages.Events.ADVANCEMENT.get() || !isRunning()) return;
        long now = System.currentTimeMillis();
        String key = username + ":" + title;
        synchronized (recentAdvancements) {
            Long prev = recentAdvancements.get(key);
            if (prev != null && now - prev < 5000) return; // deduped
            recentAdvancements.put(key, now);
        }
        if (usesFluxer()) {
            JsonObject embed = new JsonObject();
            EmbedFactory.createAdvancementEmbed("\uD83C\uDFC6", 0xFAA61A, username, title, desc).accept(embed);
            fluxerPlatform.sendEventEmbed(embed);
        }
        if (usesDiscord())
            discordPlatform.sendAdvancementEmbed(username, title, desc);
    }

    public void sendServerStatusMessage(String title, String description, int color) {
        if (usesDiscord()) discordPlatform.sendServerStatusMessage(title, description, color);
    }

    // =========================================================================
    // Public API — Status
    // =========================================================================

    public void updateBotStatus() {
        if (server == null || !ViscordConfigToml.BotStatus.ENABLED.get()) return;
        Viscord.executeAsync(() -> {
            if (discordPlatform.isConnected()) discordPlatform.pushStatus();
            if (fluxerPlatform.isConnected()) fluxerPlatform.pushStatus();
        });
    }

    public void updateStatus() { updateBotStatus(); }

    public void scheduleStatusUpdate(int delayMs) {
        if (server == null || !ViscordConfigToml.BotStatus.ENABLED.get()) return;
        // Coalesce bursts (e.g. mass-join) into a single update
        if (!statusUpdatePending.compareAndSet(false, true)) return;
        boolean scheduled = Viscord.scheduleAsync(() -> {
            statusUpdatePending.set(false);
            updateBotStatus();
        }, delayMs);
        if (!scheduled) statusUpdatePending.set(false);
    }

    // =========================================================================
    // Public API — State
    // =========================================================================

    public boolean isRunning() {
        if (!running) return false;
        if (isFluxer()) return true;
        if (isBoth() || ViscordConfigToml.Tridirectional.ENABLED.get()) {
            return discordPlatform.isConnected() || fluxerPlatform.isConnected();
        }
        return discordPlatform.isConnected();
    }

    private boolean isFluxer() {
        return "fluxer".equalsIgnoreCase(ViscordConfigToml.General.PLATFORM.get());
    }

    private boolean isBoth() {
        return "both".equalsIgnoreCase(ViscordConfigToml.General.PLATFORM.get());
    }

    private boolean usesFluxer() {
        return isFluxer() || isBoth() || ViscordConfigToml.Tridirectional.ENABLED.get();
    }

    private boolean usesDiscord() {
        return !isFluxer() || ViscordConfigToml.Tridirectional.ENABLED.get();
    }

    // =========================================================================
    // Player Preferences
    // =========================================================================

    public void setServerSystemMessagesFiltered(UUID uuid, boolean filtered) {
        if (playerPreferences != null) playerPreferences.setServerSystemMessagesFiltered(uuid, filtered);
    }
    public boolean hasServerSystemMessagesFiltered(UUID uuid) {
        return playerPreferences != null && playerPreferences.hasServerSystemMessagesFiltered(uuid);
    }
    public void setServerMessagesFiltered(UUID uuid, boolean filtered) {
        if (playerPreferences != null) playerPreferences.setServerMessagesFiltered(uuid, filtered);
    }
    public boolean hasServerMessagesFiltered(UUID uuid) {
        return playerPreferences != null && playerPreferences.hasServerMessagesFiltered(uuid);
    }
    public void setEventsFiltered(UUID uuid, boolean filtered) {
        if (playerPreferences != null) playerPreferences.setEventsFiltered(uuid, filtered);
    }
    public boolean hasEventsFiltered(UUID uuid) {
        return playerPreferences != null && playerPreferences.hasEventsFiltered(uuid);
    }

    // =========================================================================
    // Account Linking
    // =========================================================================

    public String generateLinkCode(ServerPlayer player) {
        if (linkedAccountsManager == null || !ViscordConfigToml.AccountLinking.ENABLED.get() || !running) return null;
        if (linkedAccountsManager.isLinked(player.getUUID())) return null;
        return linkedAccountsManager.generateLinkCode(player.getUUID(), player.getName().getString());
    }

    public LinkedAccountsManager.LinkedAccount getLinkedAccount(UUID uuid) {
        return linkedAccountsManager == null ? null : linkedAccountsManager.getByMinecraft(uuid);
    }

    public boolean unlinkAccount(UUID uuid) {
        return linkedAccountsManager != null && linkedAccountsManager.unlinkMinecraft(uuid);
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private String buildAvatarUrl(String username, String uuidNoDashes) {
        String skinRestorerAvatarUrl = SkinRestorerAvatarResolver.resolve(uuidNoDashes);
        if (skinRestorerAvatarUrl != null) {
            return skinRestorerAvatarUrl;
        }

        String template = ViscordConfigToml.Server.AVATAR_URL.get();
        if (template == null || template.isEmpty()) {
            // Fallback to minotar if config is empty (backward compat)
            String identifier = (uuidNoDashes != null && !uuidNoDashes.isEmpty()) ? uuidNoDashes : username;
            return "https://minotar.net/armor/bust/" + identifier + "/100.png";
        }
        String result = template;
        if (uuidNoDashes != null && !uuidNoDashes.isEmpty()) {
            result = result.replace("{uuid}", uuidNoDashes);
        } else {
            result = result.replace("{uuid}", username);
        }
        result = result.replace("{username}", username);
        return result;
    }

    private boolean isOtherServerUsername(String username) {
        if (username == null || !username.startsWith("[")) return false;
        int end = username.indexOf("]");
        if (end < 1) return false;
        String foundPrefix = username.substring(0, end + 1);
        String myPrefix = ViscordConfigToml.Server.PREFIX.get();
        return myPrefix != null && !foundPrefix.equalsIgnoreCase(myPrefix);
    }

    /** Returns true if channelId is contained in a comma-separated config value. */
    private static boolean isInChannelList(String configValue, String channelId) {
        if (configValue == null || configValue.isEmpty() || channelId == null) return false;
        for (String id : configValue.split(",")) {
            if (id.trim().equals(channelId)) return true;
        }
        return false;
    }

    /**
     * Returns true if this message was sent by this server's own bot or webhook,
     * blocking it unconditionally to prevent Minecraft→Discord→Minecraft echo loops.
     * Checks webhook ID (extracted from webhook URL), bot ID, and server prefix pattern.
     */
    private boolean isSelfOriginated(Message message) {
        org.javacord.api.entity.message.MessageAuthor author = message.getAuthor();

        // Regular user messages are never self-originated — only bots and webhooks are checked
        if (!author.isWebhook() && !author.isBotUser()) return false;

        // Webhook ID check — matches only our configured webhook, not arbitrary webhooks
        if (author.isWebhook()) {
            String webhookUrl = ViscordConfigToml.Discord.WEBHOOK_URL.get();
            String webhookId = extractWebhookId(webhookUrl);
            if (webhookId != null && webhookId.equals(author.getIdAsString())) return true;
        }

        // Bot ID check — bot's own user ID (complements BotClient's isYourself() guard)
        if (author.isBotUser()) {
            String botId = discordPlatform.getBotUserId();
            if (botId != null && botId.equals(author.getIdAsString())) return true;
        }

        // Prefix check — applies to both bots and webhooks sent by this server
        String serverPrefix = ViscordConfigToml.Server.PREFIX.get();
        if (serverPrefix != null && !serverPrefix.isEmpty()) {
            String authorName = author.getDisplayName();
            String webhookFormat = ViscordConfigToml.Messages.WEBHOOK_USERNAME.get();
            if (webhookFormat != null && webhookFormat.contains("{prefix}")) {
                String expectedStart = webhookFormat.split("\\{prefix\\}", 2)[0] + serverPrefix;
                if (authorName.startsWith(expectedStart)) return true;
            }
            if (authorName.startsWith(serverPrefix)) return true;
        }

        return false;
    }

    /** Extracts the numeric webhook ID from a Discord webhook URL. */
    private static String extractWebhookId(String webhookUrl) {
        if (webhookUrl == null || webhookUrl.isEmpty()) return null;
        String[] parts = webhookUrl.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if ("webhooks".equals(parts[i]) && parts[i + 1].matches("\\d+")) {
                return parts[i + 1];
            }
        }
        return null;
    }

    /**
     * Returns true if this author should bypass ignoreBots/ignoreWebhooks filters.
     * Matches against the trusted_bot_ids config by Discord user/webhook ID.
     */
    private static String resolveAuthorName(org.javacord.api.entity.message.MessageAuthor author) {
        if (!ViscordConfigToml.Messages.USE_DISPLAY_NAME.get()) {
            return author.getName();
        }
        return author.getDisplayName();
    }

    private static boolean isTrustedAuthor(org.javacord.api.entity.message.MessageAuthor author) {
        String trusted = ViscordConfigToml.Filters.TRUSTED_BOT_IDS.get();
        if (trusted == null || trusted.isEmpty()) return false;
        String authorId = author.getIdAsString();
        for (String id : trusted.split(",")) {
            if (id.trim().equals(authorId)) return true;
        }
        return false;
    }

    private boolean isPlayerListEmbed(Embed embed) {
        return embed.getFooter().map(f -> f.getText().map(t -> t.contains("Player List")).orElse(false)).orElse(false)
            || embed.getTitle().map(t -> t.contains("List") || t.contains("Status")).orElse(false);
    }

    private void processPlayerListEmbed(Embed embed, MessageCreateEvent event) {
        try {
            String authorName = resolveAuthorName(event.getMessageAuthor());
            String serverPrefix = extractServerPrefixFromAuthor(authorName);

            StringBuilder sb = new StringBuilder();
            sb.append("§a[").append(serverPrefix).append("] §7Players online: ");

            boolean hasPlayers = false;
            for (org.javacord.api.entity.message.embed.EmbedField field : embed.getFields()) {
                String fieldName = field.getName();
                if (fieldName != null && fieldName.toLowerCase().startsWith("players")) {
                    String value = field.getValue();
                    if (value != null && !value.isEmpty()) {
                        String names = value.replace("• ", "").replace("\n", ", ").replaceAll(", $", "").trim();
                        sb.append("§f").append(names);
                        hasPlayers = true;
                    }
                }
            }

            if (!hasPlayers) {
                embed.getDescription().ifPresent(d -> {
                    if (!d.trim().isEmpty()) sb.append("§7").append(d.trim());
                });
                if (sb.toString().endsWith("online: ")) sb.append("§7No players online");
            }

            Component comp = toMinecraftComponentWithLinks(sb.toString());
            if (server != null) server.execute(() -> broadcastSystemMessageRespectingFilters(comp));
        } catch (Exception e) {
            Viscord.LOGGER.warn("[Discord] Failed to format player list embed: {}", e.getMessage());
            handleEmbedFallback(embed, event);
        }
    }

    private void handleTextListCommand(MessageCreateEvent event) {
        if (server == null) return;
        String discordId = event.getMessageAuthor().getIdAsString();
        if (!rateLimiter.tryConsume(DiscordCommandRateLimiter.Command.LIST, discordId)) return;
        server.execute(() -> {
            try {
                java.util.List<net.minecraft.server.level.ServerPlayer> players = server.getPlayerList().getPlayers();
                int online = players.size();
                int max = server.getPlayerList().getMaxPlayers();
                org.javacord.api.entity.message.embed.EmbedBuilder embed =
                    new org.javacord.api.entity.message.embed.EmbedBuilder()
                        .setTitle("\uD83D\uDCCB " + ViscordConfigToml.Server.NAME.get())
                        .setColor(java.awt.Color.GREEN)
                        .setFooter("Viscord \u00B7 Player List");
                if (online == 0) {
                    embed.setDescription("No players are currently online.");
                } else {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < players.size(); i++) {
                        if (i > 0) sb.append("\n");
                        sb.append("\u2022 ").append(players.get(i).getName().getString());
                    }
                    embed.addField("Players " + online + "/" + max, sb.toString(), false);
                }
                Viscord.executeAsync(() -> event.getChannel().sendMessage(embed)
                    .exceptionally(t -> { Viscord.LOGGER.error("[Discord] Failed to send !list embed", t); return null; }));
            } catch (Exception e) {
                Viscord.LOGGER.error("[Discord] Error handling !list command", e);
            }
        });
    }

    /** Handles !list command received from Fluxer -- sends player list back to Fluxer event channel. */
    private void handleFluxerListCommand() {
        if (server == null) return;
        // Fluxer's onFluxerMessage signature does not surface a stable per-user id; bucket all
        // Fluxer !list calls into a shared "fluxer" key so the global cap still applies.
        if (!rateLimiter.tryConsume(DiscordCommandRateLimiter.Command.LIST, "fluxer")) return;
        server.execute(() -> {
            try {
                java.util.List<net.minecraft.server.level.ServerPlayer> players = server.getPlayerList().getPlayers();
                int online = players.size();
                int max = server.getPlayerList().getMaxPlayers();
                StringBuilder sb = new StringBuilder();
                sb.append("\uD83D\uDCCB **").append(ViscordConfigToml.Server.NAME.get()).append("** -- Players ")
                  .append(online).append("/").append(max).append("\n");
                if (online == 0) {
                    sb.append("No players are currently online.");
                } else {
                    for (net.minecraft.server.level.ServerPlayer p : players) {
                        sb.append("\u2022 ").append(p.getName().getString()).append("\n");
                    }
                }
                fluxerPlatform.sendEventMessage(sb.toString().trim());
            } catch (Exception e) {
                Viscord.LOGGER.error("[Fluxer] Error handling !list command", e);
            }
        });
    }

    private void handleLinkCommand(MessageCreateEvent event) {
        try {
            if (!ViscordConfigToml.AccountLinking.ENABLED.get()) {
                event.getChannel().sendMessage("\u274c Account linking is disabled."); return;
            }
            String discordId = event.getMessageAuthor().getIdAsString();

            // Rate limit BEFORE doing any work (defends against brute force of 6-digit code).
            // Silent on hit: replying would let an attacker measure the limit window and pace around it,
            // and would also spam the channel under attack. Log line emitted at debug level only.
            if (!rateLimiter.tryConsume(DiscordCommandRateLimiter.Command.LINK, discordId)) {
                return;
            }

            String content = event.getMessage().getContent().trim();
            String[] parts = content.split(" ", 2);
            if (parts.length < 2) {
                event.getChannel().sendMessage("\u274c Usage: `/link <code>`"); return;
            }
            if (linkedAccountsManager == null) {
                event.getChannel().sendMessage("\u274c Account linking system is not available."); return;
            }
            String code = parts[1].trim();

            // Strict pre-validation: 6 ASCII digits. Reject anything else with a single generic
            // error so we don't help an attacker enumerate (e.g. "too short" vs "invalid code").
            if (!LINK_CODE_FORMAT.matcher(code).matches()) {
                event.getChannel().sendMessage("\u274c Invalid link code. Use `/link <6-digit code>`.");
                return;
            }

            String discordUsername = event.getMessageAuthor().getDisplayName();
            LinkedAccountsManager.LinkResult result = linkedAccountsManager.verifyAndLink(code, discordId, discordUsername);
            event.getChannel().sendMessage(result.success ? "\u2705 " + result.message : "\u274c " + result.message);
        } catch (Exception e) {
            Viscord.LOGGER.error("[Discord] Error handling /link command", e);
            event.getChannel().sendMessage("\u274c An error occurred while processing your link request.");
        }
    }
}
