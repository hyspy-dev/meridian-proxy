package meridian.internal.core;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Encapsulates all configuration parameters for the Hytale Proxy.
 */
public record ProxyConfig(
        String remoteHost,
        int remotePort,
        int localPort,
        String clientToken,
        String serverToken,
        String identityToken,
        boolean showGui,
        boolean autoWrap,
        boolean standalone,
        String backendJarPath,
        String[] originalArgs,
        /** Load modules from {@code <jar-dir>/<scope>/modules} instead of the server's own folder; null = per server. */
        String modulesScope
) {
    public static final String BACKEND_JAR = "_HytaleServer.jar";
    public static final String READY_SIGNAL = ">> Singleplayer Ready <<";
    /** Default local bind port for standalone mode. Matches Hytale's stock server port so
     *  the user can type just "localhost" or "127.0.0.1" in Hytale's Direct Connect UI. */
    public static final int STANDALONE_LOCAL_PORT = 5520;
    /** Default port of the remote server — Hytale's stock server port, so the Connect bar
     *  only needs an explicit port for servers that moved off it. */
    public static final int DEFAULT_REMOTE_PORT = 5520;

    /**
     * Prints the "magic" progress bars to stdout for launcher compatibility.
     */
    public static void printLauncherProgress() {
        try {
            for (int i = 1; i <= 100; i++) {
                System.out.println("-=|Setup|" + i + ".0");
                if (i % 20 == 0) Thread.sleep(5);
            }
            for (int i = 1; i <= 100; i++) {
                System.out.println("-=|Starting|" + i + ".0");
                if (i % 20 == 0) Thread.sleep(5);
            }
            System.out.flush();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
    public static ProxyConfig fromArgs(String[] args) {
        String remoteHost = "127.0.0.1";
        int remotePort = DEFAULT_REMOTE_PORT;
        int localPort = 5521;
        boolean showGui = true;

        System.out.println("[ProxyConfig] Incoming arguments: " + String.join(" ", args));

        String bindArg = findArg(args, "--bind");
        if (bindArg != null) {
            localPort = parsePort(bindArg);
        }

        // --remote takes priority; otherwise try to derive from world name/DisplayName
        String remoteArg = findArg(args, "--remote");
        if (remoteArg != null) {
            String[] parts = parseHostPort(remoteArg);
            remoteHost = parts[0];
            if (parts[1] != null) {
                try {
                    remotePort = Integer.parseInt(parts[1]);
                } catch (NumberFormatException ignored) {}
            }
        } else {
            String worldName = extractWorldName(findArg(args, "--backup-dir"));
            if (worldName != null && worldName.startsWith("~")) {
                String address = worldName.substring(1).replace("_", ":");
                String[] worldParts = parseHostPort(address);
                remoteHost = worldParts[0];
                if (worldParts[1] != null) {
                    try {
                        remotePort = Integer.parseInt(worldParts[1]);
                    } catch (NumberFormatException ignored) {}
                }
                System.out.println("[ProxyConfig] Remote connection requested via world name: " + remoteHost + ":" + remotePort);
            }
        }

        // GUI and other flags check
        for (String arg : args) {
            if (arg.equals("--no-gui")) {
                showGui = false;
            }
        }

        // Token resolution: CLI args take priority over env vars
        String clientToken = firstNonEmpty(
                findArg(args, "--session-token"),
                System.getenv("HYTALE_SESSION_TOKEN"));
        String serverToken = firstNonEmpty(
                findArg(args, "--server-session-token"),
                System.getenv("HYTALE_SERVER_SESSION_TOKEN"));
        String identityToken = firstNonEmpty(
                findArg(args, "--server-identity-token"),
                System.getenv("HYTALE_SERVER_IDENTITY_TOKEN"));

        // Singleplayer auto-wrap detection: resolve path relative to Proxy installation, not CWD
        File backendJar = new File(BACKEND_JAR);
        if (!backendJar.exists()) {
            try {
                File jarFile = new File(ProxyConfig.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                backendJar = new File(jarFile.getParentFile(), BACKEND_JAR);
            } catch (Exception ignored) {}
        }
        boolean autoWrap = remoteHost.equals("127.0.0.1") && backendJar.exists();

        // Standalone (GUI) mode = no auth tokens supplied and not invoked by the launcher.
        // --remote / --bind are optional connection overrides and must NOT disable the GUI;
        // only --backup-dir is a genuine launcher signal. With no tokens and no --backup-dir
        // the proxy shows the GUI and waits for Connect.
        boolean hasAnyToken = clientToken != null || serverToken != null || identityToken != null;
        boolean launchedByLauncher = findArg(args, "--backup-dir") != null;
        boolean standalone = !hasAnyToken && !launchedByLauncher;

        return new ProxyConfig(remoteHost, remotePort, localPort, clientToken, serverToken, identityToken, showGui, autoWrap, standalone, backendJar.getAbsolutePath(), args, null);
    }

    /** Build a config for a GUI-driven standalone session, using session tokens
     *  freshly derived from the running Hytale game process. */
    public static ProxyConfig forStandaloneConnect(String remoteHost, int remotePort, int localPort,
                                                    String clientToken, String serverToken, String identityToken) {
        return new ProxyConfig(remoteHost, remotePort, localPort,
                clientToken, serverToken, identityToken,
                true, false, false, null, new String[0], null);
    }

    /**
     * A connection with no game ({@code HeadlessConnection}): to {@code host:port}, the player's
     * session and identity, its modules the server's own folder's - or {@code <jar>/<scope>/modules}
     * with a {@code modulesScope} (an insecure test bot's).
     */
    public static ProxyConfig forHeadless(String host, int port, String playerSession, String identityToken,
                                          String modulesScope) {
        return new ProxyConfig(host, port, 0, playerSession, null, identityToken,
                true, false, false, null, new String[0], modulesScope);
    }

    /**
     * The proxy in front of a single-player world's local server: the client's port in front, the
     * server moved to {@code serverPort} behind, the tokens the client gave the server (they reach
     * us in the same environment), and the {@code singleplayer} module set.
     */
    public static ProxyConfig forSingleplayer(int clientPort, int serverPort, String[] args, boolean showGui) {
        return new ProxyConfig("127.0.0.1", serverPort, clientPort,
                System.getenv("HYTALE_SESSION_TOKEN"),
                System.getenv("HYTALE_SERVER_SESSION_TOKEN"),
                System.getenv("HYTALE_SERVER_IDENTITY_TOKEN"),
                showGui, false, false, null, args, SINGLEPLAYER_SCOPE);
    }

    /** The module folder name single-player worlds load from: {@code <jar-dir>/singleplayer/modules}. */
    public static final String SINGLEPLAYER_SCOPE = "singleplayer";

    /** Returns a copy with the server-scope tokens replaced — used when they were
     *  derived via /game-session/child rather than supplied directly. */
    public ProxyConfig withServerTokens(String serverToken, String identityToken) {
        return new ProxyConfig(remoteHost, remotePort, localPort,
                clientToken, serverToken, identityToken,
                showGui, autoWrap, standalone, backendJarPath, originalArgs, modulesScope);
    }

    /** True when launched as the launcher's server jar ({@code --backup-dir} present). */
    public boolean launchedByLauncher() {
        return findArg(originalArgs, "--backup-dir") != null;
    }

    /** Directory containing the running proxy jar; falls back to CWD when unknown. */
    public static Path jarDir() {
        try {
            File jar = new File(ProxyConfig.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            File parent = jar.getParentFile();
            if (parent != null) return parent.toPath();
        } catch (Exception ignored) {}
        return Paths.get(".").toAbsolutePath().normalize();
    }

    /** Filesystem-safe {@code host_port} token for namespacing per-server folders. */
    public static String sanitizeHostPort(String host, int port) {
        return (host + "_" + port).replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    /**
     * The per-server module folder, {@code <jar-dir>/<host_port>/modules}. Connecting
     * creates it, but the Connect bar offers it up front so module jars can be dropped
     * in before the first connection rather than after it.
     */
    public static Path serverModulesDir(String host, int port) {
        return jarDir().resolve(sanitizeHostPort(host, port)).resolve("modules");
    }

    /**
     * A named module folder, {@code <jar-dir>/<scope>/modules}, for servers whose modules are not
     * kept per address - a matchmade minigame is a new server every match, but one module set
     * per game type.
     */
    public static Path scopeModulesDir(String scope) {
        return jarDir().resolve(scope.replaceAll("[^a-zA-Z0-9._-]", "_")).resolve("modules");
    }

    /** The shared default module set, {@code <jar-dir>/modules}, new servers are seeded from. */
    public static Path defaultModulesDir() {
        return jarDir().resolve("modules");
    }

    /**
     * The shared default set of the player's own asset packs, {@code <jar-dir>/assets_custom}, a
     * server's {@code assets_custom/} is seeded from - as {@link #defaultModulesDir()} is for
     * modules.
     */
    public static Path defaultAssetsCustomDir() {
        return jarDir().resolve(ASSETS_CUSTOM);
    }

    /** The folder of the player's own asset packs, beside {@code modules/} in a server's folder. */
    public static final String ASSETS_CUSTOM = "assets_custom";

    /**
     * Makes sure a server folder has its {@code assets_custom/}: a missing one is created and seeded
     * with a copy of {@link #defaultAssetsCustomDir()} (created too, empty, when it is missing), the
     * way a new server's modules are. One that exists is never touched.
     *
     * @return true when the folder was created
     */
    public static boolean createServerAssetsCustomDir(Path serverDir) throws IOException {
        if (serverDir == null) return false;
        Path defaults = defaultAssetsCustomDir();
        Files.createDirectories(defaults);
        Path dir = serverDir.resolve(ASSETS_CUSTOM);
        if (Files.exists(dir)) return false;
        Files.createDirectories(dir);
        if (defaults.toAbsolutePath().normalize().equals(dir.toAbsolutePath().normalize())) {
            return true;    // this IS the default folder
        }
        copyTree(defaults, dir);
        return true;
    }

    /** Copies every file and folder under {@code from} into {@code to}. */
    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> tree = Files.walk(from)) {
            for (Path src : (Iterable<Path>) tree::iterator) {
                Path dst = to.resolve(from.relativize(src).toString());
                if (Files.isDirectory(src)) {
                    Files.createDirectories(dst);
                } else {
                    Files.createDirectories(dst.getParent());
                    Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /**
     * Creates a per-server modules folder, seeding a brand-new one from
     * {@link #defaultModulesDir()} — the <b>whole folder</b>, not just the jars: {@code
     * disabled/}, the launcher's {@code modules.json} offer, any per-module settings a user
     * keeps there. An existing folder is never touched, so per-server customisation survives.
     *
     * <p>The server folder's {@code assets_custom/} is seeded the same way, on its own terms
     * ({@link #createServerAssetsCustomDir}): a server folder made before it existed gets one too.
     *
     * @return true when the folder was created and seeded from the defaults
     */
    public static boolean createServerModulesDir(Path serverModulesDir) throws IOException {
        if (serverModulesDir == null) return false;
        Path serverDir = serverModulesDir.toAbsolutePath().normalize().getParent();
        if (serverDir != null && !serverDir.equals(jarDir().toAbsolutePath().normalize())) {
            createServerAssetsCustomDir(serverDir);
        }
        if (Files.exists(serverModulesDir)) return false;
        Files.createDirectories(serverModulesDir);
        Path defaults = defaultModulesDir();
        if (!Files.isDirectory(defaults) || defaults.toAbsolutePath().normalize()
                .equals(serverModulesDir.toAbsolutePath().normalize())) {
            return false;   // nothing to seed from (or this IS the default folder)
        }
        copyTree(defaults, serverModulesDir);
        return true;
    }

    /** Returns the value of {@code key} (as {@code key value} or {@code key=value}) or null. */
    public static String findArg(String[] args, String key) {
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals(key) && i < args.length - 1)
                return args[i + 1];
            if (args[i].startsWith(key + "="))
                return args[i].substring((key + "=").length());
        }
        return null;
    }

    private static int parsePort(String bind) {
        try {
            String[] parts = bind.split(":");
            if (parts.length == 2)
                return Integer.parseInt(parts[1]);
        } catch (Exception ignored) {}
        return -1;
    }

    private static String[] parseHostPort(String hostPort) {
        String[] result = new String[2];
        int colonIndex = hostPort.lastIndexOf(':');
        if (colonIndex > 0) {
            result[0] = hostPort.substring(0, colonIndex);
            result[1] = hostPort.substring(colonIndex + 1);
        } else {
            result[0] = hostPort;
            result[1] = null;
        }
        return result;
    }

    private static String extractWorldName(String backupDirPath) {
        // Source 1: Check universe/worlds/default/config.json in CWD
        File cwdConfig = new File("universe/worlds/default/config.json");
        if (cwdConfig.exists()) {
            String name = readDisplayName(cwdConfig);
            if (name != null) return name;
        }

        // Source 2: If we have backup-dir, check its parent
        if (backupDirPath != null && !backupDirPath.isEmpty()) {
            String cleanPath = backupDirPath.trim().replace("\"", "");
            File saveRoot = new File(cleanPath).getParentFile();
            if (saveRoot != null) {
                File backupConfig = new File(saveRoot, "universe/worlds/default/config.json");
                if (backupConfig.exists()) {
                    String name = readDisplayName(backupConfig);
                    if (name != null) return name;
                }
                // Fallback to name of the folder containing 'Backups'
                return saveRoot.getName();
            }
        }

        // Source 3: Fallback to current folder name
        try {
            return new File(".").getCanonicalFile().getName();
        } catch (Exception e) {
            return null;
        }
    }

    private static String readDisplayName(File file) {
        try {
            String content = Files.readString(file.toPath());
            // Permissive regex for DisplayName
            Matcher m = Pattern.compile("(?i)\"DisplayName\"\\s*:\\s*\"([^\"]+)\"").matcher(content);
            if (m.find()) {
                String name = m.group(1).trim();
                System.out.println("[ProxyConfig] Found DisplayName in config: '" + name + "'");
                return name;
            }
        } catch (Exception e) {
            System.err.println("[ProxyConfig] Error reading " + file.getName() + ": " + e.getMessage());
        }
        return null;
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.isEmpty())
                return v;
        }
        return null;
    }
}
