package io.github.hutchkintoot.xslt.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Transformation scenarios, read from {@code .xslt/scenarios.json} in the project, or from
 * {@code .zed/xslt.json} (searched upwards from the file being run; the first folder holding
 * either wins, and {@code .xslt/scenarios.json} wins within a folder). Relative paths are
 * resolved against the folder holding {@code .xslt} or {@code .zed}. A top-level {@code catalogs}
 * list names the project's XML catalogs; {@code classpath} and {@code initializer} name its Java
 * extensions (see {@link Extensions}).
 */
public final class Scenarios {

    /** Editor-neutral location; also the one suggested when there is no scenario file yet. */
    public static final String CONFIG = ".xslt/scenarios.json";
    /** Location used by the Zed extension. */
    public static final String ZED_CONFIG = ".zed/xslt.json";

    public static final class Scenario {
        public String name;
        public Path stylesheet;
        public Path source;
        public Path output;
        public final Map<String, String> params = new LinkedHashMap<>();
        public String initialTemplate;
        public String initialMode;

        @Override
        public String toString() {
            return name;
        }
    }

    public final Path root;
    /** The scenario file, or where one would go if there is none. */
    public final Path file;
    public final List<Scenario> list = new ArrayList<>();
    /** The project's XML catalogs, from the top-level {@code catalogs} list (empty when there is none). */
    public final List<Path> catalogs = new ArrayList<>();
    /** Jars and class folders for the project's extensions, from the top-level {@code classpath}. */
    public final List<Path> classpath = new ArrayList<>();
    /** Saxon initializer class names, from the top-level {@code initializer} (a name or a list). */
    public final List<String> initializers = new ArrayList<>();

    private Scenarios(Path root, Path file) {
        this.root = root;
        this.file = file;
    }

    /** Finds the nearest scenario file above {@code start}; returns an empty set if none. */
    public static Scenarios find(Path start) throws IOException {
        Path dir = Files.isDirectory(start) ? start : start.toAbsolutePath().getParent();
        Path cfg = configFile(dir);
        return cfg != null ? load(cfg) : new Scenarios(dir, dir.resolve(CONFIG));
    }

    /** The nearest scenario file in {@code dir} or above it, or null if there is none. */
    public static Path configFile(Path dir) {
        for (Path d = dir.toAbsolutePath(); d != null; d = d.getParent()) {
            for (String name : List.of(CONFIG, ZED_CONFIG)) {
                Path cfg = d.resolve(name);
                if (Files.isRegularFile(cfg)) return cfg;
            }
        }
        return null;
    }

    public static Scenarios load(Path cfg) throws IOException {
        Path root = cfg.toAbsolutePath().getParent().getParent();
        Scenarios s = new Scenarios(root, cfg.toAbsolutePath());
        JsonElement json;
        try {
            json = JsonParser.parseString(stripComments(Files.readString(cfg)));
        } catch (RuntimeException e) {
            throw new IOException(cfg + ": invalid JSON: " + e.getMessage(), e);
        }
        if (!json.isJsonObject()) return s;
        JsonObject top = json.getAsJsonObject();
        for (String c : strings(top.get("catalogs"))) s.catalogs.add(s.path(c));
        for (String c : strings(top.get("classpath"))) s.classpath.add(s.path(c));
        s.initializers.addAll(strings(top.get("initializer")));
        s.catalogs.removeIf(java.util.Objects::isNull);
        s.classpath.removeIf(java.util.Objects::isNull);
        if (!json.getAsJsonObject().has("scenarios")) return s;
        for (JsonElement el : json.getAsJsonObject().getAsJsonArray("scenarios")) {
            s.list.add(s.fromJson(el.getAsJsonObject()));
        }
        return s;
    }

    public Scenario fromJson(JsonObject o) {
        Scenario sc = new Scenario();
        sc.name = str(o, "name");
        sc.stylesheet = path(str(o, "stylesheet"));
        sc.source = path(str(o, "source"));
        sc.output = path(str(o, "output"));
        sc.initialTemplate = str(o, "initialTemplate");
        sc.initialMode = str(o, "initialMode");
        if (o.has("params") && o.get("params").isJsonObject()) {
            for (var e : o.getAsJsonObject("params").entrySet()) {
                sc.params.put(e.getKey(), e.getValue().isJsonPrimitive() ? e.getValue().getAsString() : e.getValue().toString());
            }
        }
        if (sc.name == null) sc.name = sc.stylesheet == null ? "scenario" : sc.stylesheet.getFileName().toString();
        return sc;
    }

    /** A string, or the strings of a list; blanks left out. */
    private static List<String> strings(JsonElement e) {
        List<String> out = new ArrayList<>();
        if (e == null || e.isJsonNull()) return out;
        if (e.isJsonArray()) {
            for (JsonElement c : e.getAsJsonArray()) {
                if (c.isJsonPrimitive() && !c.getAsString().isBlank()) out.add(c.getAsString().trim());
            }
        } else if (e.isJsonPrimitive() && !e.getAsString().isBlank()) {
            out.add(e.getAsString().trim());
        }
        return out;
    }

    private static String str(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? null : e.getAsString();
    }

    private Path path(String p) {
        if (p == null || p.isBlank()) return null;
        if (p.startsWith("~/")) p = System.getProperty("user.home") + p.substring(1);
        return root.resolve(p).normalize();
    }

    /** The catalogs to use: this project's, or else those in {@code XML_CATALOG_FILES}. */
    public List<Path> catalogFiles() {
        return catalogFiles(System.getenv());
    }

    public List<Path> catalogFiles(Map<String, String> env) {
        return catalogs.isEmpty() ? Catalogs.fromEnvironment(env) : List.copyOf(catalogs);
    }

    /** The project's extensions (no environment fallback: they run code). */
    public Extensions extensions() {
        return Extensions.of(classpath, initializers);
    }

    public Optional<Scenario> named(String name) {
        return list.stream().filter(s -> s.name.equals(name)).findFirst();
    }

    public List<Scenario> forStylesheet(Path file) {
        Path f = file.toAbsolutePath().normalize();
        return list.stream().filter(s -> f.equals(s.stylesheet)).toList();
    }

    public List<Scenario> forSource(Path file) {
        Path f = file.toAbsolutePath().normalize();
        return list.stream().filter(s -> f.equals(s.source)).toList();
    }

    /** Scenarios relevant to a file: those naming it as stylesheet or source. */
    public List<Scenario> forFile(Path file) {
        List<Scenario> out = new ArrayList<>(forStylesheet(file));
        for (Scenario s : forSource(file)) if (!out.contains(s)) out.add(s);
        return out;
    }

    /** JSON with // line comments (as many editors' settings files allow). */
    static String stripComments(String s) {
        StringBuilder sb = new StringBuilder();
        boolean inStr = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                sb.append(c);
                if (c == '\\' && i + 1 < s.length()) sb.append(s.charAt(++i));
                else if (c == '"') inStr = false;
            } else if (c == '"') {
                inStr = true;
                sb.append(c);
            } else if (c == '/' && i + 1 < s.length() && s.charAt(i + 1) == '/') {
                while (i < s.length() && s.charAt(i) != '\n') i++;
                sb.append('\n');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
