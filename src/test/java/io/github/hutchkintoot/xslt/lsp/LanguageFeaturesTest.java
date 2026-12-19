package io.github.hutchkintoot.xslt.lsp;

import org.eclipse.lsp4j.CompletionItem;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.github.hutchkintoot.xslt.core.Symbols;
import io.github.hutchkintoot.xslt.core.Validator;
import io.github.hutchkintoot.xslt.core.Workspace;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LanguageFeaturesTest {

    static final Path EXAMPLES = Path.of("src/test/resources/examples").toAbsolutePath().normalize();
    Workspace ws;

    @BeforeEach
    void setUp() {
        ws = new Workspace();
        ws.addRoot(EXAMPLES);
    }

    URI uri(String rel) {
        return Workspace.norm(EXAMPLES.resolve(rel).toUri());
    }

    /** Opens a buffer whose text is the given one, with "|" marking the cursor; returns the offset. */
    int open(String rel, String textWithCursor) {
        int at = textWithCursor.indexOf('|');
        ws.setOpen(uri(rel), textWithCursor.replace("|", ""));
        return at;
    }

    List<String> labels(String rel, int offset) {
        Workspace.Module m = ws.module(uri(rel));
        return new Completer(ws).complete(m, offset).stream().map(CompletionItem::getLabel).toList();
    }

    static final String HEAD = "<xsl:stylesheet version=\"%s\" xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\">\n";

    @Test
    void elementCompletionDependsOnVersion() {
        String body = "<xsl:template match=\"/\">\n<xsl:|\n</xsl:template>\n</xsl:stylesheet>";
        int at = open("scratch/a.xsl", HEAD.formatted("1.0") + body);
        List<String> v1 = labels("scratch/a.xsl", at);
        assertTrue(v1.contains("xsl:for-each"), v1.toString());
        assertFalse(v1.contains("xsl:for-each-group"), "2.0 instruction offered in 1.0");
        assertFalse(v1.contains("xsl:template"), "declaration offered inside a template");

        at = open("scratch/a.xsl", HEAD.formatted("2.0") + body);
        assertTrue(labels("scratch/a.xsl", at).contains("xsl:for-each-group"));
        assertFalse(labels("scratch/a.xsl", at).contains("xsl:iterate"));

        at = open("scratch/a.xsl", HEAD.formatted("3.0") + body);
        assertTrue(labels("scratch/a.xsl", at).contains("xsl:iterate"));
    }

    @Test
    void topLevelCompletionOffersDeclarations() {
        int at = open("scratch/b.xsl", HEAD.formatted("3.0") + "<xsl:|\n</xsl:stylesheet>");
        List<String> l = labels("scratch/b.xsl", at);
        assertTrue(l.contains("xsl:template"));
        assertTrue(l.contains("xsl:mode"));
        assertFalse(l.contains("xsl:value-of"));
    }

    @Test
    void attributeAndEnumCompletion() {
        int at = open("scratch/c.xsl", HEAD.formatted("3.0") + "<xsl:output |/>\n</xsl:stylesheet>");
        assertTrue(labels("scratch/c.xsl", at).contains("method"));
        at = open("scratch/c.xsl", HEAD.formatted("3.0") + "<xsl:output method=\"|\"/>\n</xsl:stylesheet>");
        assertTrue(labels("scratch/c.xsl", at).containsAll(List.of("xml", "html", "text", "json")));
    }

    @Test
    void attributeCompletionInAnUnterminatedTagAfterAValue() {
        // While typing, the start tag has no '>' yet; the cursor follows a value and a space.
        String tail = "\n<xsl:template match=\"/\"/>\n</xsl:stylesheet>";
        int at = open("scratch/e.xsl", HEAD.formatted("3.0") + "<xsl:output method=\"xml\" |" + tail);
        List<String> l = labels("scratch/e.xsl", at);
        assertTrue(l.contains("indent"), l.toString());
        assertFalse(l.contains("method"), "offers an attribute that is already there");

        at = open("scratch/e.xsl", HEAD.formatted("3.0") + "<xsl:output method='xml'  |" + tail);
        assertTrue(labels("scratch/e.xsl", at).contains("indent"), "after a single-quoted value");
    }

    @Test
    void xpathCompletionOffersVariablesAndFunctions() {
        String text = HEAD.formatted("2.0") + """
                <xsl:param name="global"/>
                <xsl:template match="/">
                  <xsl:variable name="local" select="1"/>
                  <xsl:value-of select="$|"/>
                </xsl:template>
                </xsl:stylesheet>""";
        int at = open("scratch/d.xsl", text);
        List<String> l = labels("scratch/d.xsl", at);
        assertTrue(l.containsAll(List.of("local", "global")), l.toString());

        at = open("scratch/d.xsl", text.replace("$|", "upp|"));
        assertTrue(labels("scratch/d.xsl", at).contains("upper-case"));
        at = open("scratch/d.xsl", text.replace("$|", "upp|").replace("version=\"2.0\"", "version=\"1.0\""));
        assertFalse(labels("scratch/d.xsl", at).contains("upper-case"), "2.0 function offered in 1.0");
    }

    @Test
    void callTemplateNameCompletionSeesIncludedModules() throws Exception {
        String text = Files.readString(EXAMPLES.resolve("xsl/v2-group.xsl")).replace("<xsl:call-template name=\"footer\">", "<xsl:call-template name=\"|\">");
        int at = open("xsl/v2-group.xsl", text);
        assertTrue(labels("xsl/v2-group.xsl", at).contains("footer"));
    }

    /** A module that includes common.xsl (functions in urn:example:functions) and binds its own prefixes. */
    static final String INCLUDER = """
            <xsl:stylesheet version="2.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform"
                            xmlns:my="urn:example:functions" xmlns:f="urn:other">
              <xsl:include href="common.xsl"/>
              <xsl:template match="/">
                <xsl:value-of select="EXPR"/>
              </xsl:template>
            </xsl:stylesheet>""";

    List<CompletionItem> items(String rel, int offset) {
        return new Completer(ws).complete(ws.module(uri(rel)), offset);
    }

    @Test
    void functionCompletionMatchesNamespaceUriAtTheCursor() {
        int at = open("xsl/includer.xsl", INCLUDER.replace("EXPR", "my:|"));
        List<String> l = labels("xsl/includer.xsl", at);
        assertTrue(l.containsAll(List.of("my:money", "my:label")), l.toString());

        at = open("xsl/includer.xsl", INCLUDER.replace("EXPR", "f:|"));
        l = labels("xsl/includer.xsl", at);
        assertFalse(l.stream().anyMatch(s -> s.endsWith(":money")), "f is bound to another URI here: " + l);

        // without a prefix typed, the name uses the prefix bound at the cursor
        at = open("xsl/includer.xsl", INCLUDER.replace("EXPR", "|"));
        l = labels("xsl/includer.xsl", at);
        assertTrue(l.contains("my:money"), l.toString());
        assertFalse(l.contains("f:money"), l.toString());
    }

    @Test
    void functionCompletionShowsSignatureAndParameterPlaceholders() {
        int at = open("xsl/includer.xsl", INCLUDER.replace("EXPR", "my:|"));
        CompletionItem money = items("xsl/includer.xsl", at).stream().filter(c -> c.getLabel().equals("my:money")).findFirst().orElseThrow();
        assertEquals("my:money($amount as xs:decimal) as xs:string", money.getDetail());
        assertTrue(money.getDocumentation().getRight().getValue().contains("Formats an amount as money"));

        CompletionItem label = items("xsl/includer.xsl", at).stream().filter(c -> c.getLabel().equals("my:label")).findFirst().orElseThrow();
        assertEquals("my:label(${1:\\$name}, ${2:\\$n})$0", label.getTextEdit().getLeft().getNewText());
        LspUtil.toPlainText(label);
        assertEquals("my:label($name, $n)", label.getTextEdit().getLeft().getNewText());
    }

    String hover(String rel, int offset) throws Exception {
        XsltLanguageServer server = new XsltLanguageServer();
        server.ws.addRoot(EXAMPLES);
        Workspace.Module m = ws.module(uri(rel));
        server.ws.setOpen(uri(rel), m.text);
        var pos = LspUtil.pos(m.doc, offset);
        var h = server.hover(new org.eclipse.lsp4j.HoverParams(new org.eclipse.lsp4j.TextDocumentIdentifier(uri(rel).toString()), pos)).get();
        return h == null ? null : h.getContents().getRight().getValue();
    }

    @Test
    void hoverShowsFunctionSignatureAndDocs() throws Exception {
        Workspace.Module m = ws.module(uri("xsl/v2-group.xsl"));
        String md = hover("xsl/v2-group.xsl", m.text.indexOf("f:money($total)") + 3);
        assertTrue(md.contains("f:money($amount as xs:decimal) as xs:string"), md);
        assertTrue(md.contains("Formats an amount as money, in the currency given by $currency."), md);

        int at = open("xsl/includer.xsl", INCLUDER.replace("EXPR", "|my:label('books', 3)"));
        md = hover("xsl/includer.xsl", at + 4);
        assertTrue(md.contains("my:label($name as xs:string, $n as xs:integer) as xs:string"), md);
        assertTrue(md.contains("A label with a count, such as \"books (3)\"."), md);
    }

    @Test
    void hoverReportsArityMismatch() throws Exception {
        int at = open("xsl/includer.xsl", INCLUDER.replace("EXPR", "|my:money(1, 2)"));
        String md = hover("xsl/includer.xsl", at + 4);
        assertTrue(md.contains("No declaration of my:money takes 2 arguments; declared arities: 1."), md);
    }

    @Test
    void definitionAcrossInclude() {
        // f:money is called in v2-group.xsl and declared in common.xsl
        Workspace.Module m = ws.module(uri("xsl/v2-group.xsl"));
        int at = m.text.indexOf("f:money($total)") + 3;
        Symbols.Ref r = Symbols.refAt(m, at);
        assertNotNull(r);
        List<Symbols.Decl> d = Symbols.resolve(r, ws.tree(m.uri));
        assertEquals(1, d.size());
        assertTrue(d.get(0).module().uri.toString().endsWith("common.xsl"));

        // $currency in common.xsl resolves to the parameter in v2-group.xsl (the including module)
        Workspace.Module common = ws.module(uri("xsl/common.xsl"));
        int c = common.text.lastIndexOf("$currency") + 2;
        List<Symbols.Decl> cd = Symbols.resolve(Symbols.refAt(common, c), ws.tree(common.uri));
        assertEquals(1, cd.size());
        assertTrue(cd.get(0).module().uri.toString().endsWith("v2-group.xsl"));
    }

    @Test
    void localScopingAndReferences() {
        Workspace.Module m = ws.module(uri("xsl/v2-group.xsl"));
        int at = m.text.indexOf("$total") + 2;
        Symbols.Ref r = Symbols.refAt(m, at);
        List<Symbols.Decl> d = Symbols.resolve(r, ws.tree(m.uri));
        assertEquals(1, d.size());
        assertEquals("variable", d.get(0).element().localName());
        List<Symbols.Ref> refs = Symbols.references(d.get(0), ws.tree(m.uri));
        assertEquals(2, refs.size(), "declaration + one use");
    }

    @Test
    void rangeVariablesResolveInsideTheExpression() {
        Workspace.Module m = ws.module(uri("xsl/v3-main.xsl"));
        int at = m.text.indexOf("$b/@year") + 1;
        Symbols.Ref r = Symbols.refAt(m, at);
        assertNotNull(r);
        List<Symbols.Decl> d = Symbols.resolve(r, ws.tree(m.uri));
        assertEquals(1, d.size());
        assertFalse(d.get(0).global());
    }

    @Test
    void textValueTemplatesAreScanned() {
        Workspace.Module m = ws.module(uri("xsl/v3-main.xsl"));
        int at = m.text.indexOf("$running, '0.00'") + 2;
        Symbols.Ref r = Symbols.refAt(m, at);
        assertNotNull(r, "reference inside a text value template");
        assertEquals(1, Symbols.resolve(r, ws.tree(m.uri)).size());
    }

    @Test
    void saxonDiagnosticsWithLocations() {
        Map<URI, List<Validator.Problem>> res = new Validator(ws).validate(uri("errors/undeclared-variable.xsl"));
        List<Validator.Problem> p = res.get(uri("errors/undeclared-variable.xsl"));
        assertFalse(p.isEmpty());
        Validator.Problem first = p.get(0);
        assertEquals(Validator.Severity.ERROR, first.severity());
        Workspace.Module m = ws.module(uri("errors/undeclared-variable.xsl"));
        assertEquals("$missing", m.text.substring(first.start(), first.end()), "highlights the select attribute");
    }

    @Test
    void includedModuleIsCompiledFromItsRoot() {
        // common.xsl alone would fail ($currency is undeclared); compiled via v2-group.xsl it is fine
        Map<URI, List<Validator.Problem>> res = new Validator(ws).validate(uri("xsl/common.xsl"));
        assertTrue(res.get(uri("xsl/common.xsl")).isEmpty(), res.toString());
        assertTrue(res.containsKey(uri("xsl/v2-group.xsl")));
    }

    @Test
    void unsavedBufferIsValidated() throws Exception {
        String text = Files.readString(EXAMPLES.resolve("xsl/common.xsl")).replace("$currency", "$nope");
        ws.setOpen(uri("xsl/common.xsl"), text);
        Map<URI, List<Validator.Problem>> res = new Validator(ws).validate(uri("xsl/common.xsl"));
        assertFalse(res.get(uri("xsl/common.xsl")).isEmpty(), "error reported on the included module");
    }

    @Test
    void portabilityWarnings() {
        Map<URI, List<Validator.Problem>> res = new Validator(ws).validate(uri("errors/v1-uses-v2.xsl"));
        List<String> msgs = res.get(uri("errors/v1-uses-v2.xsl")).stream().map(Validator.Problem::message).toList();
        assertTrue(msgs.stream().anyMatch(s -> s.contains("xsl:for-each-group needs XSLT 2.0")), msgs.toString());
        assertTrue(msgs.stream().anyMatch(s -> s.contains("upper-case() needs XSLT 2.0")), msgs.toString());
    }

    @Test
    void cleanExamplesHaveNoErrors() {
        for (String f : List.of("xsl/v1-books.xsl", "xsl/v2-group.xsl", "xsl/v3-main.xsl")) {
            Map<URI, List<Validator.Problem>> res = new Validator(ws).validate(uri(f));
            res.forEach((u, ps) -> assertTrue(ps.isEmpty(), f + ": " + ps));
        }
    }

    @Test
    void snippetsBecomePlainTextForClientsWithoutSnippets() {
        assertEquals("count()", LspUtil.snippetToPlain("count($1)$0"));
        assertEquals("select=\"\"", LspUtil.snippetToPlain("select=\"${1}\"$0"));
        assertEquals("version=\"3.0\">\n\t\n</x>", LspUtil.snippetToPlain("version=\"${1:3.0}\">\n\t$0\n</x>"));
        assertEquals("a $b}", LspUtil.snippetToPlain("a \\$b\\}"));

        int at = open("xsl/scratch.xsl", HEAD.formatted("3.0") + "<xsl:template match=\"/\">\n<|\n</xsl:template>\n</xsl:stylesheet>");
        List<CompletionItem> items = new Completer(ws).complete(ws.module(uri("xsl/scratch.xsl")), at);
        assertFalse(items.isEmpty());
        for (CompletionItem ci : items) {
            LspUtil.toPlainText(ci);
            String text = ci.getTextEdit() != null ? ci.getTextEdit().getLeft().getNewText() : ci.getInsertText();
            assertNotEquals(org.eclipse.lsp4j.InsertTextFormat.Snippet, ci.getInsertTextFormat(), ci.getLabel());
            if (text != null) assertFalse(text.matches("(?s).*\\$\\{?\\d.*"), ci.getLabel() + ": " + text);
        }
    }
}
