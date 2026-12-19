package io.github.hutchkintoot.xslt.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A tolerant XML parser that keeps character offsets for every element and attribute.
 * It never fails: unclosed tags, missing quotes and stray text are absorbed so that the
 * language server can work on documents while they are being typed.
 */
public final class XmlDoc {

    public static final String XSL_NS = "http://www.w3.org/1999/XSL/Transform";

    public static final class Attr {
        public final String name;
        public final int nameStart, nameEnd;
        /** Value offsets exclude the quotes; valueStart == -1 when there is no value yet. */
        public int valueStart = -1, valueEnd = -1;
        public String value = "";
        public Element owner;

        Attr(String name, int nameStart, int nameEnd) {
            this.name = name;
            this.nameStart = nameStart;
            this.nameEnd = nameEnd;
        }

        public boolean valueContains(int offset) {
            return valueStart >= 0 && offset >= valueStart && offset <= valueEnd;
        }
    }

    public static final class Element {
        public final String name;
        public final int start;          // offset of '<'
        public final int nameStart, nameEnd;
        public int startTagEnd = -1;     // offset just after '>' of the start tag, -1 if unterminated
        public int end = -1;             // offset just after the end tag (or the start tag if empty)
        public boolean selfClosing;
        public final List<Attr> attrs = new ArrayList<>();
        public final List<Element> children = new ArrayList<>();
        public Element parent;
        /** Namespace declarations on this element: prefix ("" for default) to URI. */
        public final Map<String, String> nsDecls = new HashMap<>();

        Element(String name, int start, int nameStart, int nameEnd) {
            this.name = name;
            this.start = start;
            this.nameStart = nameStart;
            this.nameEnd = nameEnd;
        }

        public String prefix() {
            int i = name.indexOf(':');
            return i < 0 ? "" : name.substring(0, i);
        }

        public String localName() {
            int i = name.indexOf(':');
            return i < 0 ? name : name.substring(i + 1);
        }

        public String namespaceUri() {
            return resolvePrefix(prefix());
        }

        public String resolvePrefix(String prefix) {
            for (Element e = this; e != null; e = e.parent) {
                String uri = e.nsDecls.get(prefix);
                if (uri != null) return uri;
            }
            if (prefix.equals("xml")) return "http://www.w3.org/XML/1998/namespace";
            return prefix.isEmpty() ? "" : null;
        }

        /** Prefix bound to the given URI in scope here, or null. */
        public String prefixFor(String uri) {
            for (Element e = this; e != null; e = e.parent) {
                for (var en : e.nsDecls.entrySet()) {
                    if (en.getValue().equals(uri) && resolvePrefix(en.getKey()).equals(uri)) return en.getKey();
                }
            }
            return null;
        }

        public boolean isXsl() {
            return XSL_NS.equals(namespaceUri());
        }

        public boolean isXsl(String local) {
            return isXsl() && localName().equals(local);
        }

        public Attr attr(String name) {
            for (Attr a : attrs) if (a.name.equals(name)) return a;
            return null;
        }

        public String attrValue(String name) {
            Attr a = attr(name);
            return a == null ? null : a.value;
        }

        public int effectiveEnd(int docLength) {
            if (end >= 0) return end;
            if (!children.isEmpty()) return Math.max(children.get(children.size() - 1).effectiveEnd(docLength), startTagEnd);
            return startTagEnd >= 0 ? startTagEnd : docLength;
        }

        public List<Element> xslChildren(String local) {
            List<Element> out = new ArrayList<>();
            for (Element c : children) if (c.isXsl(local)) out.add(c);
            return out;
        }

        @Override
        public String toString() {
            return "<" + name + ">@" + start;
        }
    }

    public static final class ProcessingInstruction {
        public final String target, data;
        public final int start;

        ProcessingInstruction(String target, String data, int start) {
            this.target = target;
            this.data = data;
            this.start = start;
        }
    }

    public final String text;
    public Element root;
    public final List<Element> all = new ArrayList<>();
    public final List<ProcessingInstruction> pis = new ArrayList<>();
    private int[] lineStarts;

    private XmlDoc(String text) {
        this.text = text;
    }

    public static XmlDoc parse(String text) {
        XmlDoc d = new XmlDoc(text);
        d.doParse();
        return d;
    }

