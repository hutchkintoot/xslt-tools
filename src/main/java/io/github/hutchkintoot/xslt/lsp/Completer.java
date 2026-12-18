package io.github.hutchkintoot.xslt.lsp;

import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.InsertTextFormat;
import org.eclipse.lsp4j.MarkupContent;
import org.eclipse.lsp4j.MarkupKind;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import io.github.hutchkintoot.xslt.core.Catalogue;
import io.github.hutchkintoot.xslt.core.Symbols;
import io.github.hutchkintoot.xslt.core.Symbols.Decl;
import io.github.hutchkintoot.xslt.core.Symbols.SymKind;
import io.github.hutchkintoot.xslt.core.Workspace;
import io.github.hutchkintoot.xslt.core.Workspace.Module;
import io.github.hutchkintoot.xslt.core.XPathLexer;
import io.github.hutchkintoot.xslt.core.XmlDoc;
import io.github.hutchkintoot.xslt.core.XmlDoc.Attr;
import io.github.hutchkintoot.xslt.core.XmlDoc.Element;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Completion for XSLT: elements, attributes, attribute values and XPath. */
final class Completer {

    /** Instructions that are usually written as empty elements. */
    private static final Set<String> USUALLY_EMPTY = Set.of("value-of", "copy-of", "apply-imports", "next-match",
            "include", "import", "key", "output", "strip-space", "preserve-space", "sort", "number", "namespace-alias",
            "decimal-format", "sequence", "with-param", "variable", "param", "apply-templates", "call-template",
            "use-package", "mode", "global-context-item", "context-item", "merge-key", "output-character",
            "import-schema", "accept", "expose", "map-entry", "break", "assert", "evaluate");

    private static final List<String> AXES = List.of("ancestor::", "ancestor-or-self::", "attribute::", "child::",
            "descendant::", "descendant-or-self::", "following::", "following-sibling::", "namespace::", "parent::",
            "preceding::", "preceding-sibling::", "self::");

    private static final List<String> NODE_TESTS = List.of("node()", "text()", "comment()", "processing-instruction()",
            "element()", "attribute()", "document-node()");

    private final Workspace ws;
    private final Catalogue cat = Catalogue.get();

    Completer(Workspace ws) {
        this.ws = ws;
    }

    List<CompletionItem> complete(Module m, int offset) {
        XmlDoc doc = m.doc;
        String t = doc.text;
        double version = doc.versionNumber();

        // closing tag: "</" or "</xsl:fo"
        int lt = t.lastIndexOf('<', Math.max(0, offset - 1));
        if (lt >= 0 && lt + 1 < t.length() && t.charAt(lt + 1) == '/' && isNameRun(t, lt + 2, offset)) {
            return closeTag(m, lt, offset);
        }

        Element tag = doc.startTagAt(offset);
        if (tag != null) {
            if (offset <= tag.nameEnd) return elementNames(m, tag.parent, tag.start + 1, offset, version);
            for (Attr a : tag.attrs) {
                if (a.valueContains(offset)) return attrValue(m, tag, a, offset, version);
                if (offset >= a.nameStart && offset <= a.nameEnd) return attrNames(m, tag, a.nameStart, offset, version);
            }
            return attrNames(m, tag, offset, offset, version);
        }
        // "<" typed in content, not yet a parsed element
        if (lt >= 0 && isNameRun(t, lt + 1, offset) && (lt + 1 >= t.length() || t.charAt(lt + 1) != '!' && t.charAt(lt + 1) != '?')) {
            return elementNames(m, doc.elementAt(lt), lt + 1, offset, version);
        }
        // text value template
        Element el = doc.elementAt(offset);
        if (el != null && Symbols.expandText(el)) {
            for (int[] r : Symbols.textRegions(doc, el)) {
                if (offset < r[0] || offset > r[1]) continue;
                for (int[] avt : Symbols.avtRegions(t, r[0], offset)) {
                    if (avt[1] == offset) return xpath(m, el, avt[0], offset, version);
                }
            }
        }
        return List.of();
    }

    private static boolean isNameRun(String t, int from, int to) {
        if (from > to) return false;
        for (int i = from; i < to; i++) if (!XmlDoc.isNameChar(t.charAt(i))) return false;
        return true;
    }

