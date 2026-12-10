package meridian.internal.module;

import meridian.api.event.EventBus;
import meridian.api.module.ModuleContext;
import meridian.api.module.Scheduler;
import meridian.api.packet.Direction;
import meridian.api.packet.HandlerPosition;
import meridian.api.packet.PacketHandlerFactory;
import meridian.api.service.ServiceRegistry;
import meridian.api.settings.SettingsSpec;
import meridian.internal.Version;
import meridian.internal.gui.SettingsRenderer;
import meridian.internal.settings.SettingsStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.JPanel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;

/**
 * {@link ModuleContext} implementation handed to one module at {@code onEnable}.
 *
 * <p>Per-module state (data dir, scheduler, shutdown hooks, settings panel) is
 * owned here; cross-module facilities (handler registry, event bus, service
 * registry, offload executor) are shared instances passed in.
 */
final class ModuleContextImpl implements ModuleContext {
    private final String moduleName;
    private final Logger logger;
    private final Path dataDir;
    private final HandlerRegistry handlerRegistry;
    private final EventBus eventBus;
    private final ServiceRegistry serviceRegistry;
    private final Executor offloadExecutor;
    private final SchedulerImpl scheduler;
    /** From {@code module.json#updateUrl}; appended as a footer link by the settings renderer. */
    private final String updateUrl;
    private final List<Runnable> shutdownHooks = new CopyOnWriteArrayList<>();

    private volatile boolean dataDirReady;
    /** Set by {@link #registerSettings}; read by the management UI. */
    volatile JPanel settingsPanel;
    /** Where {@link #registerCommand} files commands; set by the manager that made this context. */
    volatile CommandRegistry commands;

    ModuleContextImpl(String moduleName, Path dataDir, HandlerRegistry handlerRegistry,
                      EventBus eventBus, ServiceRegistry serviceRegistry,
                      Executor offloadExecutor, SchedulerImpl scheduler,
                      String updateUrl) {
        this.moduleName = moduleName;
        this.logger = LoggerFactory.getLogger(moduleName);
        this.dataDir = dataDir;
        this.handlerRegistry = handlerRegistry;
        this.eventBus = eventBus;
        this.serviceRegistry = serviceRegistry;
        this.offloadExecutor = offloadExecutor;
        this.scheduler = scheduler;
        this.updateUrl = updateUrl;
    }

    @Override
    public Logger getLogger() {
        return logger;
    }

    @Override
    public void registerHandler(Direction direction, HandlerPosition position, PacketHandlerFactory factory) {
        if (direction == Direction.BOTH) {
            handlerRegistry.register(Direction.C2S, position, factory);
            handlerRegistry.register(Direction.S2C, position, factory);
        } else {
            handlerRegistry.register(direction, position, factory);
        }
        logger.info("Registered {} {} packet handler factory.", direction, position);
    }

    @Override
    public void registerSettings(SettingsSpec spec) {
        SettingsStore store = new SettingsStore(getDataDir().resolve("settings.json"));
        spec.persistentKeys().forEach(store::markPersistent);
        this.settingsPanel = SettingsRenderer.render(spec, store, updateUrl);
        logger.info("Registered declarative settings ({} top-level node(s), "
                + "{} key(s) persistent).", spec.nodes().size(), spec.persistentKeys().size());
    }

    @Override
    @SuppressWarnings("deprecation")
    public void registerSettings(JPanel panel) {
        // Raw panel path doesn't know our typed widgets — but the update link
        // is independent of the spec, so wrap the panel into a column and
        // append the link below it.
        this.settingsPanel = SettingsRenderer.wrapWithUpdateLink(panel, updateUrl);
        logger.info("Registered settings panel (deprecated JPanel path).");
    }

    @Override
    public String getCoreVersion() {
        return Version.VERSION;
    }

    /** The folder this connection's modules were loaded from; its parent is the server's folder. */
    volatile Path modulesDir;

    @Override
    public java.util.Optional<Path> serverDirectory() {
        Path m = modulesDir;
        if (m == null) {
            return meridian.api.module.ModuleContext.super.serverDirectory();
        }
        return java.util.Optional.ofNullable(m.toAbsolutePath().normalize().getParent());
    }

    @Override
    public java.util.Optional<Path> gameDirectory() {
        return meridian.internal.GameLocation.gameDirectory();
    }

    @Override
    public java.util.Optional<Path> gameUserDirectory() {
        return meridian.internal.GameLocation.userDirectory();
    }

    @Override
    public Path getDataDir() {
        if (!dataDirReady) {
            synchronized (this) {
                if (!dataDirReady) {
                    try {
                        Files.createDirectories(dataDir);
                    } catch (Exception e) {
                        logger.error("Failed to create data dir {}: {}", dataDir, e.toString());
                    }
                    dataDirReady = true;
                }
            }
        }
        return dataDir;
    }

    @Override
    public Executor offloadExecutor() {
        return offloadExecutor;
    }

    @Override
    public Scheduler scheduler() {
        return scheduler;
    }

    @Override
    public void onShutdown(Runnable hook) {
        shutdownHooks.add(hook);
    }

    @Override
    public EventBus events() {
        return eventBus;
    }

    @Override
    public void registerCommand(String name, String usage, meridian.api.command.ControlCommand command) {
        CommandRegistry r = commands;
        if (r != null) {
            r.register(moduleName, name, usage, command);
            logger.info("Registered command-channel command '{}'.", name);
        }
    }

    @Override
    public ServiceRegistry services() {
        return serviceRegistry;
    }

    /** Runs shutdown hooks and cancels all scheduled tasks. Invoked on process shutdown. */
    void runShutdown() {
        for (Runnable hook : shutdownHooks) {
            try {
                hook.run();
            } catch (Exception e) {
                logger.error("Shutdown hook of module {} failed: {}", moduleName, e.toString());
            }
        }
        scheduler.shutdown();
    }
}
