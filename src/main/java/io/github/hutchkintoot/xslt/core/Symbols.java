package io.github.hutchkintoot.xslt.core;

import io.github.hutchkintoot.xslt.core.Workspace.Module;
import io.github.hutchkintoot.xslt.core.XmlDoc.Attr;
import io.github.hutchkintoot.xslt.core.XmlDoc.Element;
import io.github.hutchkintoot.xslt.core.XPathLexer.Kind;
import io.github.hutchkintoot.xslt.core.XPathLexer.Token;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Finds names in stylesheets (variables, functions, templates, modes, keys, attribute sets,
 * linked files), what they refer to, and everything that refers to a declaration.
 */
public final class Symbols {

    public static final String FN_NS = "http://www.w3.org/2005/xpath-functions";
    public static final Map<String, String> BUILTIN_NS = Map.of(
            FN_NS, "",
            "http://www.w3.org/2005/xpath-functions/math", "math",
            "http://www.w3.org/2005/xpath-functions/map", "map",
            "http://www.w3.org/2005/xpath-functions/array", "array");

    public enum SymKind { VARIABLE, FUNCTION, TEMPLATE, MODE, KEY, ATTRIBUTE_SET, FILE }

    /** A declaration: the element that declares a name, and where that name is written. */
    public record Decl(SymKind kind, String name, String expanded, Module module, Element element,
                       int nameStart, int nameEnd, boolean global) {
        public boolean same(Decl o) {
            return o != null && kind == o.kind && module.uri.equals(o.module.uri) && nameStart == o.nameStart;
        }

        /** Number of parameters, for functions. */
        public int arity() {
            return element == null ? 0 : element.xslChildren("param").size();
        }
    }

    /**
     * An occurrence of a name. For declarations {@code decl} is set; for references to range
     * variables (for/let/some/every) {@code decl} points at the binding.
     */
    public record Ref(SymKind kind, String name, String expanded, Module module, Element element,
                      int start, int end, boolean isDecl, Decl decl, int arity, URI file) {
        public boolean contains(int offset) {
            return offset >= start && offset <= end;
        }
    }

    private Symbols() {}

    // ------------------------------------------------------------------ names

    /** "{uri}local" for a lexical QName written on element e. */
    public static String expand(Element e, String qname, boolean functionDefault) {
        qname = qname.trim();
        if (qname.startsWith("Q{")) {
            int close = qname.indexOf('}');
            return close < 0 ? qname : "{" + qname.substring(2, close) + "}" + qname.substring(close + 1);
        }
        int colon = qname.indexOf(':');
        if (colon < 0) return "{" + (functionDefault ? FN_NS : "") + "}" + qname;
        String prefix = qname.substring(0, colon);
        String uri = e == null ? null : e.resolvePrefix(prefix);
        // the standard prefixes are commonly used without being declared
        if (uri == null) uri = switch (prefix) {
            case "fn" -> FN_NS;
            case "math" -> "http://www.w3.org/2005/xpath-functions/math";
            case "map" -> "http://www.w3.org/2005/xpath-functions/map";
            case "array" -> "http://www.w3.org/2005/xpath-functions/array";
            case "xs" -> "http://www.w3.org/2001/XMLSchema";
            default -> "?" + prefix;
        };
        return "{" + uri + "}" + qname.substring(colon + 1);
    }

    public static String namespaceOf(String expanded) {
        return expanded.substring(1, expanded.indexOf('}'));
    }

    public static String localOf(String expanded) {
        return expanded.substring(expanded.indexOf('}') + 1);
    }

    /** The catalogue name ("concat", "map:get") of a built-in function, or null if not built in. */
    public static String builtinName(String expanded) {
        String p = BUILTIN_NS.get(namespaceOf(expanded));
        if (p == null) return null;
        return p.isEmpty() ? localOf(expanded) : p + ":" + localOf(expanded);
    }

    // ------------------------------------------------------------------ occurrences

    public static List<Ref> occurrences(Module m) {
        List<Ref> cached = m.occurrences;
        if (cached == null) {
            cached = List.copyOf(scan(m));
            m.occurrences = cached;
        }
        return cached;
    }

    private static List<Ref> scan(Module m) {
        List<Ref> out = new ArrayList<>();
        XmlDoc doc = m.doc;
        for (Element e : doc.all) {
            if (e.isXsl()) xslElement(m, e, out);
            else literalElement(m, e, out);
            if (expandText(e)) {
                for (int[] r : textRegions(doc, e)) avt(m, e, r[0], r[1], out);
            }
        }
        return out;
    }