    // ------------------------------------------------------------------ elements

    private List<CompletionItem> elementNames(Module m, Element parent, int replaceStart, int offset, double version) {
        List<CompletionItem> out = new ArrayList<>();
        XmlDoc doc = m.doc;
        String xsl = doc.xslPrefix();
        Range range = LspUtil.range(doc, replaceStart, offset);
        if (parent == null || doc.root == null) {
            for (String root : List.of("stylesheet", "transform", "package")) {
                Catalogue.ElementDef d = cat.element(root);
                if (d.since() > version + 1e-9) continue;
                String v = Catalogue.versionLabel(Math.max(version, 1.0));
                CompletionItem ci = item(xsl + ":" + root, CompletionItemKind.Module, d.doc());
                ci.setTextEdit(Either.forLeft(new TextEdit(range, xsl + ":" + root + " xmlns:" + xsl + "=\"" + XmlDoc.XSL_NS
                        + "\" version=\"${1:" + v + "}\">\n\t$0\n</" + xsl + ":" + root + ">")));
                ci.setInsertTextFormat(InsertTextFormat.Snippet);
                out.add(ci);
            }
            return out;
        }
        String parentLocal = parent.isXsl() ? parent.localName() : null;
        for (Catalogue.ElementDef d : cat.childrenOf(parentLocal, version)) {
            String name = xsl + ":" + d.name();
            CompletionItem ci = item(name, d.isDeclaration() && parentLocal != null && (parentLocal.equals("stylesheet")
                    || parentLocal.equals("transform") || parentLocal.equals("package")) ? CompletionItemKind.Struct : CompletionItemKind.Keyword,
                    d.doc() + "\n\n*XSLT " + Catalogue.versionLabel(d.since()) + "*");
            ci.setDetail("XSLT " + Catalogue.versionLabel(d.since()));
            StringBuilder snip = new StringBuilder(name);
            int tab = 1;
            for (Catalogue.AttrDef a : d.attrs()) {
                if (!a.required() || a.since() > version + 1e-9) continue;
                snip.append(' ').append(a.name()).append("=\"${").append(tab++).append("}\"");
            }
            if (USUALLY_EMPTY.contains(d.name())) snip.append("/>$0");
            else snip.append(">$0</").append(name).append('>');
            ci.setTextEdit(Either.forLeft(new TextEdit(range, snip.toString())));
            ci.setInsertTextFormat(InsertTextFormat.Snippet);
            // sort xsl: items in a sensible order: common instructions first
            ci.setSortText((d.isDeclaration() ? "1" : "0") + d.name());
            out.add(ci);
        }
        return out;
    }

    private List<CompletionItem> closeTag(Module m, int lt, int offset) {
        Element open = m.doc.elementAt(lt);
        // find the nearest element that is not closed before lt
        while (open != null && open.end >= 0 && open.end <= lt) open = open.parent;
        if (open == null) return List.of();
        CompletionItem ci = item("/" + open.name + ">", CompletionItemKind.Keyword, null);
        ci.setTextEdit(Either.forLeft(new TextEdit(LspUtil.range(m.doc, lt + 1, offset), "/" + open.name + ">")));
        ci.setFilterText("/" + open.name);
        return List.of(ci);
    }

    // ------------------------------------------------------------------ attributes

