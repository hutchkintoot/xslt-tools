package io.github.hutchkintoot.xslt.lsp;

import io.github.hutchkintoot.xslt.core.ProjectLookup;
import io.github.hutchkintoot.xslt.core.Symbols;
import io.github.hutchkintoot.xslt.core.Validator;
import io.github.hutchkintoot.xslt.core.Workspace;
import org.eclipse.lsp4j.CompletionItem;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Language features across xsl:include hrefs that only the project's XML catalog maps to local files. */
class CatalogLanguageFeaturesTest {

    static final Path PROJECT = Path.of("src/test/resources/catalog-project").toAbsolutePath().normalize();
    Workspace ws;

    @BeforeEach
    void setUp() {
        ws = new Workspace(new ProjectLookup(Map.of()));
        ws.addRoot(PROJECT);
    }

    URI uri(String rel) {
        return Workspace.norm(PROJECT.resolve(rel).toUri());
    }

    @Test
    void includesFollowTheCatalog() {
        // as Workspace.norm gives them (file:///…), like every other URI the server sends
        List<URI> targets = ws.module(uri("xsl/main.xsl")).links.stream().map(Workspace.Link::target).toList();
        assertEquals(List.of(uri("lib/common.xsl"), uri("more/extra.xsl")), targets);
        assertEquals(List.of(uri("xsl/main.xsl")), ws.compileRoots(uri("lib/common.xsl")), "the mapped module knows its includer");
    }

    @Test
    void noDiagnostics() {
        Map<URI, List<Validator.Problem>> res = new Validator(ws).validate(uri("xsl/main.xsl"));
        res.forEach((u, ps) -> assertTrue(ps.isEmpty(), u + ": " + ps));
    }

    @Test
    void unsavedEditsToAMappedModuleAreValidated() throws Exception {
        String text = Files.readString(PROJECT.resolve("lib/common.xsl")).replace("$who", "$nope");
        ws.setOpen(uri("lib/common.xsl"), text);
        Map<URI, List<Validator.Problem>> res = new Validator(ws).validate(uri("xsl/main.xsl"));
        assertFalse(res.get(uri("lib/common.xsl")).isEmpty(), res.toString());
    }

    @Test
    void definitionOfAFunctionInAMappedModule() {
        Workspace.Module m = ws.module(uri("xsl/main.xsl"));
        Symbols.Ref r = Symbols.refAt(m, m.text.indexOf("my:greet(@to)") + 4);
        assertNotNull(r);
        List<Symbols.Decl> d = Symbols.resolve(r, ws.tree(m.uri));
        assertEquals(1, d.size());
        assertEquals(uri("lib/common.xsl"), Workspace.norm(d.get(0).module().uri));
    }

    @Test
    void templateCompletionSeesMappedModules() throws Exception {
        String text = Files.readString(PROJECT.resolve("xsl/main.xsl")).replace("<xsl:call-template name=\"banner\"/>", "<xsl:call-template name=\"|\"/>");
        int at = text.indexOf('|');
        ws.setOpen(uri("xsl/main.xsl"), text.replace("|", ""));
        List<String> labels = new Completer(ws).complete(ws.module(uri("xsl/main.xsl")), at).stream().map(CompletionItem::getLabel).toList();
        assertTrue(labels.containsAll(List.of("banner", "extra")), labels.toString());
    }

    @Test
    void withoutTheCatalogTheIncludeIsUnresolved(@TempDir Path dir) throws Exception {
        Path main = Files.copy(PROJECT.resolve("xsl/main.xsl"), dir.resolve("main.xsl"));
        Workspace plain = new Workspace(new ProjectLookup(Map.of()));
        URI u = Workspace.norm(main.toUri());
        assertEquals(URI.create("https://example.invalid/lib/common.xsl"), plain.module(u).links.get(0).target());
        Map<URI, List<Validator.Problem>> res = new Validator(plain).validate(u);
        assertFalse(res.get(u).isEmpty(), "the issue's compile error");
    }
}