    private static void xslElement(Module m, Element e, List<Ref> out) {
        String local = e.localName();
        boolean topLevel = e.parent != null && e.parent == m.doc.root;
        for (Attr a : e.attrs) {
            if (a.valueStart < 0) continue;
            String n = a.name;
            if (Catalogue.XPATH_ATTRS.contains(n) && !(local.equals("key") && n.equals("name"))) {
                xpath(m, e, a.valueStart, a.valueEnd, out);
                continue;
            }
            switch (n) {
                case "name" -> {
                    switch (local) {
                        case "variable", "param" -> decl(m, e, a, SymKind.VARIABLE, topLevel, out);
                        case "function" -> decl(m, e, a, SymKind.FUNCTION, true, out);
                        case "template" -> decl(m, e, a, SymKind.TEMPLATE, true, out);
                        case "call-template" -> nameRef(m, e, a, SymKind.TEMPLATE, out);
                        case "key" -> decl(m, e, a, SymKind.KEY, true, out);
                        case "attribute-set" -> decl(m, e, a, SymKind.ATTRIBUTE_SET, true, out);
                        case "mode" -> decl(m, e, a, SymKind.MODE, true, out);
                        default -> avtIfAny(m, e, a, out);
                    }
                }
                case "mode" -> {
                    if (local.equals("template") || local.equals("apply-templates")) tokens(m, e, a, SymKind.MODE, out);
                }
                case "use-attribute-sets" -> tokens(m, e, a, SymKind.ATTRIBUTE_SET, out);
                case "href" -> {
                    if (local.equals("include") || local.equals("import")) {
                        URI target = null;
                        for (Workspace.Link l : m.links) if (l.element() == e) target = l.target();
                        out.add(new Ref(SymKind.FILE, a.value, null, m, e, a.valueStart, a.valueEnd, false, null, 0, target));
                    } else avtIfAny(m, e, a, out);
                }
                default -> avtIfAny(m, e, a, out);
            }
        }
    }

    private static void literalElement(Module m, Element e, List<Ref> out) {
        for (Attr a : e.attrs) {
            if (a.valueStart < 0 || a.name.startsWith("xmlns")) continue;
            int colon = a.name.indexOf(':');
            boolean xslAttr = colon > 0 && XmlDoc.XSL_NS.equals(e.resolvePrefix(a.name.substring(0, colon)));
            if (xslAttr) {
                String local = a.name.substring(colon + 1);
                if (local.equals("use-when")) xpath(m, e, a.valueStart, a.valueEnd, out);
                else if (local.equals("use-attribute-sets")) tokens(m, e, a, SymKind.ATTRIBUTE_SET, out);
            } else {
                avt(m, e, a.valueStart, a.valueEnd, out);
            }
        }
    }

    private static void avtIfAny(Module m, Element e, Attr a, List<Ref> out) {
        avt(m, e, a.valueStart, a.valueEnd, out);
    }

    private static void decl(Module m, Element e, Attr a, SymKind kind, boolean global, List<Ref> out) {
        int[] r = trimmed(m.text, a.valueStart, a.valueEnd);
        String name = m.text.substring(r[0], r[1]);
        if (name.isEmpty()) return;
        String exp = expand(e, name, false);
        Decl d = new Decl(kind, name, exp, m, e, r[0], r[1], global);
        out.add(new Ref(kind, name, exp, m, e, r[0], r[1], true, d, kind == SymKind.FUNCTION ? d.arity() : 0, null));
    }

    private static void nameRef(Module m, Element e, Attr a, SymKind kind, List<Ref> out) {
        int[] r = trimmed(m.text, a.valueStart, a.valueEnd);
        String name = m.text.substring(r[0], r[1]);
        if (name.isEmpty()) return;
        out.add(new Ref(kind, name, expand(e, name, false), m, e, r[0], r[1], false, null, 0, null));
    }