    private List<CompletionItem> attrNames(Module m, Element tag, int replaceStart, int offset, double version) {
        List<CompletionItem> out = new ArrayList<>();
        Range range = LspUtil.range(m.doc, replaceStart, offset);
        Set<String> present = new LinkedHashSet<>();
        for (Attr a : tag.attrs) if (a.nameStart != replaceStart) present.add(a.name);
        List<String[]> candidates = new ArrayList<>(); // name, doc, values?
        if (tag.isXsl()) {
            Catalogue.ElementDef d = cat.element(tag.localName());
            if (d == null) return out;
            for (Catalogue.AttrDef a : d.attrs()) {
                if (a.since() > version + 1e-9 || present.contains(a.name())) continue;
                String doc = (a.required() ? "Required. " : "") + (a.values().isEmpty() ? "" : "One of: " + String.join(", ", a.values()) + ". ")
                        + "XSLT " + Catalogue.versionLabel(a.since()) + ".";
                candidates.add(new String[]{a.name(), doc, a.required() ? "0" : "1"});
            }
            if (!present.contains("use-when") && version >= 2.0) candidates.add(new String[]{"use-when", "Conditional compilation (static XPath).", "2"});
        } else {
            String xsl = m.doc.xslPrefix();
            for (String a : List.of("use-attribute-sets", "exclude-result-prefixes", "extension-element-prefixes", "use-when", "expand-text", "version")) {
                if (!present.contains(xsl + ":" + a)) candidates.add(new String[]{xsl + ":" + a, "XSLT attribute on a literal result element.", "2"});
            }
        }
        for (String[] c : candidates) {
            CompletionItem ci = item(c[0], CompletionItemKind.Property, c[1]);
            ci.setTextEdit(Either.forLeft(new TextEdit(range, c[0] + "=\"$1\"$0")));
            ci.setInsertTextFormat(InsertTextFormat.Snippet);
            ci.setSortText(c[2] + c[0]);
            out.add(ci);
        }
        return out;
    }

    private List<CompletionItem> attrValue(Module m, Element tag, Attr a, int offset, double version) {
        String t = m.doc.text;
        String local = tag.isXsl() ? tag.localName() : null;
        List<Module> tree = ws.tree(m.uri);
        boolean xpathAttr = local != null && Catalogue.XPATH_ATTRS.contains(a.name)
                || (local == null && a.name.endsWith(":use-when"));
        if (xpathAttr) return xpath(m, tag, a.valueStart, offset, version);
        // AVT region?
        for (int[] r : Symbols.avtRegions(t, a.valueStart, offset)) {
            if (r[1] == offset) return xpath(m, tag, r[0], offset, version);
        }
        if (local == null) return List.of();

        // whitespace-separated token being typed
        int ts = offset;
        while (ts > a.valueStart && !Character.isWhitespace(t.charAt(ts - 1))) ts--;
        Range range = LspUtil.range(m.doc, ts, offset);
        List<CompletionItem> out = new ArrayList<>();

        Catalogue.ElementDef def = cat.element(local);
        Catalogue.AttrDef ad = def == null ? null : def.attr(a.name);
        if (ad != null && !ad.values().isEmpty()) {
            for (String v : ad.values()) out.add(edit(item(v, CompletionItemKind.EnumMember, null), range, v));
            return out;
        }
        switch (a.name) {
            case "name" -> {
                if (local.equals("call-template")) {
                    for (Decl d : Symbols.globals(tree, SymKind.TEMPLATE)) out.add(edit(item(d.name(), CompletionItemKind.Function, templateDoc(d)), range, d.name()));
                } else if (local.equals("with-param")) {
                    for (String p : withParamNames(tag, tree)) out.add(edit(item(p, CompletionItemKind.Variable, null), range, p));
                }
            }
            case "mode" -> {
                Set<String> seen = new LinkedHashSet<>();
                for (Decl d : Symbols.globals(tree, SymKind.MODE)) seen.add(d.name());
                for (String s : seen) out.add(edit(item(s, CompletionItemKind.Enum, null), range, s));
                if (version >= 2.0) {
                    List<String> special = local.equals("template") ? List.of("#default", "#all", "#unnamed") : List.of("#default", "#current", "#unnamed");
                    for (String s : special) if (!s.equals("#unnamed") || version >= 3.0) out.add(edit(item(s, CompletionItemKind.Keyword, null), range, s));
                }
            }
            case "use-attribute-sets" -> {
                for (Decl d : Symbols.globals(tree, SymKind.ATTRIBUTE_SET)) out.add(edit(item(d.name(), CompletionItemKind.Struct, null), range, d.name()));
            }
            case "as" -> {
                int s = offset;
                while (s > a.valueStart && !Character.isWhitespace(t.charAt(s - 1)) && t.charAt(s - 1) != '(' && t.charAt(s - 1) != ',') s--;
                Range r = LspUtil.range(m.doc, s, offset);
                for (String ty : Catalogue.ATOMIC_TYPES) out.add(edit(item(ty, CompletionItemKind.TypeParameter, null), r, ty));
                for (String ty : Catalogue.ITEM_TYPES) out.add(edit(item(ty, CompletionItemKind.TypeParameter, null), r, ty));
            }
            case "href" -> {
                if (local.equals("include") || local.equals("import")) {
                    Path base = m.path() == null ? null : m.path().getParent();
                    Range whole = LspUtil.range(m.doc, a.valueStart, offset);
                    for (URI u : ws.stylesheetFiles()) {
                        if (u.equals(m.uri) || base == null) continue;
                        try {
                            String rel = base.relativize(Path.of(u)).toString().replace('\\', '/');
                            out.add(edit(item(rel, CompletionItemKind.File, null), whole, rel));
                        } catch (RuntimeException ignored) {
                        }
                    }
                }
            }
            default -> {}
        }
        return out;
    }

