package io.github.hutchkintoot.xslt.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * A rough XPath tokenizer, good enough to find variable references, variable bindings,
 * function calls and string literals with their offsets. It works on the raw attribute text.
 */
public final class XPathLexer {

    public enum Kind { VAR, FUNC, NAME, STRING, NUMBER, SYMBOL }

    public record Token(Kind kind, String text, int start, int end) {
        /** For VAR tokens: the name without '$'. For STRING tokens: the content without quotes. */
        public String value() {
            return switch (kind) {
                case VAR -> text.substring(1).trim();
                case STRING -> text.length() >= 2 ? text.substring(1, text.length() - 1) : "";
                default -> text;
            };
        }
    }

    /** Names that can be followed by '(' without being function calls. */
    static final Set<String> NOT_FUNCTIONS = Set.of("node", "text", "comment", "processing-instruction", "element",
            "attribute", "document-node", "schema-element", "schema-attribute", "item", "empty-sequence", "function",
            "map", "array", "if", "switch", "typeswitch", "namespace-node", "record", "enum");

    public static List<Token> lex(String s) {
        return lex(s, 0, s.length());
    }

    /** Tokenizes s[from, to); offsets are relative to s. */
    public static List<Token> lex(String s, int from, int to) {
        List<Token> out = new ArrayList<>();
        int i = from;
        while (i < to) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (c == '(' && i + 1 < to && s.charAt(i + 1) == ':') {
                int depth = 1;
                i += 2;
                while (i < to && depth > 0) {
                    if (s.startsWith("(:", i)) {
                        depth++;
                        i += 2;
                    } else if (s.startsWith(":)", i)) {
                        depth--;
                        i += 2;
                    } else i++;
                }
            } else if (c == '"' || c == '\'') {
                int j = i + 1;
                while (j < to) {
                    if (s.charAt(j) == c) {
                        if (j + 1 < to && s.charAt(j + 1) == c) j += 2; // doubled quote
                        else break;
                    } else j++;
                }
                int end = Math.min(j + 1, to);
                out.add(new Token(Kind.STRING, s.substring(i, end), i, end));
                i = end;
            } else if (c == '&') {
                // entity reference in raw attribute text: &quot; is a quote, others are operators
                int semi = s.indexOf(';', i);
                if (semi > i && semi < to && semi - i < 8) {
                    String ent = s.substring(i, semi + 1);
                    if (ent.equals("&quot;") || ent.equals("&apos;")) {
                        int innerStart = semi + 1;
                        int close = s.indexOf(ent, innerStart);
                        if (close < 0 || close >= to) close = to;
                        int end = close == to ? to : close + ent.length();
                        // the token text is normalised to "content" so value() strips the quotes
                        out.add(new Token(Kind.STRING, "\"" + s.substring(innerStart, close) + "\"", i, end));
                        i = end;
                    } else {
                        out.add(new Token(Kind.SYMBOL, ent, i, semi + 1));
                        i = semi + 1;
                    }
                } else {
                    out.add(new Token(Kind.SYMBOL, "&", i, i + 1));
                    i++;
                }
            } else if (c == '$') {
                int j = i + 1;
                while (j < to && Character.isWhitespace(s.charAt(j))) j++;
                int ns = j;
                j = scanQName(s, j, to);
                out.add(new Token(Kind.VAR, "$" + s.substring(ns, j), i, j));
                i = Math.max(j, i + 1);
            } else if (Character.isDigit(c) || (c == '.' && i + 1 < to && Character.isDigit(s.charAt(i + 1)))) {
                int j = i;
                while (j < to && (Character.isLetterOrDigit(s.charAt(j)) || s.charAt(j) == '.')) j++;
                out.add(new Token(Kind.NUMBER, s.substring(i, j), i, j));
                i = j;
            } else if (Character.isLetter(c) || c == '_') {
                int j = scanQName(s, i, to);
                String name = s.substring(i, j);
                int k = j;
                while (k < to && Character.isWhitespace(s.charAt(k))) k++;
                boolean call = k < to && s.charAt(k) == '(' && !(k + 1 < to && s.charAt(k + 1) == ':')
                        && !NOT_FUNCTIONS.contains(name) && !isAxis(s, j, to);
                out.add(new Token(call ? Kind.FUNC : Kind.NAME, name, i, j));
                i = j;
            } else {
                out.add(new Token(Kind.SYMBOL, String.valueOf(c), i, i + 1));
                i++;
            }
        }
        return out;
    }

    private static boolean isAxis(String s, int j, int to) {
        return j + 1 < to && s.charAt(j) == ':' && s.charAt(j + 1) == ':';
    }

    /** Scans an NCName or prefix:local name (also Q{uri}local). */
    static int scanQName(String s, int i, int to) {
        if (i + 1 < to && s.charAt(i) == 'Q' && s.charAt(i + 1) == '{') {
            int close = s.indexOf('}', i);
            if (close > 0 && close < to) i = close + 1;
        }
        int j = i;
        while (j < to && isNCNameChar(s.charAt(j))) j++;
        if (j + 1 < to && s.charAt(j) == ':' && s.charAt(j + 1) != ':' && isNCNameStart(s.charAt(j + 1))) {
            j++;
            while (j < to && isNCNameChar(s.charAt(j))) j++;
        }
        return j;
    }

    static boolean isNCNameStart(char c) {
        return Character.isLetter(c) || c == '_';
    }

    static boolean isNCNameChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.';
    }

    /**
     * Whether a VAR token declares a range variable (for $x in, let $x :=, some/every $x in,
     * function($x as ...)) rather than referencing one.
     */
    public static boolean isBinding(List<Token> toks, int index) {
        if (index + 1 < toks.size()) {
            Token next = toks.get(index + 1);
            if (next.kind == Kind.NAME && next.text.equals("in")) return true;
            if (next.kind == Kind.SYMBOL && next.text.equals(":") && index + 2 < toks.size()
                    && toks.get(index + 2).text.equals("=")) return true;
        }
        // inline function parameter: function ( $a , $b as ... )
        int depth = 0;
        for (int k = index - 1; k >= 0; k--) {
            Token t = toks.get(k);
            if (t.text.equals(")")) depth++;
            else if (t.text.equals("(")) {
                if (depth == 0) return k > 0 && toks.get(k - 1).text.equals("function");
                depth--;
            } else if (depth == 0 && !(t.kind == Kind.VAR || t.text.equals(",") || t.kind == Kind.NAME
                    || t.text.equals("(") || t.text.equals(")") || t.text.equals("*") || t.text.equals("?") || t.text.equals("+"))) {
                return false;
            }
        }
        return false;
    }
}
