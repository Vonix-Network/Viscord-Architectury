package network.vonix.viscord.discord;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.players.PlayerList;
import network.vonix.viscord.config.toml.TomlConfigManager;
import org.javacord.api.entity.channel.TextChannel;
import org.javacord.api.entity.message.MessageFlag;
import org.javacord.api.entity.permission.PermissionType;
import org.javacord.api.entity.server.Server;
import org.javacord.api.entity.user.User;
import org.javacord.api.event.interaction.SlashCommandCreateEvent;
import org.javacord.api.interaction.SlashCommandInteraction;
import org.javacord.api.interaction.callback.InteractionImmediateResponseBuilder;
import org.javacord.api.interaction.callback.InteractionOriginalResponseUpdater;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Drives the real DiscordManager slash-command handler with mocked Javacord
 * interaction objects so the Discord command routing and role gates are
 * exercised without a live Discord connection.
 */
class DiscordModerationHandlerTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void cleanup() {
        TomlConfigManager.close();
        DiscordManager.resetInstance();
    }

    private DiscordManager managerWithFakeServer() throws Exception {
        DiscordManager.resetInstance();
        DiscordManager dm = DiscordManager.getInstance();
        MinecraftServer mc = mock(MinecraftServer.class);
        setField(dm, "server", mc);
        setField(dm, "running", true);
        return dm;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private void loadConfig() {
        TomlConfigManager.load(tempDir);
        TomlConfigManager.set("discord.channel_id", "123456789012345678");
        TomlConfigManager.set("general.enabled", true);
        TomlConfigManager.set("moderation.enabled", true);
    }

    private static final class Mocks {
        SlashCommandCreateEvent event;
        SlashCommandInteraction interaction;
        Server guild;
        User user;
        TextChannel channel;
        InteractionImmediateResponseBuilder responder;
    }

    private Mocks interaction(String command, boolean admin, boolean manageMessages) {
        loadConfig();
        Mocks m = new Mocks();
        m.event = mock(SlashCommandCreateEvent.class);
        m.interaction = mock(SlashCommandInteraction.class);
        m.guild = mock(Server.class);
        m.user = mock(User.class);
        m.channel = mock(TextChannel.class);
        m.responder = mock(InteractionImmediateResponseBuilder.class);

        when(m.event.getSlashCommandInteraction()).thenReturn(m.interaction);
        when(m.interaction.getCommandName()).thenReturn(command);
        when(m.interaction.getFullCommandName()).thenReturn(command);
        when(m.interaction.getUser()).thenReturn(m.user);
        when(m.user.getIdAsString()).thenReturn("42");
        when(m.user.getDiscriminatedName()).thenReturn("Tester");
        when(m.interaction.getServer()).thenReturn(Optional.of(m.guild));
        when(m.guild.isOwner(m.user)).thenReturn(false);
        when(m.guild.hasPermission(any(User.class), any(PermissionType.class)))
                .thenAnswer(inv -> {
                    PermissionType p = inv.getArgument(1);
                    if (p == PermissionType.ADMINISTRATOR) return admin;
                    if (p == PermissionType.MANAGE_MESSAGES) return manageMessages;
                    return false;
                });
        when(m.guild.getRoles(m.user)).thenReturn(Collections.emptyList());
        when(m.interaction.getChannel()).thenReturn(Optional.of(m.channel));
        when(m.channel.getIdAsString()).thenReturn("123456789012345678");
        when(m.interaction.createImmediateResponder()).thenReturn(m.responder);
        when(m.responder.setContent(anyString())).thenReturn(m.responder);
        when(m.responder.setFlags(any(MessageFlag[].class))).thenReturn(m.responder);
        when(m.responder.respond()).thenReturn(CompletableFuture.completedFuture(null));
        return m;
    }

    private void dispatch(DiscordManager dm, Mocks m) throws Exception {
        Method handler = DiscordManager.class.getDeclaredMethod("onDiscordSlashCommand", SlashCommandCreateEvent.class);
        handler.setAccessible(true);
        handler.invoke(dm, m.event);
    }

    @Test
    void staffModeratorCannotRunKickButGetsClearDenial() throws Exception {
        DiscordManager dm = managerWithFakeServer();
        // Staff read-only tier: Manage Messages yes, Administrator no.
        Mocks m = interaction("kick", false, true);
        dispatch(dm, m);
        verify(m.responder).setContent(org.mockito.ArgumentMatchers.contains("Admin permission is required"));
    }

    @Test
    void adminWithInvalidPlayerIsRejectedByValidation() throws Exception {
        DiscordManager dm = managerWithFakeServer();
        Mocks m = interaction("kick", true, false);
        var playerOpt = mock(org.javacord.api.interaction.SlashCommandInteractionOption.class);
        var reasonOpt = mock(org.javacord.api.interaction.SlashCommandInteractionOption.class);
        when(playerOpt.getName()).thenReturn("player");
        when(playerOpt.getStringValue()).thenReturn(Optional.of("bad name!"));
        when(reasonOpt.getName()).thenReturn("reason");
        when(reasonOpt.getStringValue()).thenReturn(Optional.of("test reason"));
        when(m.interaction.getOptions()).thenReturn(java.util.List.of(playerOpt, reasonOpt));
        dispatch(dm, m);
        verify(m.responder).setContent(org.mockito.ArgumentMatchers.contains("Player name must be 1-32"));
    }

    @Test
    void nonStaffCannotRunPlayers() throws Exception {
        DiscordManager dm = managerWithFakeServer();
        Mocks m = interaction("players", false, false);
        dispatch(dm, m);
        verify(m.responder).setContent(org.mockito.ArgumentMatchers.contains("Staff role or higher"));
    }

    @Test
    void staffCanRunPlayersAndGetsOnlineList() throws Exception {
        DiscordManager dm = managerWithFakeServer();
        Mocks m = interaction("players", false, true);
        MinecraftServer mc = (MinecraftServer) getField(dm, "server");
        PlayerList pl = mock(PlayerList.class);
        when(pl.getPlayers()).thenReturn(Collections.emptyList());
        when(pl.getMaxPlayers()).thenReturn(20);
        when(mc.getPlayerList()).thenReturn(pl);
        doAnswer(inv -> {
            ((Runnable) inv.getArgument(0)).run();
            return null;
        }).when(mc).execute(any(Runnable.class));

        InteractionOriginalResponseUpdater updater = mock(InteractionOriginalResponseUpdater.class);
        when(updater.setContent(anyString())).thenReturn(updater);
        when(updater.update()).thenReturn(CompletableFuture.completedFuture(null));
        when(m.interaction.respondLater(true)).thenReturn(CompletableFuture.completedFuture(updater));

        dispatch(dm, m);
        verify(updater).setContent(org.mockito.ArgumentMatchers.contains("players 0/20"));
    }

    private static Object getField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }
}