    /** Whitespace-separated name lists (mode="a b", use-attribute-sets="x y"). */
    private static void tokens(Module m, Element e, Attr a, SymKind kind, List<Ref> out) {
        String t = m.text;
        int i = a.valueStart;
        while (i < a.valueEnd) {
            while (i < a.valueEnd && Character.isWhitespace(t.charAt(i))) i++;
            int s = i;
            while (i < a.valueEnd && !Character.isWhitespace(t.charAt(i))) i++;
            if (i > s && t.charAt(s) != '#') {
                String name = t.substring(s, i);
                boolean isDecl = kind == SymKind.MODE && e.isXsl("template");
                Decl d = isDecl ? new Decl(kind, name, expand(e, name, false), m, e, s, i, true) : null;
                // a mode used on a template counts as declaring it when there is no xsl:mode
                out.add(new Ref(kind, name, expand(e, name, false), m, e, s, i, false, d, 0, null));
            }
        }
    }

    private static int[] trimmed(String t, int s, int e) {
        while (s < e && Character.isWhitespace(t.charAt(s))) s++;
        while (e > s && Character.isWhitespace(t.charAt(e - 1))) e--;
        return new int[]{s, e};
    }

    /** Attribute value templates: XPath inside {...}, with {{ and }} as escapes. */
    static void avt(Module m, Element e, int from, int to, List<Ref> out) {
        for (int[] r : avtRegions(m.text, from, to)) xpath(m, e, r[0], r[1], out);
    }

    public static List<int[]> avtRegions(String t, int from, int to) {
        List<int[]> regions = new ArrayList<>();
        int i = from;
        while (i < to) {
            char c = t.charAt(i);
            if (c == '{') {
                if (i + 1 < to && t.charAt(i + 1) == '{') {
                    i += 2;
                    continue;
                }
                int j = i + 1;
                char quote = 0;
                int depth = 0;
                while (j < to) {
                    char d = t.charAt(j);
                    if (quote != 0) {
                        if (d == quote) quote = 0;
                    } else if (d == '"' || d == '\'') quote = d;
                    else if (d == '{') depth++;
                    else if (d == '}') {
                        if (depth == 0) break;
                        depth--;
                    }
                    j++;
                }
                regions.add(new int[]{i + 1, j});
                i = j + 1;
            } else i++;
        }
        return regions;
    }

    private static void xpath(Module m, Element e, int from, int to, List<Ref> out) {
        String t = m.text;
        List<Token> toks = XPathLexer.lex(t, from, to);
        Map<String, Decl> bindings = new LinkedHashMap<>();
        for (int i = 0; i < toks.size(); i++) {
            Token tok = toks.get(i);
            if (tok.kind() == Kind.VAR) {
                String name = tok.value();
                if (name.isEmpty()) continue;
                String exp = expand(e, name, false);
                int ns = tok.start() + tok.text().length() - name.length();
                if (XPathLexer.isBinding(toks, i)) {
                    Decl d = new Decl(SymKind.VARIABLE, name, exp, m, e, ns, tok.end(), false);
                    bindings.put(exp, d);
                    out.add(new Ref(SymKind.VARIABLE, name, exp, m, e, ns, tok.end(), true, d, 0, null));
                } else {
                    out.add(new Ref(SymKind.VARIABLE, name, exp, m, e, ns, tok.end(), false, bindings.get(exp), 0, null));
                }
            } else if (tok.kind() == Kind.FUNC) {
                String exp = expand(e, tok.text(), true);
                int arity = arity(toks, i);
                out.add(new Ref(SymKind.FUNCTION, tok.text(), exp, m, e, tok.start(), tok.end(), false, null, arity, null));
                String builtin = builtinName(exp);
                Token arg = i + 2 < toks.size() && toks.get(i + 1).text().equals("(") ? toks.get(i + 2) : null;
                if (builtin != null && arg != null && arg.kind() == Kind.STRING) {
                    String v = arg.value();
                    int vs = arg.start() + 1, ve = Math.max(vs, arg.end() - 1);
                    if (arg.text().length() != arg.end() - arg.start()) { // &quot;-delimited
                        vs = arg.start() + 6;
                        ve = Math.max(vs, arg.end() - 6);
                    }
                    switch (builtin) {
                        case "key" -> out.add(new Ref(SymKind.KEY, v, expand(e, v, false), m, e, vs, ve, false, null, 0, null));
                        case "doc", "document", "unparsed-text", "unparsed-text-lines", "json-doc", "doc-available" -> {
                            URI target = null;
                            try {
                                target = m.uri.resolve(new URI(null, null, v, null));
                            } catch (Exception ignored) {
                            }
                            out.add(new Ref(SymKind.FILE, v, null, m, e, vs, ve, false, null, 0, target));
                        }
                        default -> {}
                    }
                }
            }
        }
    }

