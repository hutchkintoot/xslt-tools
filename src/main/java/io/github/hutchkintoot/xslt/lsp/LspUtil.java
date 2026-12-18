package io.github.hutchkintoot.xslt.lsp;

import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.InsertTextFormat;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import io.github.hutchkintoot.xslt.core.Catalogue;
import io.github.hutchkintoot.xslt.core.Symbols;
import io.github.hutchkintoot.xslt.core.XmlDoc;

import java.util.List;

final class LspUtil {

    /** Rewrites a snippet completion as plain text, for clients without snippet support. */
    static void toPlainText(CompletionItem ci) {
        if (ci.getInsertTextFormat() != InsertTextFormat.Snippet) return;
        if (ci.getInsertText() != null) ci.setInsertText(snippetToPlain(ci.getInsertText()));
        if (ci.getTextEdit() != null && ci.getTextEdit().isLeft()) {
            var te = ci.getTextEdit().getLeft();
            te.setNewText(snippetToPlain(te.getNewText()));
        }
        ci.setInsertTextFormat(InsertTextFormat.PlainText);
    }

    /** Drops tab stops ({@code $1}, {@code $0}), keeps placeholder defaults ({@code ${1:x}} → x), unescapes. */
    static String snippetToPlain(String s) {
        StringBuilder out = new StringBuilder(s.length());
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length() && "$}\\".indexOf(s.charAt(i + 1)) >= 0) {
                out.append(s.charAt(++i));
            } else if (c == '$' && i + 1 < s.length() && Character.isDigit(s.charAt(i + 1))) {
                while (i + 1 < s.length() && Character.isDigit(s.charAt(i + 1))) i++;
            } else if (c == '$' && i + 1 < s.length() && s.charAt(i + 1) == '{') {
                int j = i + 2;
                while (j < s.length() && Character.isDigit(s.charAt(j))) j++;
                if (j < s.length() && s.charAt(j) == ':') j++;
                i = j - 1; // the default text follows; its closing brace is dropped below
                depth++;
            } else if (c == '}' && depth > 0) {
                depth--;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
    private LspUtil() {}

    static Position pos(XmlDoc doc, int offset) {
        return new Position(doc.line(offset), doc.column(offset));
    }

    static Range range(XmlDoc doc, int start, int end) {
        return new Range(pos(doc, start), pos(doc, end));
    }

    static int offset(XmlDoc doc, Position p) {
        return doc.offset(p.getLine(), p.getCharacter());
    }

    static Location location(Symbols.Decl d) {
        return new Location(d.module().uri.toString(), range(d.module().doc, d.nameStart(), d.nameEnd()));
    }

    static Location location(Symbols.Ref r) {
        return new Location(r.module().uri.toString(), range(r.module().doc, r.start(), r.end()));
    }

    /** The declaring start tag as written, e.g. {@code <xsl:variable name="x" select="1"/>}, plus params. */
    static String declSummary(Symbols.Decl d) {
        XmlDoc.Element e = d.element();
        if (e == null) return d.name();
        StringBuilder sb = new StringBuilder("```xml\n");
        String text = d.module().text;
        if (d.kind() == Symbols.SymKind.VARIABLE && !e.isXsl("variable") && !e.isXsl("param")) {
            sb.append("$").append(d.name()).append(" (range variable)");
        } else {
            int end = e.startTagEnd > 0 ? e.startTagEnd : e.nameEnd;
            sb.append(text, e.start, Math.min(end, e.start + 600));
            for (XmlDoc.Element p : e.xslChildren("param")) {
                int pe = p.startTagEnd > 0 ? p.startTagEnd : p.nameEnd;
                sb.append("\n  ").append(text, p.start, Math.min(pe, p.start + 300));
            }
        }
        sb.append("\n```");
        String file = d.module().path() == null ? d.module().uri.toString() : d.module().path().getFileName().toString();
        sb.append("\n\n").append(file).append(":").append(d.module().doc.line(d.nameStart()) + 1);
        return sb.toString();
    }

    static String functionDoc(Catalogue.FunctionDef f) {
        StringBuilder sb = new StringBuilder("```xquery\n");
        List<String> sigs = f.signatures();
        for (String s : sigs) sb.append(f.prefix().isEmpty() ? "fn:" : "").append(s).append('\n');
        sb.append("```\n").append(f.doc()).append("\n\n*Since XSLT ").append(Catalogue.versionLabel(f.since()))
                .append(f.since() >= 3 ? " (XPath 3.x)" : f.since() >= 2 ? " (XPath 2.0)" : " (XPath 1.0)").append("*");
        return sb.toString();
    }

    static String elementDoc(Catalogue.ElementDef d, double version) {
        StringBuilder sb = new StringBuilder("**xsl:").append(d.name()).append("** — XSLT ").append(Catalogue.versionLabel(d.since()));
        sb.append("\n\n").append(d.doc()).append("\n\n");
        for (Catalogue.AttrDef a : d.attrs()) {
            sb.append("- `").append(a.name()).append('`');
            if (a.required()) sb.append(" (required)");
            if (!a.values().isEmpty()) sb.append(": ").append(String.join(" | ", a.values()));
            if (a.since() > d.since()) sb.append(" — XSLT ").append(Catalogue.versionLabel(a.since()));
            if (a.since() > version + 1e-9) sb.append(" ⚠");
            sb.append('\n');
        }
        return sb.toString();
    }
}