    /** Parameter names accepted by the template(s) an xsl:with-param is passed to. */
    private List<String> withParamNames(Element withParam, List<Module> tree) {
        Set<String> names = new LinkedHashSet<>();
        Element call = withParam.parent;
        if (call == null) return List.of();
        List<Decl> templates = new ArrayList<>();
        if (call.isXsl("call-template") && call.attrValue("name") != null) {
            String exp = Symbols.expand(call, call.attrValue("name"), false);
            templates.addAll(Symbols.globals(tree, SymKind.TEMPLATE).stream().filter(d -> d.expanded().equals(exp)).toList());
        } else if (call.isXsl("apply-templates")) {
            String mode = call.attrValue("mode");
            for (Module mod : tree) {
                if (mod.doc.root == null) continue;
                for (Element tpl : mod.doc.root.xslChildren("template")) {
                    String tm = tpl.attrValue("mode");
                    boolean match = mode == null ? tm == null || tm.contains("#default") || tm.contains("#all")
                            : tm != null && (List.of(tm.trim().split("\\s+")).contains(mode.trim()) || tm.contains("#all"));
                    if (match) for (Element p : tpl.xslChildren("param")) if (p.attrValue("name") != null) names.add(p.attrValue("name"));
                }
            }
        }
        for (Decl d : templates) for (Element p : d.element().xslChildren("param")) if (p.attrValue("name") != null) names.add(p.attrValue("name"));
        return new ArrayList<>(names);
    }

    // ------------------------------------------------------------------ XPath