    private static int arity(List<Token> toks, int funcIndex) {
        int i = funcIndex + 1;
        if (i >= toks.size() || !toks.get(i).text().equals("(")) return -1;
        int depth = 0, commas = 0;
        for (int k = i; k < toks.size(); k++) {
            String s = toks.get(k).text();
            if (s.equals("(") || s.equals("[") || s.equals("{")) depth++;
            else if (s.equals(")") || s.equals("]") || s.equals("}")) {
                depth--;
                if (depth == 0) return k == i + 1 ? 0 : commas + 1;
            } else if (s.equals(",") && depth == 1) commas++;
        }
        return commas + 1;
    }

    /** Whether text value templates are enabled for content of e (expand-text="yes" in scope). */
    public static boolean expandText(Element e) {
        for (Element x = e; x != null; x = x.parent) {
            String v = null;
            if (x.isXsl()) v = x.attrValue("expand-text");
            else {
                for (Attr a : x.attrs) {
                    int colon = a.name.indexOf(':');
                    if (colon > 0 && a.name.endsWith(":expand-text") && XmlDoc.XSL_NS.equals(x.resolvePrefix(a.name.substring(0, colon)))) v = a.value;
                }
            }
            if (v != null) {
                v = v.trim();
                return v.equals("yes") || v.equals("true") || v.equals("1");
            }
        }
        return false;
    }

    /** Character content directly inside e, as [start, end) ranges. */
    public static List<int[]> textRegions(XmlDoc doc, Element e) {
        List<int[]> out = new ArrayList<>();
        if (e.selfClosing || e.startTagEnd < 0) return out;
        int pos = e.startTagEnd;
        for (Element c : e.children) {
            if (c.start > pos) out.add(new int[]{pos, c.start});
            pos = Math.max(pos, c.effectiveEnd(doc.text.length()));
        }
        int end = e.end >= 0 ? e.end : doc.text.length();
        int closeTag = doc.text.lastIndexOf("</", Math.max(0, end - 1));
        if (closeTag >= pos && doc.text.startsWith("</" + e.name, closeTag)) end = closeTag;
        if (end > pos) out.add(new int[]{pos, end});
        // drop comments and CDATA sections from the ranges
        List<int[]> clean = new ArrayList<>();
        for (int[] r : out) {
            int s = r[0];
            while (s < r[1]) {
                int c1 = doc.text.indexOf("<!--", s);
                int c2 = doc.text.indexOf("<![CDATA[", s);
                int c = c1 < 0 || c1 >= r[1] ? (c2 < 0 || c2 >= r[1] ? -1 : c2) : (c2 < 0 || c2 >= r[1] ? c1 : Math.min(c1, c2));
                if (c < 0) {
                    clean.add(new int[]{s, r[1]});
                    break;
                }
                if (c > s) clean.add(new int[]{s, c});
                int close = c == c1 ? doc.text.indexOf("-->", c) : doc.text.indexOf("]]>", c);
                s = close < 0 ? r[1] : close + 3;
            }
        }
        return clean;
    }

    public static Ref refAt(Module m, int offset) {
        Ref best = null;
        for (Ref r : occurrences(m)) {
            if (r.contains(offset) && (best == null || r.end - r.start < best.end - best.start)) best = r;
        }
        return best;
    }

    // ------------------------------------------------------------------ declarations

    /** Top-level declarations of every module in the tree. */
    public static List<Decl> globals(List<Module> tree) {
        List<Decl> out = new ArrayList<>();
        for (Module m : tree) {
            for (Ref r : occurrences(m)) {
                boolean templateMode = r.kind == SymKind.MODE && r.decl != null;
                if ((r.isDecl || templateMode) && r.decl != null && r.decl.global()) out.add(r.decl);
            }
        }
        return out;
    }

    public static List<Decl> globals(List<Module> tree, SymKind kind) {
        return globals(tree).stream().filter(d -> d.kind() == kind).toList();
    }

