package io.github.hutchkintoot.xslt.core;

import net.sf.saxon.Configuration;
import net.sf.saxon.lib.Initializer;
import net.sf.saxon.s9api.Processor;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * A project's Java extensions: Saxon {@link Initializer}s (the same as Saxon's {@code -init:} option),
 * loaded from the project's {@code classpath}. An initializer typically registers integrated extension
 * functions with {@code Configuration.registerExtensionFunction}.
 *
 * <p>The classes are loaded by a class loader of their own whose parent is xslt-tools' own, so Saxon
 * itself always comes from xslt-tools (a copy of Saxon in a project jar is never used).
 */
public final class Extensions {

    public static final Extensions NONE = new Extensions(List.of(), List.of());

    /** Thrown when the extensions cannot be loaded or an initializer fails. */
    public static final class ExtensionsException extends Exception {
        public ExtensionsException(String msg, Throwable cause) {
            super(msg, cause);
        }
    }

    public final List<Path> classpath;
    public final List<String> initializers;
    private ClassLoader loader;
    private List<Class<? extends Initializer>> classes;

    private Extensions(List<Path> classpath, List<String> initializers) {
        this.classpath = List.copyOf(classpath);
        this.initializers = List.copyOf(initializers);
    }

    public static Extensions of(List<Path> classpath, List<String> initializers) {
        if ((classpath == null || classpath.isEmpty()) && (initializers == null || initializers.isEmpty())) return NONE;
        return new Extensions(classpath == null ? List.of() : classpath, initializers == null ? List.of() : initializers);
    }

    /** True when there is no initializer to run (a classpath alone does nothing). */
    public boolean isEmpty() {
        return initializers.isEmpty();
    }

    /**
     * Loads the classpath and the initializer classes and checks that they are initializers, without
     * running them. Done once; later calls return at once.
     */
    public synchronized void load() throws ExtensionsException {
        if (classes != null) return;
        List<URL> urls = new ArrayList<>();
        for (Path p : classpath) {
            if (!Files.exists(p)) throw new ExtensionsException("classpath entry not found: " + p, null);
            try {
                urls.add(p.toUri().toURL());
            } catch (MalformedURLException e) {
                throw new ExtensionsException("bad classpath entry: " + p, e);
            }
        }
        ClassLoader parent = Extensions.class.getClassLoader();
        ClassLoader l = urls.isEmpty() ? parent : new URLClassLoader("xslt-extensions", urls.toArray(URL[]::new), parent);
        List<Class<? extends Initializer>> cs = new ArrayList<>();
        for (String name : initializers) {
            Class<?> c;
            try {
                c = Class.forName(name, false, l);
            } catch (ClassNotFoundException | LinkageError e) {
                throw new ExtensionsException("initializer class " + name + " not found on the classpath " + classpath
                        + (e instanceof LinkageError ? " (" + e + ")" : ""), e);
            }
            if (!Initializer.class.isAssignableFrom(c)) {
                throw new ExtensionsException("initializer class " + name + " does not implement " + Initializer.class.getName(), null);
            }
            try {
                c.getConstructor();
            } catch (NoSuchMethodException e) {
                throw new ExtensionsException("initializer class " + name + " has no public no-argument constructor", e);
            }
            cs.add(c.asSubclass(Initializer.class));
        }
        loader = l;
        classes = cs;
    }

    /** Runs the initializers on the processor's configuration; Saxon also loads classes it is told about through our loader. */
    public void applyTo(Processor processor) throws ExtensionsException {
        if (isEmpty() && classpath.isEmpty()) return;
        load();
        Configuration config = processor.getUnderlyingConfiguration();
        config.getDynamicLoader().setClassLoader(loader);
        Thread t = Thread.currentThread();
        ClassLoader old = t.getContextClassLoader();
        t.setContextClassLoader(loader);
        try {
            for (Class<? extends Initializer> c : classes) {
                Initializer init;
                try {
                    init = c.getConstructor().newInstance();
                } catch (InvocationTargetException e) {
                    throw new ExtensionsException("initializer " + c.getName() + " failed: " + describe(e.getCause()), e.getCause());
                } catch (ReflectiveOperationException e) {
                    throw new ExtensionsException("initializer " + c.getName() + " cannot be created: " + describe(e), e);
                }
                try {
                    init.initialize(config);
                } catch (Exception | LinkageError e) {
                    throw new ExtensionsException("initializer " + c.getName() + " failed: " + describe(e), e);
                }
            }
        } finally {
            t.setContextClassLoader(old);
        }
    }

    private static String describe(Throwable e) {
        if (e == null) return "unknown error";
        return e.getMessage() == null ? e.toString() : e.getClass().getSimpleName() + ": " + e.getMessage();
    }

    /**
     * Something that changes when a classpath entry does: a jar's modification time, or for a folder the
     * newest modification time of anything in it.
     */
    static List<Long> stamps(List<Path> classpath) {
        List<Long> out = new ArrayList<>();
        for (Path p : classpath) {
            try {
                if (Files.isDirectory(p)) {
                    try (Stream<Path> s = Files.walk(p)) {
                        out.add(s.mapToLong(f -> {
                            try {
                                return Files.getLastModifiedTime(f).toMillis();
                            } catch (IOException e) {
                                return 0;
                            }
                        }).max().orElse(0));
                    }
                } else {
                    out.add(Files.getLastModifiedTime(p).toMillis());
                }
            } catch (IOException | RuntimeException e) {
                out.add(-1L);
            }
        }
        return out;
    }
}
