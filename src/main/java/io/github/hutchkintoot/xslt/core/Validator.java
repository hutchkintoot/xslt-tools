package io.github.hutchkintoot.xslt.core;

import net.sf.saxon.s9api.Processor;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.XsltCompiler;
import net.sf.saxon.lib.Feature;

import javax.xml.transform.Source;
import javax.xml.transform.stream.StreamSource;
import java.io.StringReader;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compiles stylesheets with Saxon, reading unsaved editor buffers, and reports problems per file.
 * Also adds version-portability warnings (e.g. XSLT 2.0 features in a version="1.0" stylesheet).
 */
public final class Validator {

    public enum Severity { ERROR, WARNING, INFO }

    /** 0-based [start, end) offsets into the module text. */
    public record Problem(URI uri, int start, int end, Severity severity, String code, String message) {}

    private final Workspace ws;

    public Validator(Workspace ws) {
        this.ws = ws;
    }

    /**
     * Validates the stylesheet trees containing uri. Returns problems for every module of those
     * trees (an empty list for modules that are fine), so stale diagnostics can be cleared.
     */
    public Map<URI, List<Problem>> validate(URI uri) {
        uri = Workspace.norm(uri);
        Map<URI, List<Problem>> out = new LinkedHashMap<>();
        for (URI root : ws.compileRoots(uri)) {
            for (Workspace.Module m : ws.closure(root)) out.putIfAbsent(m.uri, new ArrayList<>());
            compile(root, out);
        }
        out.putIfAbsent(uri, new ArrayList<>());
        Workspace.Module self = ws.module(uri);
        if (self != null) out.get(uri).addAll(portability(self));
        // a module that is only ever compiled as part of another tree still gets its portability hints
        for (URI u : new ArrayList<>(out.keySet())) {
            if (u.equals(uri)) continue;
            Workspace.Module m = ws.module(u);
            if (m != null && ws.openText(u) != null) out.get(u).addAll(portability(m));
        }
        return out;
    }

    private void compile(URI root, Map<URI, List<Problem>> out) {
        Workspace.Module rootModule = ws.module(root);
        if (rootModule == null || !(rootModule.doc.isStylesheet() || rootModule.doc.isSimplifiedStylesheet())) return;
        Processor proc = new Processor(false);
        proc.setConfigurationProperty(Feature.LINE_NUMBERING, true);
        Catalogs catalogs = ws.catalogsFor(root);
        catalogs.applyTo(proc);
        XsltCompiler c = proc.newXsltCompiler();
        c.setURIResolver((href, base) -> {
            try {
                URI from = base == null || base.isEmpty() ? root : new URI(base);
                URI target = catalogs.map(href, from);
                if (target == null) target = from.resolve(new URI(null, null, href, null));
                target = Workspace.norm(target);
                String text = ws.openText(target);
                if (text != null) {
                    StreamSource s = new StreamSource(new StringReader(text));
                    s.setSystemId(target.toString());
                    return s;
                }
            } catch (Exception ignored) {
            }
            return null; // default resolution
        });
        List<SaxonRunner.Diag> diags = new ArrayList<>();
        c.setErrorReporter(e -> diags.add(SaxonRunner.Diag.of(e)));
        try {
            Source src = new StreamSource(new StringReader(rootModule.text));
            src.setSystemId(root.toString());
            c.compile(src);
        } catch (SaxonApiException e) {
            if (diags.isEmpty()) diags.add(SaxonRunner.Diag.of(e));
        } catch (RuntimeException e) {
            diags.add(new SaxonRunner.Diag(root.toString(), 1, 0, null, "internal error: " + e, false));
        }
        for (SaxonRunner.Diag d : diags) {
            URI u;
            try {
                u = d.systemId() == null ? root : Workspace.norm(new URI(d.systemId()));
            } catch (Exception e) {
                u = root;
            }
            Workspace.Module m = ws.module(u);
            if (m == null) {
                m = rootModule;
                u = root;
            }
            out.computeIfAbsent(u, k -> new ArrayList<>()).add(locate(m, d));
        }
    }

    private static final Pattern ATTR_IN_MSG = Pattern.compile("(?:xsl:[\\w-]+|\\w[\\w:-]*)/@([\\w:-]+)");

    /** Turns Saxon's line/column into a useful range: the attribute named in the message, or the element name. */
    static Problem locate(Workspace.Module m, SaxonRunner.Diag d) {
        XmlDoc doc = m.doc;
        Severity sev = d.warning() ? Severity.WARNING : Severity.ERROR;
        String msg = cleanMessage(d.message());
        if (d.line() <= 0) return new Problem(m.uri, 0, 0, sev, d.code(), msg);
        int line0 = d.line() - 1;
        int col0 = Math.max(0, d.column() - 1);
        int pos = doc.offset(line0, col0);
        // XML parse errors point at the exact character
        if (d.code() != null && d.code().startsWith("SXXP")) return new Problem(m.uri, pos, Math.min(pos + 1, doc.text.length()), sev, d.code(), msg);
        XmlDoc.Element el = elementForLine(doc, line0, d.column() > 0 ? pos : -1);
        if (el == null) {
            int ls = doc.offset(line0, 0);
            int le = doc.offset(line0, Integer.MAX_VALUE);
            while (ls < le && Character.isWhitespace(doc.text.charAt(ls))) ls++;
            return new Problem(m.uri, ls, le, sev, d.code(), msg);
        }
        Matcher am = ATTR_IN_MSG.matcher(d.message());
        if (am.find()) {
            XmlDoc.Attr a = el.attr(am.group(1));
            if (a != null && a.valueStart >= 0) return new Problem(m.uri, a.valueStart, Math.max(a.valueStart, a.valueEnd), sev, d.code(), msg);
        }
        // the name the message is about ($var, a function name), found in one of the attributes
        for (String needle : namesInMessage(d.message())) {
            for (XmlDoc.Attr a : el.attrs) {
                if (a.valueStart < 0) continue;
                int i = indexOfToken(doc.text, needle, a.valueStart, a.valueEnd);
                if (i >= 0) return new Problem(m.uri, i, i + needle.length(), sev, d.code(), msg);
            }
        }
        // an XPath error on an element with a single XPath attribute
        if (d.code() != null && d.code().startsWith("XP") && el.isXsl()) {
            List<XmlDoc.Attr> xp = el.attrs.stream().filter(a -> Catalogue.XPATH_ATTRS.contains(a.name) && a.valueStart >= 0).toList();
            if (xp.size() == 1) return new Problem(m.uri, xp.get(0).valueStart, xp.get(0).valueEnd, sev, d.code(), msg);
        }
        return new Problem(m.uri, el.nameStart, el.nameEnd, sev, d.code(), msg);
    }