    private void doParse() {
        int n = text.length();
        int i = 0;
        Element current = null;
        while (i < n) {
            char c = text.charAt(i);
            if (c != '<') {
                i++;
                continue;
            }
            if (text.startsWith("<!--", i)) {
                int e = text.indexOf("-->", i + 4);
                i = e < 0 ? n : e + 3;
            } else if (text.startsWith("<![CDATA[", i)) {
                int e = text.indexOf("]]>", i + 9);
                i = e < 0 ? n : e + 3;
            } else if (text.startsWith("<!", i)) {
                i = skipDoctype(i);
            } else if (text.startsWith("<?", i)) {
                int e = text.indexOf("?>", i + 2);
                int stop = e < 0 ? n : e;
                int t = i + 2;
                int ts = t;
                while (t < stop && !Character.isWhitespace(text.charAt(t))) t++;
                String target = text.substring(ts, t);
                pis.add(new ProcessingInstruction(target, text.substring(Math.min(t, stop), stop).trim(), i));
                i = e < 0 ? n : e + 2;
            } else if (text.startsWith("</", i)) {
                int ns = i + 2;
                int ne = ns;
                while (ne < n && isNameChar(text.charAt(ne))) ne++;
                String name = text.substring(ns, ne);
                int gt = text.indexOf('>', ne);
                int lt = text.indexOf('<', ne);
                int tagEnd = (gt < 0 || (lt >= 0 && lt < gt)) ? ne : gt + 1;
                // close the nearest open element with this name; elements in between are left unclosed
                Element m = current;
                while (m != null && !m.name.equals(name)) m = m.parent;
                if (m != null) {
                    for (Element x = current; x != m; x = x.parent) {
                        if (x.end < 0) x.end = i;
                    }
                    m.end = tagEnd;
                    current = m.parent;
                }
                i = tagEnd;
            } else if (i + 1 < n && isNameStart(text.charAt(i + 1))) {
                int ns = i + 1;
                int ne = ns;
                while (ne < n && isNameChar(text.charAt(ne))) ne++;
                Element el = new Element(text.substring(ns, ne), i, ns, ne);
                el.parent = current;
                if (current != null) current.children.add(el);
                else if (root == null) root = el;
                all.add(el);
                i = parseAttributes(el, ne);
                for (Attr a : el.attrs) {
                    if (a.name.equals("xmlns")) el.nsDecls.put("", a.value);
                    else if (a.name.startsWith("xmlns:")) el.nsDecls.put(a.name.substring(6), a.value);
                }
                if (el.selfClosing) {
                    el.end = el.startTagEnd;
                } else if (el.startTagEnd >= 0) {
                    current = el;
                } else {
                    // unterminated start tag: treat as open so typing inside works
                    current = el;
                }
            } else {
                i++;
            }
        }
    }

    private int skipDoctype(int i) {
        int n = text.length();
        int depth = 0;
        for (int j = i + 2; j < n; j++) {
            char c = text.charAt(j);
            if (c == '[') depth++;
            else if (c == ']') depth--;
            else if (c == '>' && depth <= 0) return j + 1;
        }
        return n;
    }

    /** Parses attributes from position p; returns position after the start tag. */
    private int parseAttributes(Element el, int p) {
        int n = text.length();
        while (p < n) {
            char c = text.charAt(p);
            if (Character.isWhitespace(c)) {
                p++;
            } else if (c == '>') {
                el.startTagEnd = p + 1;
                return p + 1;
            } else if (c == '/' && p + 1 < n && text.charAt(p + 1) == '>') {
                el.selfClosing = true;
                el.startTagEnd = p + 2;
                return p + 2;
            } else if (c == '<') {
                return p; // unterminated tag; let the main loop see the next tag
            } else if (isNameStart(c)) {
                int ns = p;
                while (p < n && isNameChar(text.charAt(p))) p++;
                Attr a = new Attr(text.substring(ns, p), ns, p);
                a.owner = el;
                el.attrs.add(a);
                int q = p;
                while (q < n && Character.isWhitespace(text.charAt(q))) q++;
                if (q < n && text.charAt(q) == '=') {
                    q++;
                    while (q < n && Character.isWhitespace(text.charAt(q))) q++;
                    if (q < n && (text.charAt(q) == '"' || text.charAt(q) == '\'')) {
                        char quote = text.charAt(q);
                        int vs = q + 1;
                        int ve = vs;
                        while (ve < n && text.charAt(ve) != quote && text.charAt(ve) != '<') ve++;
                        // a '<' inside a value is invalid XML; while typing it usually means a missing quote
                        a.valueStart = vs;
                        a.valueEnd = ve;
                        a.value = unescape(text.substring(vs, ve));
                        p = (ve < n && text.charAt(ve) == quote) ? ve + 1 : ve;
                    } else {
                        a.valueStart = q;
                        a.valueEnd = q;
                        p = q;
                    }
                }
            } else {
                p++;
            }
        }
        return p;
    }

