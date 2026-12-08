package network.vonix.viscord;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Entity;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import network.vonix.viscord.config.toml.TomlConfigManager;
import network.vonix.viscord.config.toml.ViscordConfigToml;
import network.vonix.viscord.discord.DiscordEventHandler;
import network.vonix.viscord.discord.DiscordManager;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import java.nio.file.Path;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public final class Viscord {
    public static final String MOD_ID = "viscord";
    public static final Logger LOGGER = LogManager.getLogger(MOD_ID);
    private static Viscord instance;
    private volatile boolean discordEnabled = false;
    private volatile boolean shuttingDown = false;

    private static final long SHUTDOWN_GRACE_MS = 2500L;

    /**
     * Bounded, daemon-threaded executor for all Viscord background work.
     * Replaces the previous unbounded cached pool to prevent thread-explosion
     * under network back-pressure.
     */
    public static final ScheduledThreadPoolExecutor ASYNC_EXECUTOR = buildExecutor();

    private static ScheduledThreadPoolExecutor buildExecutor() {
        int cores = Math.max(2, Runtime.getRuntime().availableProcessors() / 2);
        AtomicLong counter = new AtomicLong();
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "Viscord-Async-" + counter.incrementAndGet());
            t.setDaemon(true);
            // Forge's EventSubclassTransformer resolves superclasses through the
            // thread context class loader. Pool threads must therefore carry the
            // Viscord (game) loader, otherwise shaded Javacord classes get looked
            // up on the system loader and fail to link inside the game layer.
            t.setContextClassLoader(Viscord.class.getClassLoader());
            return t;
        };
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(cores, tf);
        exec.setMaximumPoolSize(Math.max(8, cores * 2));
        exec.setKeepAliveTime(30, TimeUnit.SECONDS);
        exec.allowCoreThreadTimeOut(true);
        exec.setRemoveOnCancelPolicy(true);
        exec.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        return exec;
    }

    public static void executeAsync(Runnable runnable) {
        try {
            ASYNC_EXECUTOR.submit(runnable);
        } catch (Throwable t) {
            // Discord work is cosmetic. If the executor cannot accept the task
            // (for example the JVM is at its native-thread limit and cannot
            // start a worker, or the pool is shutting down), drop the task
            // instead of letting the failure propagate into the server tick
            // loop and crash the server.
            LOGGER.warn("[Viscord] Dropping async task; executor unavailable", t);
        }
    }

    /**
     * Schedule a task to run after the given delay. Replaces the
     * "submit + Thread.sleep" anti-pattern that previously occupied a pool
     * thread for the full delay.
     */
    public static boolean scheduleAsync(Runnable runnable, long delayMs) {
        try {
            ASYNC_EXECUTOR.schedule(runnable, delayMs, TimeUnit.MILLISECONDS);
            return true;
        } catch (Throwable t) {
            // See executeAsync: a failed cosmetic schedule must never crash
            // the server. Callers can use the result to unwind pending state.
            LOGGER.warn("[Viscord] Dropping scheduled task; executor unavailable", t);
            return false;
        }
    }


    public static synchronized void init() {
        if (instance != null) {
            LOGGER.debug("[{}] Viscord.init() already completed", MOD_ID);
            return;
        }
        LOGGER.info("[{}] Viscord.init() called!", MOD_ID);
        instance = new Viscord();
        instance.onInitialize();
        LOGGER.info("[{}] Viscord.init() completed!", MOD_ID);
    }

    public static Viscord getInstance() {
        return instance;
    }

    public static boolean isShuttingDown() {
        Viscord current = instance;
        return current != null && current.shuttingDown;
    }

    /**
     * Returns Viscord's config directory under the NeoForge game config path.
     */
    public static Path getConfigDirectory() {
        return FMLPaths.CONFIGDIR.get().resolve(MOD_ID);
    }

    private void onInitialize() {
        LOGGER.info("[{}] Initializing Viscord (Standalone Discord Integration)", MOD_ID);

        // Load TOML config from config/viscord/ subdirectory
        Path configDir = getConfigDirectory();
        Path tomlConfigPath = configDir.resolve("viscord.toml");

        // Ensure config directory exists
        if (!configDir.toFile().exists()) {
            configDir.toFile().mkdirs();
        }

        LOGGER.info("[{}] Config directory: {}", MOD_ID, configDir.toAbsolutePath());
        LOGGER.info("[{}] Config file path: {}", MOD_ID, tomlConfigPath.toAbsolutePath());

        // Load TOML config (with auto-migration from JSON if needed)
        TomlConfigManager.load(configDir);

        // TomlConfigManager.load() completes both first-run creation and existing-file loading
        // synchronously. Do not wait on the path here.
        LOGGER.info("[{}] TOML config initialization completed", MOD_ID);

        // NeoForge owns lifecycle/event registration in the platform entry point.
    }

    public static void onServerStarted(MinecraftServer server) {
        Viscord current = Viscord.getInstance();
        if (current == null) {
            LOGGER.error("[{}] Server started before Viscord initialization", MOD_ID);
            return;
        }
        current.shuttingDown = false;
        if (!ViscordConfigToml.General.ENABLED.get()) {
            LOGGER.info("[{}] Discord integration disabled in config", MOD_ID);
            return;
        }
        executeAsync(() -> {
            try {
                DiscordManager.getInstance().initialize(server);
                current.discordEnabled = DiscordManager.getInstance().isRunning();
                LOGGER.info("[{}] Discord module enabled", MOD_ID);
            } catch (Exception e) {
                LOGGER.error("[{}] Failed to initialize Discord", MOD_ID, e);
            }
        });
        LOGGER.info("[{}] Discord initialization started asynchronously", MOD_ID);
    }

    public static void onServerStopping() {
        Viscord current = Viscord.getInstance();
        if (current == null) {
            ASYNC_EXECUTOR.shutdown();
            return;
        }

        current.shuttingDown = true;
        if (!current.discordEnabled) {
            ASYNC_EXECUTOR.shutdown();
            return;
        }

        LOGGER.info("[{}] Server stopping; delaying Discord disconnect by {} ms", MOD_ID, SHUTDOWN_GRACE_MS);
        scheduleAsync(() -> {
            try {
                // Do not construct DiscordManager during shutdown when the
                // integration never initialized; construction creates OkHttp
                // clients and can trigger packaged dependency linkage failures.
                if (current.discordEnabled) {
                    DiscordManager.getInstance().shutdown();
                }
                LOGGER.debug("[{}] Discord shutdown complete", MOD_ID);
            } catch (Exception e) {
                LOGGER.error("[{}] Error during delayed Discord shutdown", MOD_ID, e);
            } finally {
                current.discordEnabled = false;
                ASYNC_EXECUTOR.shutdown();
            }
        }, SHUTDOWN_GRACE_MS);
    }

    public static void onPlayerJoin(Entity entity) {
        if (entity instanceof net.minecraft.server.level.ServerPlayer player
                && DiscordManager.getInstance().isRunning()
                && ViscordConfigToml.Messages.Events.JOIN.get()) {
            DiscordManager.getInstance().sendJoinEmbed(player.getName().getString(), player.getUUID().toString());
        }
    }

    public static void onPlayerQuit(Entity entity) {
        DiscordEventHandler.onPlayerQuit(entity);
    }

    public static void onLivingDeath(LivingDeathEvent event) {
        if (event.getEntity() instanceof net.minecraft.server.level.ServerPlayer player
                && ViscordConfigToml.Messages.Events.DEATH.get()
                && DiscordManager.getInstance().isRunning()) {
            DiscordManager.getInstance().sendDeathEmbed(event.getSource().getLocalizedDeathMessage(player).getString());
        }
    }
}
