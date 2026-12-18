package io.github.hutchkintoot.xslt.core;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** What exists in each XSLT version: instructions, their attributes, and XPath functions. */
public final class Catalogue {

    public record AttrDef(String name, boolean required, double since, List<String> values) {}

    public record ElementDef(String name, double since, String kind, List<String> parents, List<AttrDef> attrs, String doc) {
        public AttrDef attr(String n) {
            for (AttrDef a : attrs) if (a.name.equals(n)) return a;
            return null;
        }

        public boolean isDeclaration() {
            return kind.equals("decl") || name.equals("variable") || name.equals("param");
        }
    }

    public record FunctionDef(String name, double since, List<String> signatures, String doc) {
        public String prefix() {
            int i = name.indexOf(':');
            return i < 0 ? "" : name.substring(0, i);
        }

        public String localName() {
            int i = name.indexOf(':');
            return i < 0 ? name : name.substring(i + 1);
        }
    }

    /** Attributes whose whole value is an XPath expression or pattern. */
    public static final Set<String> XPATH_ATTRS = Set.of("select", "test", "match", "group-by", "group-adjacent",
            "group-starting-with", "group-ending-with", "use", "use-when", "value", "from", "count", "initial-value",
            "key", "for-each-item", "for-each-source", "xpath", "context-item", "with-params", "namespace-context");

    /** Attributes holding a sequence type. */
    public static final Set<String> TYPE_ATTRS = Set.of("as");

    public static final List<String> ATOMIC_TYPES = List.of("xs:string", "xs:boolean", "xs:integer", "xs:decimal",
            "xs:double", "xs:float", "xs:date", "xs:dateTime", "xs:time", "xs:duration", "xs:dayTimeDuration",
            "xs:yearMonthDuration", "xs:anyURI", "xs:QName", "xs:NCName", "xs:anyAtomicType", "xs:untypedAtomic",
            "xs:base64Binary", "xs:hexBinary", "xs:positiveInteger", "xs:nonNegativeInteger", "xs:token", "xs:language");

    public static final List<String> ITEM_TYPES = List.of("item()", "node()", "element()", "attribute()", "text()",
            "comment()", "processing-instruction()", "document-node()", "empty-sequence()", "function(*)", "map(*)",
            "array(*)", "namespace-node()");

    private static Catalogue instance;

    public final Map<String, ElementDef> elements = new LinkedHashMap<>();
    public final Map<String, FunctionDef> functions = new LinkedHashMap<>();

    public static synchronized Catalogue get() {
        if (instance == null) instance = new Catalogue();
        return instance;
    }

    private Catalogue() {
        for (String line : lines("elements.txt")) {
            String[] f = line.split("\\|", -1);
            List<String> parents = new ArrayList<>();
            String kind = f[2];
            if (kind.startsWith("child:")) {
                parents.addAll(List.of(kind.substring(6).split("/")));
                kind = "child";
            }
            List<AttrDef> attrs = new ArrayList<>();
            if (!f[3].isBlank()) {
                for (String a : f[3].split(",")) {
                    List<String> values = List.of();
                    int eq = a.indexOf('=');
                    if (eq >= 0) {
                        values = List.of(a.substring(eq + 1).split("/"));
                        a = a.substring(0, eq);
                    }
                    double since = 0;
                    int at = a.indexOf('@');
                    if (at >= 0) {
                        since = Double.parseDouble(a.substring(at + 1));
                        a = a.substring(0, at);
                    }
                    boolean req = a.endsWith("!");
                    if (req) a = a.substring(0, a.length() - 1);
                    attrs.add(new AttrDef(a, req, since, values));
                }
            }
            double since = Double.parseDouble(f[1]);
            attrs = attrs.stream().map(a -> new AttrDef(a.name(), a.required(), Math.max(a.since(), since), a.values())).toList();
            elements.put(f[0], new ElementDef(f[0], since, kind, parents, attrs, f[4]));
        }
        for (String line : lines("functions.txt")) {
            String[] f = line.split("\\|", -1);
            String sig = f[0];
            String name = sig.substring(0, sig.indexOf('('));
            double since = Double.parseDouble(f[1]);
            FunctionDef old = functions.get(name);
            if (old == null) {
                functions.put(name, new FunctionDef(name, since, new ArrayList<>(List.of(sig)), f[2]));
            } else {
                old.signatures().add(sig);
                if (since < old.since()) functions.put(name, new FunctionDef(name, since, old.signatures(), old.doc()));
            }
        }
    }

    private static List<String> lines(String resource) {
        List<String> out = new ArrayList<>();
        try (InputStream in = Catalogue.class.getResourceAsStream("/io/github/hutchkintoot/xslt/" + resource);
             BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String l;
            while ((l = r.readLine()) != null) {
                if (!l.isBlank() && !l.startsWith("#")) out.add(l);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    public ElementDef element(String localName) {
        return elements.get(localName);
    }

    public FunctionDef function(String name) {
        if (name.startsWith("fn:")) name = name.substring(3);
        return functions.get(name);
    }

    /** XSLT elements allowed as children of an element with the given XSLT local name (null: literal result element). */
    public List<ElementDef> childrenOf(String parentXslLocal, double version) {
        List<ElementDef> out = new ArrayList<>();
        boolean topLevel = parentXslLocal != null && (parentXslLocal.equals("stylesheet")
                || parentXslLocal.equals("transform") || parentXslLocal.equals("package"));
        for (ElementDef e : elements.values()) {
            if (e.since() > version + 1e-9) continue;
            boolean ok;
            if (e.kind().equals("root")) ok = false;
            else if (topLevel) ok = e.isDeclaration() || (e.kind().equals("child") && e.parents().contains(parentXslLocal));
            else if (parentXslLocal != null && parentXslLocal.equals("choose")) ok = e.parents().contains("choose");
            else if (e.kind().equals("decl")) ok = false;
            else if (e.kind().equals("child")) ok = parentXslLocal != null && e.parents().contains(parentXslLocal);
            else ok = true; // instructions
            if (ok) out.add(e);
        }
        return out;
    }

    public static double parseVersion(String v) {
        try {
            return Double.parseDouble(v.trim());
        } catch (RuntimeException e) {
            return 3.0;
        }
    }

    public static String versionLabel(double v) {
        return v < 1.5 ? "1.0" : v < 2.5 ? "2.0" : "3.0";
    }
}
