package io.github.hutchkintoot.xslt.lsp;

import com.google.gson.JsonParser;
import io.github.hutchkintoot.xslt.core.ExtensionProject;
import io.github.hutchkintoot.xslt.core.ProjectLookup;
import io.github.hutchkintoot.xslt.core.Validator;
import io.github.hutchkintoot.xslt.core.Workspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ExtensionLanguageFeaturesTest {

    private static List<Validator.Problem> problems(Validator v, URI uri) {
        return v.validate(uri).getOrDefault(uri, List.of());
    }

    private static Validator validator(boolean load) {
        Validator v = new Validator(new Workspace(new ProjectLookup(Map.of())));
        v.setLoadExtensions(load);
        return v;
    }

    @Test
    void withExtensionsLoadedCallsAreChecked(@TempDir Path dir) throws Exception {
        Path project = ExtensionProject.copy(dir);
        URI main = project.resolve("xsl/main.xsl").toUri();
        Validator v = validator(true);
        assertEquals(List.of(), problems(v, main));

        // the function now takes two arguments: the call is wrong
        Path src = project.resolve("ext/src/ex/Init.java");
        Files.writeString(src, Files.readString(src).replace("ARITY = 1", "ARITY = 2"));
        ExtensionProject.build(project);
        List<Validator.Problem> ps = problems(v, main);
        assertEquals(1, ps.size(), ps.toString());
        assertEquals(Validator.Severity.ERROR, ps.get(0).severity());
        assertTrue(ps.get(0).message().contains("shout"), ps.toString());
    }

    @Test
    void withoutLoadingCallsAreNotReportedButNoted(@TempDir Path dir) throws Exception {
        Path project = ExtensionProject.copy(dir);
        Path xsl = project.resolve("xsl/main.xsl");
        // a genuine error too: an unknown function in a stylesheet function's namespace
        Files.writeString(xsl, Files.readString(xsl)
                .replace("xmlns:ex=\"urn:x-ex\"", "xmlns:ex=\"urn:x-ex\" xmlns:my=\"urn:x-my\"")
                .replace("</xsl:stylesheet>", "<xsl:function name=\"my:f\"><xsl:sequence select=\"my:g()\"/></xsl:function></xsl:stylesheet>"));
        List<Validator.Problem> ps = problems(validator(false), xsl.toUri());
        assertEquals(2, ps.size(), ps.toString());
        Validator.Problem note = ps.stream().filter(p -> p.severity() == Validator.Severity.INFO).findFirst().orElseThrow();
        assertTrue(note.message().contains("loadExtensions"), note.message());
        assertTrue(ps.stream().anyMatch(p -> p.severity() == Validator.Severity.ERROR && p.message().contains("my:g")
                || p.message().contains("urn:x-my")), ps.toString());
    }

    @Test
    void aBrokenInitializerIsReported(@TempDir Path dir) throws Exception {
        Path project = ExtensionProject.copy(dir);
        Path cfg = project.resolve(".xslt/scenarios.json");
        Files.writeString(cfg, Files.readString(cfg).replace("\"ex.Init\"", "\"ex.Failing\""));
        List<Validator.Problem> ps = problems(validator(true), project.resolve("xsl/main.xsl").toUri());
        assertTrue(ps.stream().anyMatch(p -> p.severity() == Validator.Severity.ERROR && p.message().contains("ex.Failing failed")), ps.toString());
        assertTrue(ps.stream().noneMatch(p -> p.message().contains("Cannot find")), ps.toString());
    }

    @Test
    void loadExtensionsSetting() {
        assertNull(XsltLanguageServer.loadExtensions(null));
        assertNull(XsltLanguageServer.loadExtensions(JsonParser.parseString("{\"validateDelayMs\": 1}")));
        assertEquals(true, XsltLanguageServer.loadExtensions(JsonParser.parseString("{\"loadExtensions\": true}")));
        assertEquals(false, XsltLanguageServer.loadExtensions(JsonParser.parseString("{\"xslt\": {\"loadExtensions\": false}}")));
    }
}