    private List<CompletionItem> xpath(Module m, Element el, int exprStart, int offset, double version) {
        String t = m.doc.text;
        int s = offset;
        while (s > exprStart && (XmlDoc.isNameChar(t.charAt(s - 1)))) s--;
        boolean variable = s > exprStart && t.charAt(s - 1) == '$';
        String prefix = t.substring(s, offset);
        List<Module> tree = ws.tree(m.uri);
        List<CompletionItem> out = new ArrayList<>();

        // inside key('...')
        List<XPathLexer.Token> toks = XPathLexer.lex(t, exprStart, offset);
        if (!toks.isEmpty()) {
            XPathLexer.Token last = toks.get(toks.size() - 1);
            if (last.kind() == XPathLexer.Kind.STRING && last.end() == offset && !closedString(last)
                    && toks.size() >= 3 && toks.get(toks.size() - 2).text().equals("(") && toks.get(toks.size() - 3).text().equals("key")) {
                Range r = LspUtil.range(m.doc, last.start() + 1, offset);
                for (Decl d : Symbols.globals(tree, SymKind.KEY)) out.add(edit(item(d.name(), CompletionItemKind.Constant, "xsl:key"), r, d.name()));
                return out;
            }
            if (last.kind() == XPathLexer.Kind.STRING && last.end() == offset && !closedString(last)) return out;
        }

        Range range = LspUtil.range(m.doc, s, offset);
        if (variable) {
            Set<String> seen = new LinkedHashSet<>();
            // range variables bound earlier in this expression
            for (int i = 0; i < toks.size(); i++) {
                if (toks.get(i).kind() == XPathLexer.Kind.VAR && XPathLexer.isBinding(toks, i)) {
                    String n = toks.get(i).value();
                    if (seen.add(n)) out.add(edit(item(n, CompletionItemKind.Variable, "range variable"), range, n));
                }
            }
            for (Decl d : Symbols.localVariables(m, el, offset)) {
                if (seen.add(d.name())) out.add(edit(item(d.name(), CompletionItemKind.Variable, LspUtil.declSummary(d)), range, d.name()));
            }
            for (Decl d : Symbols.globals(tree, SymKind.VARIABLE)) {
                if (seen.add(d.name())) {
                    CompletionItem ci = edit(item(d.name(), CompletionItemKind.Constant, LspUtil.declSummary(d)), range, d.name());
                    ci.setDetail("global " + (d.element().isXsl("param") ? "parameter" : "variable"));
                    out.add(ci);
                }
            }
            return out;
        }

        int colon = prefix.indexOf(':');
        String nsPrefix = colon >= 0 ? prefix.substring(0, colon) : null;
        for (Catalogue.FunctionDef f : cat.functions.values()) {
            if (f.since() > version + 1e-9) continue;
            if (nsPrefix != null && !nsPrefix.equals(f.prefix()) && !(nsPrefix.equals("fn") && f.prefix().isEmpty())) continue;
            String label = nsPrefix != null && nsPrefix.equals("fn") ? "fn:" + f.name() : f.name();
            CompletionItem ci = item(label, CompletionItemKind.Function, LspUtil.functionDoc(f));
            ci.setDetail(f.signatures().get(0));
            boolean noArgs = f.signatures().stream().allMatch(sig -> sig.indexOf("()") == sig.indexOf('('));
            ci.setTextEdit(Either.forLeft(new TextEdit(range, label + (noArgs ? "()" : "($1)$0"))));
            ci.setInsertTextFormat(InsertTextFormat.Snippet);
            ci.setSortText("2" + label);
            out.add(ci);
        }
        // stylesheet functions, matched and named by namespace URI as bound at the cursor
        String typedUri = nsPrefix == null ? null : Symbols.prefixUri(el, nsPrefix);
        Set<String> seenFns = new LinkedHashSet<>();
        for (Decl d : Symbols.globals(tree, SymKind.FUNCTION)) {
            if (!seenFns.add(d.expanded() + "#" + d.arity())) continue; // overridden by import
            String name;
            if (nsPrefix != null) {
                if (typedUri == null || !typedUri.equals(Symbols.namespaceOf(d.expanded()))) continue;
                name = nsPrefix + ":" + Symbols.localOf(d.expanded());
            } else {
                name = LspUtil.functionName(el, d.expanded(), version);
                if (name == null) continue;
            }
            CompletionItem ci = item(name, CompletionItemKind.Method, LspUtil.functionDeclDoc(d, name));
            ci.setDetail(Symbols.signature(d, name));
            ci.setTextEdit(Either.forLeft(new TextEdit(range, LspUtil.functionSnippet(d, name))));
            ci.setInsertTextFormat(InsertTextFormat.Snippet);
            ci.setSortText("1" + name);
            out.add(ci);
        }
        if (nsPrefix == null) {
            for (String axis : AXES) {
                CompletionItem ci = edit(item(axis, CompletionItemKind.Operator, null), range, axis);
                ci.setSortText("3" + axis);
                out.add(ci);
            }
            for (String nt : NODE_TESTS) {
                CompletionItem ci = edit(item(nt, CompletionItemKind.TypeParameter, null), range, nt);
                ci.setSortText("4" + nt);
                out.add(ci);
            }
        }
        return out;
    }

    private static boolean closedString(XPathLexer.Token tok) {
        String s = tok.text();
        return s.length() >= 2 && s.charAt(s.length() - 1) == s.charAt(0);
    }

    // ------------------------------------------------------------------ helpers

    private static CompletionItem item(String label, CompletionItemKind kind, String doc) {
        CompletionItem ci = new CompletionItem(label);
        ci.setKind(kind);
        if (doc != null && !doc.isBlank()) ci.setDocumentation(new MarkupContent(MarkupKind.MARKDOWN, doc));
        return ci;
    }

    private static CompletionItem edit(CompletionItem ci, Range range, String text) {
        ci.setTextEdit(Either.forLeft(new TextEdit(range, text)));
        return ci;
    }

    private static String templateDoc(Decl d) {
        return LspUtil.declSummary(d);
    }
}
