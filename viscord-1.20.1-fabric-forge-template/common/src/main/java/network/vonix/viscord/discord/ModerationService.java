package network.vonix.viscord.discord;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * In-server Minecraft moderation executor for Viscord's native Discord
 * commands. Typed actions only — no raw console passthrough — validated here
 * as well as in the Discord command layer.
 *
 * <p>Backend detection order (per server, at Viscord initialization):</p>
 * <ol>
 *   <li><b>vsu</b> — Vonix Server Utilities present: bans, kicks, mutes and
 *       revocations go through VSU's own {@code PunishmentService} so VSU's
 *       {@code punishments} table holds the record; the record is verified on
 *       VSU's database executor before success is reported.</li>
 *   <li><b>ftb_essentials</b> — FTB Essentials registered under the
 *       {@code /ftbessentials} namespace: mute/unmute use those commands;
 *       ban/kick/unban/whitelist use vanilla commands.</li>
 *   <li><b>essentials_commands</b> — any Essentials-style top-level
 *       {@code mute}/{@code unmute} command (FTB Essentials default
 *       registration or a similar mod): same mapping.</li>
 *   <li><b>vanilla</b> — vanilla {@code /ban}, {@code /kick}, {@code /pardon},
 *       {@code /whitelist add|remove}; mute/unmute report unsupported.</li>
 * </ol>
 */
