package io.github.hutchkintoot.xslt.core;

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The stylesheet modules of a project: open editor buffers take precedence over files on disk.
 * Knows the xsl:include / xsl:import graph in both directions, following hrefs through the
 * project's XML catalogs.
 */
public final class Workspace {

    public record Link(XmlDoc.Element element, URI target, boolean isImport) {}

    public static final class Module {
        public final URI uri;
        public final String text;
        public final XmlDoc doc;
        public final List<Link> links = new ArrayList<>();
        /** The catalogs the links were resolved with. */
        final Catalogs catalogs;
        /** Symbol occurrences, computed once per module text (see Symbols.occurrences). */
        volatile List<Symbols.Ref> occurrences;

        Module(URI uri, String text, Catalogs catalogs) {
            this.uri = uri;
            this.text = text;
            this.catalogs = catalogs;
            this.doc = XmlDoc.parse(text);
            if (doc.root != null && doc.root.isXsl()) {
                for (XmlDoc.Element c : doc.root.children) {
                    if ((c.isXsl("include") || c.isXsl("import")) && c.attrValue("href") != null) {
                        try {
                            String href = c.attrValue("href").trim();
                            URI target = catalogs.map(href, uri);
                            if (target == null) target = uri.resolve(new URI(null, null, href, null));
                            target = norm(target);
                            links.add(new Link(c, target, c.isXsl("import")));
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }

        public double version() {
            return doc.versionNumber();
        }

        public Path path() {
            try {
                return Path.of(uri);
            } catch (RuntimeException e) {
                return null;
            }
        }
    }

    private record Cached(long mtime, Module module) {}

    private final Map<URI, String> open = new ConcurrentHashMap<>();
    private final Map<URI, Module> openModules = new ConcurrentHashMap<>();
    private final Map<URI, Cached> disk = new ConcurrentHashMap<>();
    private final List<Path> roots = new ArrayList<>();
    private volatile List<URI> scanned;
    private volatile long scannedAt;
    private static final long RESCAN_MS = 10_000;
    private final ProjectLookup project;

    public Workspace() {
        this(new ProjectLookup());
    }

    public Workspace(ProjectLookup project) {
        this.project = project;
    }

    /** The XML catalogs of the project a module belongs to. */
    public Catalogs catalogsFor(URI uri) {
        if (!"file".equals(uri.getScheme())) return Catalogs.NONE;
        try {
            return project.catalogs(Path.of(uri));
        } catch (RuntimeException e) {
            return Catalogs.NONE;
        }
    }

    /** The Java extensions of the project a module belongs to. */
    public Extensions extensionsFor(URI uri) {
        if (!"file".equals(uri.getScheme())) return Extensions.NONE;
        try {
            return project.extensions(Path.of(uri));
        } catch (RuntimeException e) {
            return Extensions.NONE;
        }
    }

    public void addRoot(Path root) {
        roots.add(root);
        scanned = null;
    }

    public void setOpen(URI uri, String text) {
        uri = norm(uri);
        open.put(uri, text);
        openModules.remove(uri);
    }

    public void close(URI uri) {
        uri = norm(uri);
        open.remove(uri);
        openModules.remove(uri);
    }

    /** The documents open in the editor. */
    public List<URI> openUris() {
        return List.copyOf(open.keySet());
    }

    public String openText(URI uri) {
        return open.get(norm(uri));
    }

    /** Called when files change on disk (created/deleted files change the scan). */
    public void invalidate(URI uri, boolean structural) {
        disk.remove(norm(uri));
        if (structural) scanned = null;
    }

    public static URI norm(URI uri) {
        if ("file".equals(uri.getScheme())) {
            try {
                return Path.of(uri).toAbsolutePath().normalize().toUri();
            } catch (RuntimeException ignored) {
            }
        }
        return uri.normalize();
    }

    /** The module for a URI, or null when it cannot be read. */
    public Module module(URI uri) {
        uri = norm(uri);
        Catalogs cat = catalogsFor(uri);
        String text = open.get(uri);
        if (text != null) {
            Module m = openModules.get(uri);
            if (m == null || !m.text.equals(text) || m.catalogs != cat) {
                m = new Module(uri, text, cat);
                openModules.put(uri, m);
            }
            return m;
        }
        if (!"file".equals(uri.getScheme())) return null;
        Path p = Path.of(uri);
        try {
            long mtime = Files.getLastModifiedTime(p).toMillis();
            Cached c = disk.get(uri);
            if (c != null && c.mtime == mtime && c.module.catalogs == cat) return c.module;
            Module m = new Module(uri, Files.readString(p), cat);
            disk.put(uri, new Cached(mtime, m));
            return m;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** All .xsl/.xslt files under the workspace roots plus open documents. */
    public List<URI> stylesheetFiles() {
        List<URI> s = scanned;
        if (s == null || System.currentTimeMillis() - scannedAt > RESCAN_MS) {
            Set<URI> found = new LinkedHashSet<>();
            for (Path root : roots) scan(root, found);
            s = new ArrayList<>(found);
            scanned = s;
            scannedAt = System.currentTimeMillis();
        }
        Set<URI> all = new LinkedHashSet<>(s);
        for (URI u : open.keySet()) {
            Module m = module(u);
            if (m != null && m.doc.isStylesheet()) all.add(u);
        }
        return new ArrayList<>(all);
    }

    private static final Set<String> SKIP_DIRS = Set.of(".git", "node_modules", "target", "build", ".idea", ".zed", ".xslt", ".vscode", "out", "dist");

    private static void scan(Path root, Set<URI> found) {
        if (!Files.isDirectory(root)) return;
        try {
            Files.walkFileTree(root, Set.of(), 12, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return !dir.equals(root) && SKIP_DIRS.contains(dir.getFileName().toString()) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    String n = file.getFileName().toString().toLowerCase();
                    if (n.endsWith(".xsl") || n.endsWith(".xslt")) found.add(norm(file.toUri()));
                    return found.size() > 5000 ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
        }
    }

    /** Modules that include or import the given one directly. */
    public List<URI> includers(URI uri) {
        uri = norm(uri);
        List<URI> out = new ArrayList<>();
        for (URI f : stylesheetFiles()) {
            Module m = module(f);
            if (m == null) continue;
            for (Link l : m.links) if (norm(l.target).equals(uri)) out.add(m.uri);
        }
        return out;
    }

    /** Top-level stylesheets (not included by anything) whose module tree contains uri; [uri] if none. */
    public List<URI> compileRoots(URI uri) {
        uri = norm(uri);
        Set<URI> seen = new LinkedHashSet<>();
        Set<URI> result = new LinkedHashSet<>();
        Deque<URI> todo = new ArrayDeque<>();
        todo.add(uri);
        while (!todo.isEmpty()) {
            URI u = todo.poll();
            if (!seen.add(u)) continue;
            List<URI> inc = includers(u);
            if (inc.isEmpty()) result.add(u);
            else todo.addAll(inc);
        }
        if (result.isEmpty()) result.add(uri); // cycle
        return new ArrayList<>(result);
    }

    /** The module and everything it includes/imports, transitively, in document order. */
    public List<Module> closure(URI uri) {
        List<Module> out = new ArrayList<>();
        Set<URI> seen = new LinkedHashSet<>();
        collect(norm(uri), seen, out);
        return out;
    }

    private void collect(URI uri, Set<URI> seen, List<Module> out) {
        if (!seen.add(uri)) return;
        Module m = module(uri);
        if (m == null) return;
        out.add(m);
        for (Link l : m.links) collect(norm(l.target), seen, out);
    }

    /** Every module of every stylesheet tree that contains uri: the scope for symbol lookups. */
    public List<Module> tree(URI uri) {
        Set<URI> seen = new LinkedHashSet<>();
        List<Module> out = new ArrayList<>();
        for (URI root : compileRoots(uri)) {
            for (Module m : closure(root)) if (seen.add(m.uri)) out.add(m);
        }
        if (seen.add(norm(uri))) {
            Module m = module(uri);
            if (m != null) out.add(0, m);
        }
        return out;
    }
}