    /** What a reference refers to (several results when overridden by xsl:import, or ambiguous). */
    public static List<Decl> resolve(Ref r, List<Module> tree) {
        if (r.isDecl) return List.of(r.decl);
        return switch (r.kind) {
            case VARIABLE -> {
                if (r.decl != null) yield List.of(r.decl);
                Decl local = localVariable(r.module, r.element, r.start, r.expanded);
                if (local != null) yield List.of(local);
                yield globals(tree, SymKind.VARIABLE).stream().filter(d -> d.expanded().equals(r.expanded)).toList();
            }
            case FUNCTION -> {
                List<Decl> all = globals(tree, SymKind.FUNCTION).stream().filter(d -> d.expanded().equals(r.expanded)).toList();
                List<Decl> exact = all.stream().filter(d -> d.arity() == r.arity).toList();
                yield exact.isEmpty() ? all : exact;
            }
            case MODE -> {
                List<Decl> modes = globals(tree, SymKind.MODE).stream().filter(d -> d.expanded().equals(r.expanded)).toList();
                if (!modes.isEmpty() && modes.stream().anyMatch(d -> d.element().isXsl("mode"))) {
                    yield modes.stream().filter(d -> d.element().isXsl("mode")).toList();
                }
                yield modes;
            }
            case FILE -> List.of();
            default -> globals(tree, r.kind).stream().filter(d -> d.expanded().equals(r.expanded)).toList();
        };
    }

    /** The local xsl:variable/xsl:param in scope at (element, offset) with that name, or null. */
    public static Decl localVariable(Module m, Element e, int offset, String expanded) {
        for (Decl d : localVariables(m, e, offset)) if (d.expanded().equals(expanded)) return d;
        return null;
    }

    /** Local variables and parameters in scope at a position inside element e, innermost first. */
    public static List<Decl> localVariables(Module m, Element e, int offset) {
        List<Decl> out = new ArrayList<>();
        Element root = m.doc.root;
        // variables declared earlier inside e itself (relevant for text value templates)
        for (int i = e.children.size() - 1; i >= 0; i--) {
            Element c = e.children.get(i);
            if (c.start < offset && c.effectiveEnd(m.text.length()) <= offset) addVar(m, c, out);
        }
        Element cur = e;
        while (cur != null && cur.parent != null && cur != root && cur.parent != root) {
            List<Element> sibs = cur.parent.children;
            for (int i = sibs.indexOf(cur) - 1; i >= 0; i--) addVar(m, sibs.get(i), out);
            cur = cur.parent;
        }
        return out;
    }

    private static void addVar(Module m, Element c, List<Decl> out) {
        if (!(c.isXsl("variable") || c.isXsl("param"))) return;
        Attr a = c.attr("name");
        if (a == null || a.valueStart < 0) return;
        int[] r = trimmed(m.text, a.valueStart, a.valueEnd);
        String name = m.text.substring(r[0], r[1]);
        String exp = expand(c, name, false);
        for (Decl d : out) if (d.expanded().equals(exp)) return; // shadowed
        out.add(new Decl(SymKind.VARIABLE, name, exp, m, c, r[0], r[1], false));
    }