    public static String unescape(String s) {
        if (s.indexOf('&') < 0) return s;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '&') {
                int semi = s.indexOf(';', i);
                if (semi > i) {
                    String ent = s.substring(i + 1, semi);
                    String rep = switch (ent) {
                        case "lt" -> "<";
                        case "gt" -> ">";
                        case "amp" -> "&";
                        case "quot" -> "\"";
                        case "apos" -> "'";
                        default -> {
                            try {
                                if (ent.startsWith("#x")) yield new String(Character.toChars(Integer.parseInt(ent.substring(2), 16)));
                                if (ent.startsWith("#")) yield new String(Character.toChars(Integer.parseInt(ent.substring(1))));
                            } catch (NumberFormatException ignored) {
                            }
                            yield null;
                        }
                    };
                    if (rep != null) {
                        sb.append(rep);
                        i = semi;
                        continue;
                    }
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    public static boolean isNameStart(char c) {
        return Character.isLetter(c) || c == '_' || c == ':';
    }

    public static boolean isNameChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == ':' || c == '-' || c == '.';
    }

    // ---- positions ----

    private int[] lineStarts() {
        if (lineStarts == null) {
            List<Integer> starts = new ArrayList<>();
            starts.add(0);
            for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '\n') starts.add(i + 1);
            lineStarts = starts.stream().mapToInt(Integer::intValue).toArray();
        }
        return lineStarts;
    }

    /** 0-based line of an offset. */
    public int line(int offset) {
        int[] ls = lineStarts();
        int lo = 0, hi = ls.length - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (ls[mid] <= offset) lo = mid;
            else hi = mid - 1;
        }
        return lo;
    }

    /** 0-based UTF-16 column of an offset (LSP default position encoding). */
    public int column(int offset) {
        return offset - lineStarts()[line(offset)];
    }

    /** Offset from 0-based line and column; clamps to the document. */
    public int offset(int line, int column) {
        int[] ls = lineStarts();
        if (line < 0) return 0;
        if (line >= ls.length) return text.length();
        int lineEnd = line + 1 < ls.length ? ls[line + 1] - 1 : text.length();
        return Math.min(ls[line] + Math.max(0, column), lineEnd);
    }

    public int lineCount() {
        return lineStarts().length;
    }

    // ---- lookups ----

    /** The innermost element whose extent contains the offset. */
    public Element elementAt(int offset) {
        Element best = null;
        for (Element e : all) {
            if (e.start <= offset && offset < e.effectiveEnd(text.length()) + (e.end < 0 ? 1 : 0)) {
                if (best == null || e.start >= best.start) best = e;
            }
        }
        return best;
    }

    /** The element whose start tag contains the offset (between '<' and '>'), or null. */
    public Element startTagAt(int offset) {
        for (Element e : all) {
            int tagEnd = e.startTagEnd >= 0 ? e.startTagEnd - 1 : tagExtentGuess(e);
            if (offset > e.start && offset <= tagEnd) return e;
        }
        return null;
    }

    private int tagExtentGuess(Element e) {
        int stop = e.nameEnd;
        for (Attr a : e.attrs) {
            // valueEnd is at the closing quote: the tag goes on past it
            int end = a.valueEnd;
            if (a.valueStart >= 0 && end < text.length() && (text.charAt(end) == '"' || text.charAt(end) == '\'')) end++;
            stop = Math.max(stop, Math.max(a.nameEnd, end));
        }
        // extend through trailing whitespace so a completion after "name " still sees the tag
        while (stop < text.length() && Character.isWhitespace(text.charAt(stop))) stop++;
        return stop;
    }

    public Attr attrAt(int offset) {
        Element e = startTagAt(offset);
        if (e == null) return null;
        for (Attr a : e.attrs) {
            if ((offset >= a.nameStart && offset <= a.nameEnd) || a.valueContains(offset)) return a;
        }
        return null;
    }

    /** Namespace URI of the XSLT namespace prefix used in this document ("xsl" in nearly all cases). */
    public String xslPrefix() {
        if (root != null) {
            String p = root.prefixFor(XSL_NS);
            if (p != null) return p;
        }
        return "xsl";
    }

    public boolean isStylesheet() {
        return root != null && root.isXsl() && (root.localName().equals("stylesheet")
                || root.localName().equals("transform") || root.localName().equals("package"));
    }

    /** True for a "simplified stylesheet" (literal result element with xsl:version). */
    public boolean isSimplifiedStylesheet() {
        if (root == null || root.isXsl()) return false;
        for (Attr a : root.attrs) {
            if (a.name.endsWith(":version")) {
                String p = a.name.substring(0, a.name.indexOf(':'));
                if (XSL_NS.equals(root.resolvePrefix(p))) return true;
            }
        }
        return false;
    }

    /** The stylesheet version as written, e.g. "1.0", "2.0", "3.0"; defaults to "3.0". */
    public String version() {
        if (root == null) return "3.0";
        if (root.isXsl()) {
            String v = root.attrValue("version");
            return v == null || v.isBlank() ? "3.0" : v.trim();
        }
        for (Attr a : root.attrs) if (a.name.endsWith(":version")) return a.value.trim();
        return "3.0";
    }

    public double versionNumber() {
        try {
            return Double.parseDouble(version());
        } catch (NumberFormatException e) {
            return 3.0;
        }
    }
}
