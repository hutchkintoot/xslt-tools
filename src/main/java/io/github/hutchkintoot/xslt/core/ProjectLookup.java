package io.github.hutchkintoot.xslt.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Finds the project-wide settings (XML catalogs, Java extensions) for files, for the language server.
 * Keeps one {@link Catalogs} and one {@link Extensions} per scenario file, and a new one only when that
 * file, one of its catalogs or one of its classpath entries changes on disk, so callers can tell by
 * identity whether what they computed with it is still good.
 */
public final class ProjectLookup {
    private static final long DIR_TTL_MS = 2_000;

    private record Dir(long at, Path config) {}

    private record Entry(long configMtime, Scenarios scenarios, List<Long> catalogMtimes, Catalogs catalogs,
                         List<Long> classpathStamps, Extensions extensions) {}

    private final Map<String, String> env;
    private final Map<Path, Dir> dirs = new ConcurrentHashMap<>();
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    public ProjectLookup() {
        this(System.getenv());
    }

    public ProjectLookup(Map<String, String> env) {
        this.env = env;
    }

    /** The catalogs for a file (or folder); {@link Catalogs#NONE} when there are none. */
    public Catalogs catalogs(Path file) {
        String key = configKey(file);
        if (key == null) return Catalogs.NONE;
        Entry e = entry(key);
        if (!e.catalogMtimes.equals(mtimes(e.catalogs.files))) {
            // a catalog changed: parse it again
            e = new Entry(e.configMtime, e.scenarios, mtimes(e.catalogs.files), Catalogs.of(e.catalogs.files),
                    e.classpathStamps, e.extensions);
            entries.put(key, e);
        }
        return e.catalogs;
    }

    /** The extensions for a file (or folder); {@link Extensions#NONE} when there are none. */
    public Extensions extensions(Path file) {
        String key = configKey(file);
        if (key == null) return Extensions.NONE;
        Entry e = entry(key);
        if (!e.extensions.classpath.isEmpty() && !e.classpathStamps.equals(Extensions.stamps(e.extensions.classpath))) {
            // a jar or class folder changed: load the classes again
            e = new Entry(e.configMtime, e.scenarios, e.catalogMtimes, e.catalogs, Extensions.stamps(e.extensions.classpath),
                    Extensions.of(e.extensions.classpath, e.extensions.initializers));
            entries.put(key, e);
        }
        return e.extensions;
    }

    /** The scenario file's path ("" when there is none), or null for a file that has no folder. */
    private String configKey(Path file) {
        Path dir = Files.isDirectory(file) ? file : file.toAbsolutePath().getParent();
        if (dir == null) return null;
        long now = System.currentTimeMillis();
        Dir d = dirs.get(dir);
        if (d == null || now - d.at > DIR_TTL_MS) {
            d = new Dir(now, Scenarios.configFile(dir));
            dirs.put(dir, d);
        }
        return d.config == null ? "" : d.config.toString();
    }

    private Entry entry(String key) {
        Path config = key.isEmpty() ? null : Path.of(key);
        long cfgMtime = config == null ? 0 : mtime(config);
        Entry e = entries.get(key);
        if (e != null && e.configMtime == cfgMtime) return e;
        Scenarios sc = null;
        if (config != null) {
            try {
                sc = Scenarios.load(config);
            } catch (IOException ex) {
                sc = null;
            }
        }
        List<Path> cats = config == null ? Catalogs.fromEnvironment(env) : sc == null ? List.of() : sc.catalogFiles(env);
        Extensions ext = sc == null ? Extensions.NONE : sc.extensions();
        e = new Entry(cfgMtime, sc, mtimes(cats), Catalogs.of(cats), Extensions.stamps(ext.classpath), ext);
        entries.put(key, e);
        return e;
    }

    private static List<Long> mtimes(List<Path> files) {
        return files.stream().map(ProjectLookup::mtime).toList();
    }

    private static long mtime(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return -1;
        }
    }
}
