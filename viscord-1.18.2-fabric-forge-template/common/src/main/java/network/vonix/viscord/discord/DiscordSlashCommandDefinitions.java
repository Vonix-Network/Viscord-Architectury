package network.vonix.viscord.discord;

import org.javacord.api.entity.permission.PermissionType;
import org.javacord.api.interaction.SlashCommandBuilder;
import org.javacord.api.interaction.SlashCommandOption;
import org.javacord.api.interaction.SlashCommandOptionBuilder;
import org.javacord.api.interaction.SlashCommandOptionType;

import java.util.EnumSet;
import java.util.List;

/**
 * Native Discord application-command contract owned by Viscord.
 *
 * <p>The definitions are deliberately small and explicit. Registration is
 * server-scoped and updates only commands owned by this Discord application;
 * it never bulk-overwrites unrelated applications' commands.</p>
 */
public final class DiscordSlashCommandDefinitions {
    public static final String LINK = "link";
    public static final String LIST = "list";
    public static final String HOME = "home";
    public static final String HELP = "help";
    public static final String STATUS = "status";
    public static final String PLAYERS = "players";
    public static final String KICK = "kick";
    public static final String BAN = "ban";
    public static final String UNBAN = "unban";
    public static final String MUTE = "mute";
    public static final String UNMUTE = "unmute";
    public static final String WHITELIST = "whitelist";

    private DiscordSlashCommandDefinitions() {
    }

    /** Discord-side visibility hint. The handler enforces the real tier. */
    public enum Tier {
        /** Visible to everyone in the guild. */
        EVERYONE,
        /** Visible to members with Manage Messages, administrators, and guild owner. */
        STAFF,
        /** Visible to Discord administrators and guild owner. */
        ADMIN
    }

    public record Definition(
            String name,
            String description,
            List<SlashCommandOption> options,
            Tier tier) {

        /** Backwards-compatible view used by older callers/tests. */
        public boolean administratorOnly() {
            return tier == Tier.ADMIN;
        }
    }

    private static SlashCommandOption option(String name, String description, boolean required,
                                             SlashCommandOptionType type, long minLength, long maxLength) {
        SlashCommandOptionBuilder b = new SlashCommandOptionBuilder()
                .setType(type)
                .setName(name)
                .setDescription(description)
                .setRequired(required);
        if (minLength > 0) b.setMinLength(minLength);
        if (maxLength > 0) b.setMaxLength(maxLength);
        return b.build();
    }

    private static SlashCommandOption playerOption() {
        return option("player", "Minecraft player name", true, SlashCommandOptionType.STRING, 1, 32);
    }

    private static SlashCommandOption reasonOption(boolean required) {
        return option("reason", required ? "Audit-logged reason" : "Audit-logged reason (optional)",
                required, SlashCommandOptionType.STRING, 1, 256);
    }

    private static SlashCommandOption durationOption() {
        return option("duration", "Optional: 1h, 12h, 7d, 2w, 1mo, perm (default perm)",
                false, SlashCommandOptionType.STRING, 1, 32);
    }

    private static SlashCommandOption sub(String name, String description, List<SlashCommandOption> options) {
        SlashCommandOptionBuilder b = new SlashCommandOptionBuilder()
                .setType(SlashCommandOptionType.SUB_COMMAND)
                .setName(name)
                .setDescription(description);
        b.setOptions(options);
        return b.build();
    }

    public static List<Definition> all() {
        SlashCommandOption whitelistAddPlayer = playerOption();
        SlashCommandOption whitelistAddReason = reasonOption(false);
        SlashCommandOption whitelistRemovePlayer = playerOption();
        SlashCommandOption whitelistRemoveReason = reasonOption(false);
        return List.of(
                new Definition(
                        LINK,
                        "Link your Discord account to your Minecraft account",
                        List.of(new SlashCommandOptionBuilder()
                                .setType(SlashCommandOptionType.STRING)
                                .setName("code")
                                .setDescription("The six-digit code shown by /viscord discord link")
                                .setRequired(true)
                                .setMinLength(6)
                                .setMaxLength(6)
                                .build()),
                        Tier.EVERYONE),
                new Definition(
                        LIST,
                        "Show the players currently online",
                        List.of(),
                        Tier.EVERYONE),
                new Definition(
                        HOME,
                        "Safely send your linked Minecraft player to a named home",
                        List.of(new SlashCommandOptionBuilder()
                                .setType(SlashCommandOptionType.STRING)
                                .setName("name")
                                .setDescription("Home name, such as home")
                                .setRequired(true)
                                .setMinLength(1)
                                .setMaxLength(32)
                                .build()),
                        Tier.EVERYONE),
                new Definition(
                        HELP,
                        "Show Viscord Discord commands",
                        List.of(),
                        Tier.EVERYONE),
                new Definition(
                        STATUS,
                        "Show Viscord and Minecraft server status",
                        List.of(),
                        Tier.STAFF),
                new Definition(
                        PLAYERS,
                        "Staff: list players online on this server",
                        List.of(),
                        Tier.STAFF),
                new Definition(
                        KICK,
                        "Staff: kick a player from this server",
                        List.of(playerOption(), reasonOption(true)),
                        Tier.ADMIN),
                new Definition(
                        BAN,
                        "Staff: ban a player from this server (confirmation required)",
                        List.of(playerOption(), reasonOption(true), durationOption()),
                        Tier.ADMIN),
                new Definition(
                        UNBAN,
                        "Staff: lift a player's active ban",
                        List.of(playerOption(), reasonOption(false)),
                        Tier.ADMIN),
                new Definition(
                        MUTE,
                        "Staff: mute a player on this server",
                        List.of(playerOption(), reasonOption(true), durationOption()),
                        Tier.ADMIN),
                new Definition(
                        UNMUTE,
                        "Staff: lift a player's active mute",
                        List.of(playerOption(), reasonOption(false)),
                        Tier.ADMIN),
                new Definition(
                        WHITELIST,
                        "Staff: add or remove a player from the whitelist",
                        List.of(
                                sub("add", "Whitelist a player", List.of(whitelistAddPlayer, whitelistAddReason)),
                                sub("remove", "Remove a player from the whitelist",
                                        List.of(whitelistRemovePlayer, whitelistRemoveReason))),
                        Tier.ADMIN)
        );
    }

    public static SlashCommandBuilder builder(Definition definition) {
        SlashCommandBuilder builder = new SlashCommandBuilder()
                .setName(definition.name())
                .setDescription(definition.description())
                .setOptions(definition.options())
                .setEnabledInDms(false);

        switch (definition.tier()) {
            case ADMIN -> builder.setDefaultEnabledForPermissions(EnumSet.of(PermissionType.ADMINISTRATOR));
            case STAFF -> builder.setDefaultEnabledForPermissions(EnumSet.of(PermissionType.MANAGE_MESSAGES));
            case EVERYONE -> builder.setDefaultEnabledForEveryone();
        }
        return builder;
    }
}
