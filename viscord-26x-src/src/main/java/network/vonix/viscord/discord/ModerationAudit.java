package network.vonix.viscord.discord;

/** Builds the staff-channel audit embed for one moderation action. */
public final class ModerationAudit {

    private ModerationAudit() {}

    public static com.google.gson.JsonObject buildAuditEmbed(String label, String serverName,
                                                             String actorId, String actorTag, String target,
                                                             String reason, String durationRaw,
                                                             ModerationService.Result result) {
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
}
