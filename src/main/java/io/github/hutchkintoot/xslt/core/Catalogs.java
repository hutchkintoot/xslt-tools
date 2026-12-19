package io.github.hutchkintoot.xslt.core;

import net.sf.saxon.lib.ConfigurableResourceResolver;
import net.sf.saxon.s9api.Processor;
import org.xmlresolver.CatalogManager;
import org.xmlresolver.ResolverFeature;
import org.xmlresolver.XMLResolverConfiguration;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The XML catalogs (OASIS XML Catalogs) of a project, from the {@code catalogs} list of its scenario file
 * or else from {@code XML_CATALOG_FILES}. Saxon uses them for everything it loads; the language server
 * uses {@link #map} to follow xsl:include and xsl:import through them.
 */
public final class Catalogs {

    public static final Catalogs NONE = new Catalogs(List.of());

    public final List<Path> files;
    private final List<String> uris;
    private final CatalogManager manager;

    private Catalogs(List<Path> files) {
        this.files = List.copyOf(files);
        this.uris = this.files.stream().map(p -> p.toUri().toString()).toList();
        if (uris.isEmpty()) {
            manager = null;
        } else {
            // no property files: only the catalogs given here, whatever the environment says
            XMLResolverConfiguration cfg = new XMLResolverConfiguration(List.of(), uris);
            cfg.setFeature(ResolverFeature.CATALOG_FILES, uris);
            cfg.setFeature(ResolverFeature.CLASSPATH_CATALOGS, false);
            manager = cfg.getFeature(ResolverFeature.CATALOG_MANAGER);
        }
    }

    public static Catalogs of(List<Path> files) {
        return files == null || files.isEmpty() ? NONE : new Catalogs(files);
    }

    public boolean isEmpty() {
        return uris.isEmpty();
    }

    /** Makes the processor resolve stylesheet modules, documents and entities through these catalogs. */
    public void applyTo(Processor processor) {
        if (isEmpty()) return;
        if (processor.getUnderlyingConfiguration().getResourceResolver() instanceof ConfigurableResourceResolver r) {
            r.setFeature(ResolverFeature.CATALOG_FILES, uris);
        }
    }

    /**
     * The URI the catalogs map {@code href} to, resolved against {@code base} first; null when no entry
     * matches. Nothing is read but the catalogs.
     */
    public URI map(String href, URI base) {
        if (manager == null || href == null) return null;
        try {
            URI abs = base == null ? new URI(href) : base.resolve(new URI(null, null, href, null));
            URI mapped = manager.lookupURI(abs.toString());
            if (mapped == null && !abs.toString().equals(href)) mapped = manager.lookupURI(href);
            return mapped;
        } catch (Exception e) {
            return null;
        }
    }

    /** Catalog files from {@code XML_CATALOG_FILES}: separated by ';' or whitespace, relative to the working folder. */
    public static List<Path> fromEnvironment(Map<String, String> env) {
        String v = env.get("XML_CATALOG_FILES");
        List<Path> out = new ArrayList<>();
        if (v == null) return out;
        for (String s : v.trim().split("[;\\s]+")) {
            if (s.isEmpty()) continue;
            try {
                out.add(s.startsWith("file:") ? Path.of(URI.create(s)) : Path.of(s).toAbsolutePath().normalize());
            } catch (RuntimeException ignored) {
            }
        }
        return out;
    }

    /**
     * Finds the catalogs for files in a project, for the language server. Keeps one {@link Catalogs} per
     * scenario file, and a new one only when that file or one of its catalogs changes on disk, so callers
     * can tell by identity whether what they computed with it is still good.
     */
    public static final class Lookup {
        private static final long DIR_TTL_MS = 2_000;

        private record Dir(long at, Path config) {}

        private record Entry(long configMtime, List<Long> catalogMtimes, Catalogs catalogs) {}

        private final Map<String, String> env;
        private final Map<Path, Dir> dirs = new ConcurrentHashMap<>();
        private final Map<String, Entry> entries = new ConcurrentHashMap<>();

        public Lookup() {
            this(System.getenv());
        }

        public Lookup(Map<String, String> env) {
            this.env = env;
        }

        /** The catalogs for a file (or folder); {@link #NONE} when there are none. */
        public Catalogs forFile(Path file) {
            Path dir = Files.isDirectory(file) ? file : file.toAbsolutePath().getParent();
            if (dir == null) return NONE;
            long now = System.currentTimeMillis();
            Dir d = dirs.get(dir);
            if (d == null || now - d.at > DIR_TTL_MS) {
                d = new Dir(now, Scenarios.configFile(dir));
                dirs.put(dir, d);
            }
            String key = d.config == null ? "" : d.config.toString();
            long cfgMtime = d.config == null ? 0 : mtime(d.config);
            Entry e = entries.get(key);
            if (e == null || e.configMtime != cfgMtime) {
                List<Path> files;
                if (d.config == null) {
                    files = fromEnvironment(env);
                } else {
                    try {
                        files = Scenarios.load(d.config).catalogFiles(env);
                    } catch (IOException ex) {
                        files = List.of();
                    }
                }
                e = new Entry(cfgMtime, mtimes(files), of(files));
                entries.put(key, e);
            } else if (!e.catalogMtimes.equals(mtimes(e.catalogs.files))) {
                // a catalog changed: parse it again
                e = new Entry(cfgMtime, mtimes(e.catalogs.files), of(e.catalogs.files));
                entries.put(key, e);
            }
            return e.catalogs;
        }

        private static List<Long> mtimes(List<Path> files) {
            return files.stream().map(Lookup::mtime).toList();
        }

        private static long mtime(Path p) {
            try {
                return Files.getLastModifiedTime(p).toMillis();
            } catch (IOException e) {
                return -1;
            }
        }
    }
}