    /** Every occurrence (declarations included) that refers to the given declaration. */
    public static List<Ref> references(Decl d, List<Module> tree) {
        List<Ref> out = new ArrayList<>();
        List<Module> scope = d.global() ? tree : List.of(d.module());
        for (Module m : scope) {
            for (Ref r : occurrences(m)) {
                if (r.kind != d.kind() || r.expanded == null || !r.expanded.equals(d.expanded())) continue;
                if (r.isDecl) {
                    if (r.decl.same(d)) out.add(r);
                    else if (d.kind() == SymKind.MODE && r.decl.global()) out.add(r);
                    continue;
                }
                if (d.kind() == SymKind.MODE || d.kind() == SymKind.TEMPLATE || d.kind() == SymKind.KEY
                        || d.kind() == SymKind.ATTRIBUTE_SET) {
                    out.add(r);
                    continue;
                }
                for (Decl target : resolve(r, tree)) {
                    if (target.same(d)) {
                        out.add(r);
                        break;
                    }
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ function signatures and docs

    /** Oxygen's XSLT documentation schema (xd:doc). */
    public static final String XD_NS = "http://www.oxygenxml.com/ns/doc/xsl";

    /** A parameter of a stylesheet function or template; {@code as} is null when not declared. */
    public record Param(String name, String as) {}

    public static List<Param> params(Decl d) {
        List<Param> out = new ArrayList<>();
        if (d.element() == null) return out;
        for (Element p : d.element().xslChildren("param")) {
            String n = p.attrValue("name");
            String as = p.attrValue("as");
            out.add(new Param(n == null ? "" : n.trim(), as == null || as.isBlank() ? null : as.trim()));
        }
        return out;
    }

    /** {@code name($a as xs:string, $n) as xs:string}, with the given display name. */
    public static String signature(Decl d, String displayName) {
        StringBuilder sb = new StringBuilder(displayName).append('(');
        List<Param> ps = params(d);
        for (int i = 0; i < ps.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append('$').append(ps.get(i).name());
            if (ps.get(i).as() != null) sb.append(" as ").append(ps.get(i).as());
        }
        sb.append(')');
        String as = d.element() == null ? null : d.element().attrValue("as");
        if (as != null && !as.isBlank()) sb.append(" as ").append(as.trim());
        return sb.toString();
    }

    /**
     * Documentation written for a top-level declaration: an xd:doc element just before it (its
     * xd:short and xd:detail, or all its text), or else an XML comment directly before it. Null if none.
     */
    public static String docOf(Decl d) {
        Element e = d.element();
        if (e == null || e.parent == null) return null;
        String t = d.module().text;
        List<Element> sibs = e.parent.children;
        int idx = sibs.indexOf(e);
        Element prev = idx > 0 ? sibs.get(idx - 1) : null;
        int gapStart = prev != null ? prev.effectiveEnd(t.length()) : Math.max(e.parent.startTagEnd, 0);
        if (prev != null && prev.localName().equals("doc") && XD_NS.equals(prev.namespaceUri())
                && onlyWhitespaceAndComments(t, gapStart, e.start)) {
            StringBuilder sb = new StringBuilder();
            for (Element c : prev.children) {
                boolean xd = XD_NS.equals(c.namespaceUri());
                if (xd && (c.localName().equals("short") || c.localName().equals("detail"))) {
                    String s = textContent(t, c);
                    if (!s.isEmpty()) sb.append(sb.isEmpty() ? "" : "\n\n").append(s);
                }
            }
            String s = sb.isEmpty() ? textContent(t, prev) : sb.toString();
            return s.isEmpty() ? null : s;
        }
        // an XML comment, with only whitespace between it and the declaration
        int i = e.start;
        while (i > gapStart && Character.isWhitespace(t.charAt(i - 1))) i--;
        if (i - 3 >= gapStart && t.startsWith("-->", i - 3)) {
            int open = t.lastIndexOf("<!--", i - 3);
            if (open >= gapStart) {
                String s = collapse(t.substring(open + 4, i - 3));
                return s.isEmpty() ? null : s;
            }
        }
        return null;
    }

    private static boolean onlyWhitespaceAndComments(String t, int from, int to) {
        int i = from;
        while (i < to) {
            if (Character.isWhitespace(t.charAt(i))) i++;
            else if (t.startsWith("<!--", i)) {
                int c = t.indexOf("-->", i + 4);
                if (c < 0 || c + 3 > to) return false;
                i = c + 3;
            } else return false;
        }
        return true;
    }

    /** The character content of an element, without markup or comments, whitespace collapsed. */
    private static String textContent(String t, Element e) {
        if (e.selfClosing || e.startTagEnd < 0) return "";
        int end = e.end >= 0 ? t.lastIndexOf("</", e.end - 1) : t.length();
        if (end < e.startTagEnd) end = e.startTagEnd;
        String inner = t.substring(e.startTagEnd, end)
                .replaceAll("(?s)<!--.*?-->", "")
                .replaceAll("(?s)<!\\[CDATA\\[(.*?)]]>", "$1")
                .replaceAll("(?s)<[^>]*>", " ");
        return collapse(XmlDoc.unescape(inner));
    }

    /** Collapses whitespace within lines and keeps blank lines as paragraph breaks. */
    private static String collapse(String s) {
        StringBuilder out = new StringBuilder();
        for (String para : s.trim().split("\\n\\s*\\n")) {
            String p = para.trim().replaceAll("\\s+", " ");
            if (p.isEmpty()) continue;
            if (!out.isEmpty()) out.append("\n\n");
            out.append(p);
        }
        return out.toString();
    }

    /** The URI that a prefix stands for on element e, with the standard XPath prefixes as fallback. */
    public static String prefixUri(Element e, String prefix) {
        String exp = expand(e, prefix + ":x", false);
        String uri = namespaceOf(exp);
        return uri.startsWith("?") ? null : uri;
    }

    /** Names that the cursor must not be renamed to or from. */
    public static final Set<SymKind> RENAMEABLE = Set.of(SymKind.VARIABLE, SymKind.FUNCTION, SymKind.TEMPLATE,
            SymKind.MODE, SymKind.KEY, SymKind.ATTRIBUTE_SET);
}
