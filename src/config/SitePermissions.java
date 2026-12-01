package config;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

/** Persistent per-origin media-capture decisions. Incognito decisions never
 *  enter this store; they stay in the WK layer's memory-only map. */
public final class SitePermissions {
    public enum Decision { ASK, ALLOW, DENY }
    private static final Path FILE = Settings.DIR.resolve("site-permissions.properties");
    private static Properties stored;

    private SitePermissions() {}

    public static synchronized Decision get(String origin) {
        String key = normalizeOrigin(origin);
        String value = load().getProperty(key, "ask").toLowerCase();
        return switch (value) {
            case "allow" -> Decision.ALLOW;
            case "deny" -> Decision.DENY;
            default -> Decision.ASK;
        };
    }

    public static synchronized void set(String origin, boolean allow) {
        String key = normalizeOrigin(origin);
        load().setProperty(key, allow ? "allow" : "deny");
        save();
    }

    public static synchronized void clear(String origin) {
        load().remove(normalizeOrigin(origin));
        save();
    }

    public static synchronized void clearAll() {
        load().clear();
        save();
    }

    public static synchronized Map<String, Decision> all() {
        Map<String, Decision> result = new LinkedHashMap<>();
        for (String key : new java.util.TreeSet<>(load().stringPropertyNames())) {
            String value = load().getProperty(key, "ask");
            result.put(key, "allow".equalsIgnoreCase(value) ? Decision.ALLOW : Decision.DENY);
        }
        return result;
    }

    public static String normalizeOrigin(String origin) {
        try {
            URI uri = URI.create(origin == null || origin.isBlank() ? "unknown://origin" : origin.trim());
            String scheme = uri.getScheme() == null ? "unknown" : uri.getScheme().toLowerCase();
            String host = uri.getHost() == null || uri.getHost().isBlank() ? "origin" : uri.getHost().toLowerCase();
            int port = uri.getPort();
            boolean defaultPort = (scheme.equals("https") && port == 443)
                    || (scheme.equals("http") && port == 80) || port < 0;
            return scheme + "://" + host + (defaultPort ? "" : ":" + port);
        } catch (Exception ignored) {
            return "unknown://origin";
        }
    }

    private static Properties load() {
        if (stored != null) return stored;
        stored = new Properties();
        if (Files.isRegularFile(FILE)) {
            try (InputStream in = Files.newInputStream(FILE)) { stored.load(in); }
            catch (IOException | IllegalArgumentException ignored) { stored.clear(); }
        }
        return stored;
    }

    private static void save() {
        try {
            AtomicFiles.write(FILE, temporary -> {
                try (OutputStream out = Files.newOutputStream(temporary)) {
                    stored.store(out, "Rigel per-origin media permissions");
                }
                try {
                    Files.setPosixFilePermissions(temporary,
                            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
                } catch (UnsupportedOperationException ignored) {}
            });
        } catch (IOException failure) {
            System.err.println("[Rigel] Could not save site permissions: " + failure.getMessage());
        }
    }
}