    /** The element whose start tag ends on (or spans) the given line; Saxon reports that line. */
    static XmlDoc.Element elementForLine(XmlDoc doc, int line0, int pos) {
        XmlDoc.Element best = null;
        for (XmlDoc.Element e : doc.all) {
            int sl = doc.line(e.start);
            int el = doc.line(e.startTagEnd >= 0 ? e.startTagEnd - 1 : e.nameEnd);
            if (sl <= line0 && line0 <= el) {
                if (pos >= 0 && e.startTagEnd >= 0 && pos > e.startTagEnd) continue;
                if (best == null || e.start > best.start) best = e;
            }
        }
        return best;
    }

    private static final Pattern VAR_IN_MSG = Pattern.compile("\\$[\\p{L}_][\\w.\\-]*(?::[\\p{L}_][\\w.\\-]*)?");
    private static final Pattern FN_IN_MSG = Pattern.compile("function (?:named )?(?:Q\\{[^}]*\\})?([\\p{L}_][\\w.\\-:]*)\\(\\)");

    static List<String> namesInMessage(String msg) {
        List<String> out = new ArrayList<>();
        if (msg == null) return out;
        Matcher v = VAR_IN_MSG.matcher(msg);
        while (v.find()) out.add(v.group());
        Matcher f = FN_IN_MSG.matcher(msg);
        while (f.find()) out.add(f.group(1));
        return out;
    }

    /** Index of needle in t[from, to) where it is not part of a longer name, or -1. */
    static int indexOfToken(String t, String needle, int from, int to) {
        int i = t.indexOf(needle, from);
        while (i >= 0 && i + needle.length() <= to) {
            boolean before = i == from || !XmlDoc.isNameChar(t.charAt(i - 1)) || t.charAt(i - 1) == ':' || needle.startsWith("$");
            boolean after = i + needle.length() >= t.length() || !XmlDoc.isNameChar(t.charAt(i + needle.length()));
            if (before && after) return i;
            i = t.indexOf(needle, i + 1);
        }
        return -1;
    }

    static String cleanMessage(String m) {
        if (m == null) return "";
        return m.replaceAll("\\s+", " ").trim();
    }

    // ------------------------------------------------------------------ portability

    /** Instructions, attributes and functions newer than the stylesheet's declared version. */
    public static List<Problem> portability(Workspace.Module m) {
        List<Problem> out = new ArrayList<>();
        XmlDoc doc = m.doc;
        if (!(doc.isStylesheet() || doc.isSimplifiedStylesheet())) return out;
        double v = doc.versionNumber();
        if (v >= 3.0) return out;
        String label = Catalogue.versionLabel(v);
        Catalogue cat = Catalogue.get();
        for (XmlDoc.Element e : doc.all) {
            if (!e.isXsl()) continue;
            Catalogue.ElementDef def = cat.element(e.localName());
            if (def == null) {
                if (!hasFallback(e)) out.add(new Problem(m.uri, e.nameStart, e.nameEnd, Severity.ERROR, "XTSE0010",
                        "Unknown XSLT element " + e.name));
                continue;
            }
            if (def.since() > v + 1e-9) {
                out.add(new Problem(m.uri, e.nameStart, e.nameEnd, Severity.WARNING, null,
                        e.name + " needs XSLT " + Catalogue.versionLabel(def.since()) + "; this stylesheet declares version " + label
                                + " (Saxon accepts it, an XSLT " + label + " processor will not)"));
                continue;
            }
            for (XmlDoc.Attr a : e.attrs) {
                Catalogue.AttrDef ad = def.attr(a.name);
                if (ad != null && ad.since() > v + 1e-9) {
                    out.add(new Problem(m.uri, a.nameStart, a.nameEnd, Severity.WARNING, null,
                            "@" + a.name + " on " + e.name + " needs XSLT " + Catalogue.versionLabel(ad.since()) + "; this stylesheet declares version " + label));
                }
            }
        }
        for (Symbols.Ref r : Symbols.occurrences(m)) {
            if (r.kind() != Symbols.SymKind.FUNCTION || r.isDecl()) continue;
            String b = Symbols.builtinName(r.expanded());
            if (b == null) continue;
            Catalogue.FunctionDef f = cat.function(b);
            if (f != null && f.since() > v + 1e-9) {
                out.add(new Problem(m.uri, r.start(), r.end(), Severity.WARNING, null,
                        b + "() needs XSLT " + Catalogue.versionLabel(f.since()) + " (XPath " + (f.since() >= 3 ? "3.x" : "2.0")
                                + "); this stylesheet declares version " + label));
            }
        }
        return out;
    }

    private static boolean hasFallback(XmlDoc.Element e) {
        return !e.xslChildren("fallback").isEmpty();
    }
}