public final class ModerationService {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]{1,32}");
    private static final long MAX_DURATION_SECONDS = 10L * 365 * 24 * 3600;

    private static final List<String> ACTIONS = List.of(
            "kick", "ban", "unban", "mute", "unmute",
            "whitelist_add", "whitelist_remove");

    private static volatile boolean detected = false;
    private static volatile String backend = "vanilla";
    private static volatile List<String> capabilities = List.of();
    private static volatile boolean timedBan = false;
    private static volatile boolean timedMute = false;
    private static volatile long startedMs = System.currentTimeMillis();

    /* VSU reflection handles (loaded only when VSU is present). */
    private static Class<?> vsuService;
    private static Class<?> vsuRepo;
    private static Class<?> vsuType;
    private static Method vsuDbAsyncM;
    private static Method vsuBan;
    private static Method vsuMute;
    private static Method vsuKick;
    private static Method vsuUnban;
    private static Method vsuUnmute;
    private static Method vsuFindActive;
    private static Method vsuHistory;

    private ModerationService() {}

    /* ============================================================ results */

    public static final class Result {
        public final boolean ok;
        public final String action;
        public final String target;
        public final String reason;
        public final String backend;
        public final String message;
        public final boolean changed;
        public final Long backendRecordId;

        public Result(boolean ok, String action, String target, String reason,
                       String backend, String message, boolean changed, Long backendRecordId) {
            this.ok = ok;
            this.action = action;
            this.target = target;
            this.reason = reason;
            this.backend = backend;
            this.message = message;
            this.changed = changed;
            this.backendRecordId = backendRecordId;
        }
    }

    public interface Callback {
        void done(Result result);
    }

    public static Result fail(String action, String message) {
        return new Result(false, action, null, null, backend, message, false, null);
    }

    /* ============================================================ lifecycle */

    public static synchronized void detect(MinecraftServer server) {
        detected = false;
        startedMs = System.currentTimeMillis();
        if (loadVsu()) {
            backend = "vsu";
            capabilities = List.of("kick", "ban", "unban", "mute", "unmute",
                    "whitelist_add", "whitelist_remove", "players", "status");
            timedBan = true;
            timedMute = true;
        } else {
            boolean ftbNamespace = hasCommand(server, "ftbessentials", "mute");
            boolean topLevelMute = hasTop(server, "mute");
            if (ftbNamespace || topLevelMute) {
                backend = ftbNamespace ? "ftb_essentials" : "essentials_commands";
                capabilities = List.of("kick", "ban", "unban", "mute", "unmute",
                        "whitelist_add", "whitelist_remove", "players", "status");
                timedBan = false;
                timedMute = true;
            } else {
                backend = "vanilla";
                capabilities = List.of("kick", "ban", "unban",
                        "whitelist_add", "whitelist_remove", "players", "status");
                timedBan = false;
                timedMute = false;
            }
        }
        detected = true;
        org.apache.logging.log4j.Logger log = network.vonix.viscord.Viscord.LOGGER;
        log.info("[Viscord] Moderation backend={} capabilities={}", backend, capabilities);
    }

    private static void ensureDetected(MinecraftServer server) {
        if (!detected) detect(server);
    }

    public static String backendId() {
        return backend;
    }

    public static List<String> capabilities() {
        return capabilities;
    }

    public static boolean timedBan() {
        return timedBan;
    }

    public static boolean timedMute() {
        return timedMute;
    }

    public static String capabilitiesString() {
        return String.join(", ", capabilities);
    }

    /** Build the staff-channel audit embed for one moderation action. */
    public static com.google.gson.JsonObject buildAuditEmbed(String label, String serverName,
                                                             String actorId, String actorTag, String target,
                                                             String reason, String durationRaw, Result result) {
        com.google.gson.JsonObject embed = new com.google.gson.JsonObject();
        embed.addProperty("title", (result.ok ? "🛡️ " : "⚠️ ") + label + " — "
                + (target == null ? serverName : target));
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
        addAuditField(fields, "Who", "<@" + actorId + "> (" + actorTag + ")", true);
        addAuditField(fields, "Action", label, true);
        addAuditField(fields, "Server", serverName, true);
        addAuditField(fields, "Target", target == null ? "—" : target, true);
        addAuditField(fields, "Reason", reason == null ? "—" : reason, false);
        addAuditField(fields, "Result", (result.ok ? "✅ " : "❌ ") + result.message, false);
        addAuditField(fields, "Backend", result.backend == null ? "—" : result.backend, true);
        addAuditField(fields, "Backend record",
                result.backendRecordId == null ? "—" : "#" + result.backendRecordId, true);
        if (durationRaw != null && !durationRaw.isBlank()) {
            addAuditField(fields, "Duration", durationRaw, true);
        }
        embed.add("fields", fields);
        com.google.gson.JsonObject footer = new com.google.gson.JsonObject();
        footer.addProperty("text", "Viscord staff moderation audit");
        embed.add("footer", footer);
        return embed;
    }

    private static void addAuditField(com.google.gson.JsonArray fields, String name, String value, boolean inline) {
        com.google.gson.JsonObject field = new com.google.gson.JsonObject();
        field.addProperty("name", name);
        field.addProperty("value", value);
        field.addProperty("inline", inline);
        fields.add(field);
    }

    /** Pure role-tier decision (shared by all commands; unit-tested). */
    public static boolean tierAllowed(boolean adminOnly, boolean isOwner, boolean isAdmin,
                                      boolean manageMessages, boolean inStaffRole, boolean inAdminRole) {
        if (isOwner || isAdmin) return true;
        if (inAdminRole) return true;
        if (!adminOnly && (manageMessages || inStaffRole)) return true;
        return false;
    }

    /* ============================================================ public API */

    /** Validate a Discord-style duration string. Returns seconds, or null for permanent. */
    public static Long parseDurationSeconds(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty() || s.equals("perm") || s.equals("permanent") || s.equals("none") || s.equals("never")) {
            return null;
        }
        long total = 0;
        String rest = s;
        while (!rest.isEmpty()) {
            int digits = 0;
            while (digits < rest.length() && Character.isDigit(rest.charAt(digits))) digits++;
            if (digits == 0) throw new IllegalArgumentException("Invalid duration: " + raw);
            long value = Long.parseLong(rest.substring(0, digits));
            if (value <= 0) throw new IllegalArgumentException("Duration must be positive.");
            rest = rest.substring(digits);
            int letters = 0;
            while (letters < rest.length() && Character.isLetter(rest.charAt(letters))) letters++;
            if (letters == 0) throw new IllegalArgumentException("Duration is missing a unit: " + raw);
            String unit = rest.substring(0, letters);
            rest = rest.substring(letters);
            long mul = switch (unit) {
                case "s" -> 1L;
                case "m" -> 60L;
                case "h" -> 3600L;
                case "d" -> 86400L;
                case "w" -> 7L * 86400L;
                case "mo" -> 30L * 86400L;
                case "y" -> 365L * 86400L;
                default -> throw new IllegalArgumentException("Unknown duration unit: " + unit);
            };
            total = Math.addExact(total, Math.multiplyExact(value, mul));
            if (total > MAX_DURATION_SECONDS) throw new IllegalArgumentException("Duration exceeds 10 years.");
        }
        if (total <= 0) throw new IllegalArgumentException("Duration must be positive.");
        return total;
    }

    public static void execute(MinecraftServer server, String actionRaw, String targetRaw,
                               String reasonRaw, String durationRaw, String actorName,
                               Callback callback) {
        String action = actionRaw == null ? "" : actionRaw.trim().toLowerCase(Locale.ROOT);
        if (server == null) {
            callback.done(fail(action, "Minecraft server is not ready."));
            return;
        }
        try {
            server.execute(() -> dispatch(server, action, targetRaw, reasonRaw, durationRaw, actorName, callback));
        } catch (Throwable t) {
            callback.done(fail(action, "Server is stopping."));
        }
    }

    private static void dispatch(MinecraftServer server, String action, String targetRaw,
                                 String reasonRaw, String durationRaw, String actorName,
                                 Callback callback) {
        ensureDetected(server);
        if (!ACTIONS.contains(action)) {
            callback.done(fail(action, "Unsupported action."));
            return;
        }
        String target = targetRaw == null ? "" : targetRaw.trim();
        if (!NAME.matcher(target).matches()) {
            callback.done(fail(action, "Player name must be 1-32 chars of A-Z a-z 0-9 _ . -"));
            return;
        }
        Long duration;
        try {
            duration = parseDurationSeconds(durationRaw);
        } catch (IllegalArgumentException e) {
            callback.done(fail(action, e.getMessage()));
            return;
        }
        if (duration != null && !(action.equals("ban") || action.equals("mute"))) {
            callback.done(fail(action, "Duration is only valid for ban and mute."));
            return;
        }
        String reason = cleanReason(reasonRaw);
        if ((action.equals("kick") || action.equals("ban") || action.equals("mute")) && reason == null) {
            callback.done(fail(action, "A reason is required for this action."));
            return;
        }
        if (!capabilities.contains(action)) {
            callback.done(fail(action, "This server's moderation backend (" + backend + ") does not support " + action + "."));
            return;
        }
        if (duration != null) {
            boolean supported = action.equals("ban") ? timedBan : timedMute;
            if (!supported) {
                callback.done(fail(action, "Timed " + action + " is not supported by the " + backend + " backend."));
                return;
            }
        }
        if (backend.equals("vsu")) {
            executeVsu(server, action, target, reason, duration, actorName, callback);
        } else {
            executeCommands(server, action, target, reason, duration, callback);
        }
    }

    public static String cleanReason(String raw) {
        if (raw == null) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 256; i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7f) continue;
            sb.append(c);
        }
        String s = sb.toString().trim();
        return s.isEmpty() ? null : s;
    }

    /* ============================================================ VSU backend */

    private static boolean loadVsu() {
        try {
            ClassLoader cl = ModerationService.class.getClassLoader();
            Class<?> main = Class.forName("network.vonix.serverutilities.VonixServerUtilities", false, cl);
            vsuService = Class.forName("network.vonix.serverutilities.moderation.PunishmentService", false, cl);
            vsuRepo = Class.forName("network.vonix.serverutilities.moderation.PunishmentRepository", false, cl);
            vsuType = Class.forName("network.vonix.serverutilities.moderation.Punishment$Type", false, cl);
            vsuDbAsyncM = main.getMethod("dbAsync", Runnable.class);
            vsuBan = vsuService.getMethod("ban", MinecraftServer.class, UUID.class, String.class,
                    UUID.class, String.class, String.class, Long.class);
            vsuMute = vsuService.getMethod("mute", MinecraftServer.class, UUID.class, String.class,
                    UUID.class, String.class, String.class, Long.class);
            vsuKick = vsuService.getMethod("kick", MinecraftServer.class, UUID.class, String.class,
                    UUID.class, String.class, String.class);
            vsuUnban = vsuService.getMethod("unban", MinecraftServer.class, UUID.class, String.class, String.class);
            vsuUnmute = vsuService.getMethod("unmute", MinecraftServer.class, UUID.class, String.class, String.class);
            vsuFindActive = vsuRepo.getMethod("findActive", UUID.class, vsuType);
            vsuHistory = vsuRepo.getMethod("history", UUID.class, vsuType, int.class);
            return true;
        } catch (Throwable t) {
            vsuService = null;
            network.vonix.viscord.Viscord.LOGGER.info("[Viscord] VSU backend not available: {}", safeMessage(t));
            return false;
        }
    }

    private static Object vsuType(String name) {
        Object[] constants = vsuType.getEnumConstants();
        if (constants != null) {
            for (Object c : constants) {
                if (c instanceof Enum<?> e && e.name().equals(name)) return c;
            }
        }
        throw new IllegalStateException("VSU punishment type missing: " + name);
    }

    private static void vsuDbAsync(Runnable task) {
        try {
            vsuDbAsyncM.invoke(null, task);
        } catch (Throwable t) {
            task.run();
        }
    }

    private static String issuerName(String actorName) {
        String actor = actorName != null && !actorName.isBlank() ? actorName.trim() : "staff";
        return "Discord:" + actor;
    }

    private record Profile(UUID uuid, String name) {}

    private static Profile resolveProfile(MinecraftServer server, String name) {
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (p.getName().getString().equalsIgnoreCase(name)) {
                return new Profile(p.getUUID(), p.getName().getString());
            }
        }
        try {
            Method cacheGetter = server.getClass().getMethod("getProfileCache");
            Object cache = cacheGetter.invoke(server);
            if (cache != null) {
                Method get = cache.getClass().getMethod("get", String.class);
                Object opt = get.invoke(cache, name);
                if (opt instanceof Optional<?> o && o.isPresent()) {
                    Object gp = o.get();
                    Object id = gp.getClass().getMethod("getId").invoke(gp);
                    Object nm = gp.getClass().getMethod("getName").invoke(gp);
                    if (id instanceof UUID && nm instanceof String) {
                        return new Profile((UUID) id, (String) nm);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void executeVsu(MinecraftServer server, String action, String target,
                                   String reason, Long duration, String actorName, Callback callback) {
        if (action.equals("whitelist_add") || action.equals("whitelist_remove")) {
            executeCommands(server, action, target, reason, duration, callback);
            return;
        }
        Profile profile;
        try {
            profile = resolveProfile(server, target);
        } catch (Throwable t) {
            callback.done(fail(action, "Could not resolve player: " + safeMessage(t)));
            return;
        }
        if (profile == null) {
            callback.done(fail(action, "Unknown player: " + target + " (never joined this server)."));
            return;
        }
        String issuer = issuerName(actorName);
        long callStart = System.currentTimeMillis();
        try {
            switch (action) {
                case "ban" -> {
                    Long millis = duration == null ? null : duration * 1000L;
                    vsuBan.invoke(null, server, profile.uuid(), profile.name(), null, issuer, reason, millis);
                    verifyInserted(action, target, reason, "BAN", profile, callStart, callback);
                }
                case "mute" -> {
                    Long millis = duration == null ? null : duration * 1000L;
                    vsuMute.invoke(null, server, profile.uuid(), profile.name(), null, issuer, reason, millis);
                    verifyInserted(action, target, reason, "MUTE", profile, callStart, callback);
                }
                case "kick" -> {
                    vsuKick.invoke(null, server, profile.uuid(), profile.name(), null, issuer, reason);
                    verifyInserted(action, target, reason, "KICK", profile, callStart, callback);
                }
                case "unban" -> verifyRevoked(server, action, target, reason, "BAN", profile, issuer, true, callback);
                case "unmute" -> verifyRevoked(server, action, target, reason, "MUTE", profile, issuer, false, callback);
                default -> callback.done(fail(action, "Unsupported action."));
            }
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            callback.done(fail(action, "VSU rejected the action: " + safeMessage(cause)));
        }
    }

    private static void verifyInserted(String action, String target, String reason, String typeName,
                                       Profile profile, long callStart, Callback callback) {
        vsuDbAsync(() -> {
            try {
                Object row;
                if (typeName.equals("KICK")) {
                    List<?> rows = (List<?>) vsuHistory.invoke(null, profile.uuid(), vsuType("KICK"), 1);
                    if (rows == null || rows.isEmpty()) {
                        callback.done(fail(action, "VSU did not record the kick."));
                        return;
                    }
                    row = rows.get(0);
                    long issuedAt = (Long) row.getClass().getMethod("issuedAt").invoke(row);
                    if (issuedAt + 1000L < callStart) {
                        callback.done(fail(action, "VSU did not record a new kick row."));
                        return;
                    }
                } else {
                    Optional<?> found = (Optional<?>) vsuFindActive.invoke(null, profile.uuid(), vsuType(typeName));
                    if (found == null || found.isEmpty()) {
                        callback.done(fail(action, "VSU did not record the " + typeName.toLowerCase(Locale.ROOT) + "."));
                        return;
                    }
                    row = found.get();
                }
                long id = (Long) row.getClass().getMethod("id").invoke(row);
                callback.done(new Result(true, action, target, reason, backend,
                        "VSU recorded " + typeName.toLowerCase(Locale.ROOT) + " #" + id + ".", true, id));
            } catch (Throwable t) {
                callback.done(fail(action, "Could not verify VSU record: " + safeMessage(t)));
            }
        });
    }

    private static void verifyRevoked(MinecraftServer server, String action, String target, String reason,
                                      String typeName, Profile profile, String issuer, boolean ban,
                                      Callback callback) {
        vsuDbAsync(() -> {
            try {
                Optional<?> before = (Optional<?>) vsuFindActive.invoke(null, profile.uuid(), vsuType(typeName));
                Long beforeId = null;
                if (before != null && before.isPresent()) {
                    beforeId = (Long) before.get().getClass().getMethod("id").invoke(before.get());
                }
                Long revokedBefore = beforeId;
                server.execute(() -> {
                    try {
                        if (ban) {
                            vsuUnban.invoke(null, server, profile.uuid(), profile.name(), issuer);
                        } else {
                            vsuUnmute.invoke(null, server, profile.uuid(), profile.name(), issuer);
                        }
                    } catch (Throwable t) {
                        Throwable cause = t.getCause() != null ? t.getCause() : t;
                        callback.done(fail(action, "VSU rejected the action: " + safeMessage(cause)));
                        return;
                    }
                    vsuDbAsync(() -> {
                        try {
                            Optional<?> after = (Optional<?>) vsuFindActive.invoke(null, profile.uuid(), vsuType(typeName));
                            if (after != null && after.isPresent()) {
                                Long still = (Long) after.get().getClass().getMethod("id").invoke(after.get());
                                callback.done(fail(action, "Another active " + typeName.toLowerCase(Locale.ROOT) + " remains in VSU (#" + still + ")."));
                                return;
                            }
                            boolean had = revokedBefore != null;
                            callback.done(new Result(true, action, target, reason, backend,
                                    had ? "VSU revoked " + typeName.toLowerCase(Locale.ROOT) + " #" + revokedBefore + "."
                                        : "No active " + typeName.toLowerCase(Locale.ROOT) + " for " + profile.name() + ".",
                                    had, had ? revokedBefore : null));
                        } catch (Throwable t) {
                            callback.done(fail(action, "Could not verify VSU record: " + safeMessage(t)));
                        }
                    });
                });
            } catch (Throwable t) {
                callback.done(fail(action, "Could not read VSU record: " + safeMessage(t)));
            }
        });
    }

    /* ============================================== vanilla / Essentials cmds */

    private static boolean hasTop(MinecraftServer server, String name) {
        CommandDispatcher<CommandSourceStack> d = server.getCommands().getDispatcher();
        return d.getRoot().getChild(name) != null;
    }

    private static boolean hasCommand(MinecraftServer server, String root, String child) {
        CommandDispatcher<CommandSourceStack> d = server.getCommands().getDispatcher();
        var r = d.getRoot().getChild(root);
        return r != null && r.getChild(child) != null;
    }

    private static void executeCommands(MinecraftServer server, String action, String target,
                                        String reason, Long duration, Callback callback) {
        String command;
        boolean allowZero = false;
        switch (action) {
            case "kick" -> command = "kick " + target + " " + reason;
            case "ban" -> command = "ban " + target + " " + reason;
            case "unban" -> command = "pardon " + target;
            case "whitelist_add" -> {
                command = "whitelist add " + target;
                allowZero = true;
            }
            case "whitelist_remove" -> {
                command = "whitelist remove " + target;
                allowZero = true;
            }
            case "mute" -> {
                if (!backend.equals("ftb_essentials") && !backend.equals("essentials_commands")) {
                    callback.done(fail(action, "No Essentials-style mute command on this server."));
                    return;
                }
                if (backend.equals("ftb_essentials")) {
                    boolean online = false;
                    for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                        if (p.getName().getString().equalsIgnoreCase(target)) { online = true; break; }
                    }
                    if (!online) {
                        callback.done(fail(action, "FTB Essentials mute only works on online players."));
                        return;
                    }
                }
                boolean ns = hasCommand(server, "ftbessentials", "mute");
                String root = ns ? "ftbessentials mute " : "mute ";
                command = root + target + (duration == null ? "" : " " + formatDuration(duration));
            }
            case "unmute" -> {
                if (!backend.equals("ftb_essentials") && !backend.equals("essentials_commands")) {
                    callback.done(fail(action, "No Essentials-style unmute command on this server."));
                    return;
                }
                boolean ns = hasCommand(server, "ftbessentials", "unmute");
                command = ns ? "ftbessentials unmute " + target : "unmute " + target;
            }
            default -> {
                callback.done(fail(action, "Unsupported action."));
                return;
            }
        }
        try {
            CommandSourceStack source = server.createCommandSourceStack();
            int rc = server.getCommands().getDispatcher().execute(command, source);
            if (rc <= 0 && !allowZero) {
                callback.done(fail(action, "The server refused the command (no matching player or no change)."));
                return;
            }
            boolean changed = rc > 0;
            String msg;
            if (action.equals("whitelist_add")) {
                msg = changed ? target + " added to the whitelist." : target + " was already whitelisted.";
            } else if (action.equals("whitelist_remove")) {
                msg = changed ? target + " removed from the whitelist." : target + " was not whitelisted.";
            } else {
                msg = "OK (" + backend + ")";
            }
            callback.done(new Result(true, action, target, reason, backend, msg, changed, null));
        } catch (Throwable t) {
            String m = safeMessage(t);
            String lower = m.toLowerCase(Locale.ROOT);
            if (action.equals("whitelist_add") && lower.contains("already whitelisted")) {
                callback.done(new Result(true, action, target, reason, backend,
                        target + " was already whitelisted.", false, null));
                return;
            }
            if (action.equals("whitelist_remove") && lower.contains("not whitelisted")) {
                callback.done(new Result(true, action, target, reason, backend,
                        target + " was not whitelisted.", false, null));
                return;
            }
            callback.done(fail(action, "Server command failed: " + m));
        }
    }

    private static String formatDuration(long seconds) {
        if (seconds % 86400 == 0) return (seconds / 86400) + "d";
        if (seconds % 3600 == 0) return (seconds / 3600) + "h";
        if (seconds % 60 == 0) return (seconds / 60) + "m";
        return seconds + "s";
    }

    private static String safeMessage(Throwable t) {
        String m = t.getMessage();
        if (m == null) m = t.getClass().getSimpleName();
        return m.length() > 200 ? m.substring(0, 200) : m;
    }
}
