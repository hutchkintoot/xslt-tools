package io.github.hutchkintoot.xslt.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Everything needed to run one transformation. */
public final class RunRequest {
    public String name;
    public Path stylesheet;
    public Path source;
    public Path output;
    /** Parameter values; a key starting with '?' means the value is an XPath expression (as in Saxon's CLI). */
    public Map<String, String> params = new LinkedHashMap<>();
    /** Named template to start with; "" or "#default" means the default initial template. */
    public String initialTemplate;
    public String initialMode;
    /** XML catalogs; empty for none. */
    public List<Path> catalogs = List.of();
    /** Jars and class folders for the extensions; empty for none. */
    public List<Path> classpath = List.of();
    /** Saxon initializer class names; empty for none. */
    public List<String> initializers = List.of();

    public static RunRequest of(Scenarios.Scenario s) {
        RunRequest r = new RunRequest();
        r.name = s.name;
        r.stylesheet = s.stylesheet;
        r.source = s.source;
        r.output = s.output;
        r.params.putAll(s.params);
        r.initialTemplate = s.initialTemplate;
        r.initialMode = s.initialMode;
        return r;
    }

    /** Takes the project-wide settings (catalogs, extensions) from a scenario file. */
    public void useProject(Scenarios scenarios) {
        catalogs = scenarios.catalogFiles();
        classpath = List.copyOf(scenarios.classpath);
        initializers = List.copyOf(scenarios.initializers);
    }

    public Catalogs catalogs() {
        return Catalogs.of(catalogs);
    }

    public Extensions extensions() {
        return Extensions.of(classpath, initializers);
    }

    /** Thrown when nothing says how to run a file. */
    public static final class Unresolvable extends Exception {
        public Unresolvable(String msg) {
            super(msg);
        }
    }

    /**
     * Works out how to run {@code file}: a named scenario, else the first scenario that mentions the
     * file, else (stylesheet) its initial template, else (XML document) its xml-stylesheet PI.
     */
    public static RunRequest resolve(Path file, String scenarioName, Scenarios scenarios) throws IOException, Unresolvable {
        RunRequest r = resolveRun(file, scenarioName, scenarios);
        r.useProject(scenarios);
        return r;
    }

    private static RunRequest resolveRun(Path file, String scenarioName, Scenarios scenarios) throws IOException, Unresolvable {
        file = file.toAbsolutePath().normalize();
        if (scenarioName != null) {
            return scenarios.named(scenarioName).map(RunRequest::of)
                    .orElseThrow(() -> new Unresolvable("no scenario named '" + scenarioName + "' in " + scenarios.file));
        }
        List<Scenarios.Scenario> matching = scenarios.forFile(file);
        if (!matching.isEmpty()) return of(matching.get(0));

        XmlDoc doc = XmlDoc.parse(Files.readString(file));
        RunRequest r = new RunRequest();
        r.name = file.getFileName().toString();
        if (doc.isStylesheet() || doc.isSimplifiedStylesheet()) {
            r.stylesheet = file;
            String it = initialTemplateOf(doc);
            if (it == null) {
                throw new Unresolvable(file + ": no source document. Add a scenario to "
                        + scenarios.file
                        + " or give the stylesheet a template named xsl:initial-template (3.0) or main.");
            }
            r.initialTemplate = it;
            return r;
        }
        Path xsl = xmlStylesheetPi(doc, file);
        if (xsl == null) {
            throw new Unresolvable(file + ": not a stylesheet, no scenario uses it as a source, and it has no <?xml-stylesheet?> processing instruction.");
        }
        r.stylesheet = xsl;
        r.source = file;
        return r;
    }

    /** "xsl:initial-template" or "main" if the stylesheet (module) declares one, else null. */
    public static String initialTemplateOf(XmlDoc doc) {
        if (doc.root == null || !doc.root.isXsl()) return null;
        String found = null;
        for (XmlDoc.Element t : doc.root.xslChildren("template")) {
            String n = t.attrValue("name");
            if (n == null) continue;
            n = n.trim();
            if (n.equals(doc.xslPrefix() + ":initial-template") || n.equals("Q{" + XmlDoc.XSL_NS + "}initial-template")) return "#default";
            if (n.equals("main")) found = "main";
        }
        return found;
    }

    private static final Pattern PSEUDO_ATT = Pattern.compile("(\\w+)\\s*=\\s*(\"([^\"]*)\"|'([^']*)')");

    static Path xmlStylesheetPi(XmlDoc doc, Path file) {
        for (XmlDoc.ProcessingInstruction pi : doc.pis) {
            if (!pi.target.equals("xml-stylesheet")) continue;
            Map<String, String> atts = new LinkedHashMap<>();
            Matcher m = PSEUDO_ATT.matcher(pi.data);
            while (m.find()) atts.put(m.group(1), m.group(3) != null ? m.group(3) : m.group(4));
            String type = atts.getOrDefault("type", "");
            String href = atts.get("href");
            if (href == null || type.contains("css")) continue;
            if (href.startsWith("file:")) return Path.of(java.net.URI.create(href));
            return file.getParent().resolve(href).normalize();
        }
        return null;
    }
}
