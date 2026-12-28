package network.vonix.viscord.discord;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModerationLogicTest {

    @Test
    void durationParserAcceptsUnitsAndRejectsJunk() {
        assertNull(ModerationService.parseDurationSeconds("perm"));
        assertNull(ModerationService.parseDurationSeconds(""));
        assertNull(ModerationService.parseDurationSeconds(null));
        assertEquals(1800L, ModerationService.parseDurationSeconds("30m"));
        assertEquals(36 * 3600L, ModerationService.parseDurationSeconds("1d12h"));
        assertEquals(14 * 86400L, ModerationService.parseDurationSeconds("2w"));
        assertEquals(30 * 86400L, ModerationService.parseDurationSeconds("1mo"));
        assertEquals(365 * 86400L, ModerationService.parseDurationSeconds("1y"));
        assertThrows(IllegalArgumentException.class, () -> ModerationService.parseDurationSeconds("30"));
        assertThrows(IllegalArgumentException.class, () -> ModerationService.parseDurationSeconds("-1d"));
        assertThrows(IllegalArgumentException.class, () -> ModerationService.parseDurationSeconds("0h"));
        assertThrows(IllegalArgumentException.class, () -> ModerationService.parseDurationSeconds("11y"));
        assertThrows(IllegalArgumentException.class, () -> ModerationService.parseDurationSeconds("1q"));
    }

    @Test
    void reasonCleaningStripsControlCharsAndCapsLength() {
        assertNull(ModerationService.cleanReason("  \n\t "));
        assertEquals("spam", ModerationService.cleanReason("sp\nam\u0001"));
        String longReason = "a".repeat(400);
        assertEquals(256, ModerationService.cleanReason(longReason).length());
    }

    @Test
    void roleTiersMatchSpec() {
        // Admin-only tier: only owner/admin permission/admin role pass.
        assertTrue(ModerationService.tierAllowed(true, true, false, false, true, false));
        assertTrue(ModerationService.tierAllowed(true, false, true, false, false, false));
        assertTrue(ModerationService.tierAllowed(true, false, false, false, false, true));
        assertFalse(ModerationService.tierAllowed(true, false, false, true, true, false));
        // Staff read-only tier: Manage Messages or configured staff role also pass.
        assertTrue(ModerationService.tierAllowed(false, false, false, true, false, false));
        assertTrue(ModerationService.tierAllowed(false, false, false, false, true, false));
        assertTrue(ModerationService.tierAllowed(false, false, false, false, false, true));
        assertFalse(ModerationService.tierAllowed(false, false, false, false, false, false));
    }

    @Test
    void definitionsExposeModerationCommandsWithTiers() {
        Map<String, DiscordSlashCommandDefinitions.Definition> defs =
                DiscordSlashCommandDefinitions.all().stream()
                        .collect(Collectors.toMap(DiscordSlashCommandDefinitions.Definition::name, d -> d));
        for (String name : new String[]{"kick", "ban", "unban", "mute", "unmute", "whitelist"}) {
            assertTrue(defs.containsKey(name), "missing " + name);
            assertEquals(DiscordSlashCommandDefinitions.Tier.ADMIN, defs.get(name).tier());
        }
        assertEquals(DiscordSlashCommandDefinitions.Tier.STAFF, defs.get("players").tier());
        assertEquals(DiscordSlashCommandDefinitions.Tier.STAFF, defs.get("status").tier());
        assertEquals(3, defs.get("ban").options().size());
        assertEquals(2, defs.get("whitelist").options().size());
    }

}
