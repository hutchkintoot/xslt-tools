package io.github.hutchkintoot.xslt.core;

import io.github.hutchkintoot.xslt.run.RunCommand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CatalogsTest {

    static final Path PROJECT = Path.of("src/test/resources/catalog-project").toAbsolutePath().normalize();
    static final Path CATALOG = PROJECT.resolve("catalogs/catalog.xml");

    @Test
    void scenarioFileNamesTheProjectsCatalogs() throws Exception {
        Scenarios s = Scenarios.find(PROJECT.resolve("xsl"));
        assertEquals(List.of(CATALOG), s.catalogs);
        assertEquals(List.of(CATALOG), s.catalogFiles(Map.of("XML_CATALOG_FILES", "/elsewhere.xml")), "the project wins");
    }

    @Test
    void xmlCatalogFilesIsTheFallback(@TempDir Path dir) throws Exception {
        Scenarios s = Scenarios.find(dir);
        assertEquals(List.of(), s.catalogFiles(Map.of()));
        assertEquals(List.of(Path.of("/a/one.xml"), Path.of("/b/two.xml")),
                s.catalogFiles(Map.of("XML_CATALOG_FILES", " /a/one.xml;/b/two.xml ")));
        assertEquals(List.of(Path.of("/a/one.xml"), Path.of("/b/two.xml")),
                s.catalogFiles(Map.of("XML_CATALOG_FILES", "/a/one.xml /b/two.xml")), "libxml2 separates with spaces");
        assertEquals(List.of(Path.of("/c/three.xml")), s.catalogFiles(Map.of("XML_CATALOG_FILES", "file:///c/three.xml")));
    }

    @Test
    void mapsUriAndRewriteEntries() {
        Catalogs c = Catalogs.of(List.of(CATALOG));
        URI main = PROJECT.resolve("xsl/main.xsl").toUri();
        assertEquals(PROJECT.resolve("lib/common.xsl").toUri(), Workspace.norm(c.map("https://example.invalid/lib/common.xsl", main)));
        assertEquals(PROJECT.resolve("more/extra.xsl").toUri(), Workspace.norm(c.map("https://example.invalid/more/extra.xsl", main)));
        assertNull(c.map("https://example.invalid/unmapped.xsl", main));
        assertNull(c.map("other.xsl", main), "relative hrefs resolve normally");
        assertNull(Catalogs.NONE.map("https://example.invalid/lib/common.xsl", main));
    }

    @Test
    void runResolvesModulesDocumentsAndDtdsThroughTheCatalog() throws Exception {
        RunRequest r = RunRequest.resolve(PROJECT.resolve("xsl/main.xsl"), null, Scenarios.find(PROJECT));
        assertEquals(List.of(CATALOG), r.catalogs);
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        int rc = RunCommand.execute(r, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        String result = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, rc, err.toString(StandardCharsets.UTF_8));
        assertTrue(result.contains("== banner =="), result);
        assertTrue(result.contains("extra from a rewritten URI"), result);
        assertTrue(result.contains("Hello, catalog"), result);
        assertTrue(result.contains("info from a catalog-mapped document"), result);
        assertTrue(result.contains("an entity from a catalog-mapped DTD"), result);

        // the issue's failure, without the catalog
        r.catalogs = List.of();
        err.reset();
        assertNotEquals(0, RunCommand.execute(r, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8)));
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("example.invalid"), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void lookupNoticesChangedScenarioAndCatalogFiles(@TempDir Path dir) throws Exception {
        Path cfg = dir.resolve(".xslt/scenarios.json");
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, "{ \"scenarios\": [] }");
        Path cat = dir.resolve("catalog.xml");
        Files.writeString(cat, catalog("lib/a.xsl"));
        Path file = Files.writeString(dir.resolve("main.xsl"), "<x/>");

        Catalogs.Lookup lookup = new Catalogs.Lookup(Map.of());
        assertSame(Catalogs.NONE, lookup.forFile(file));

        Files.writeString(cfg, "{ \"catalogs\": [\"catalog.xml\"], \"scenarios\": [] }");
        Files.setLastModifiedTime(cfg, FileTime.fromMillis(System.currentTimeMillis() + 5_000));
        Catalogs first = lookup.forFile(file);
        assertEquals(List.of(cat), first.files);
        assertSame(first, lookup.forFile(file), "unchanged files give the same instance");
        assertEquals(dir.resolve("lib/a.xsl").toUri(), Workspace.norm(first.map("https://example.invalid/x.xsl", file.toUri())));

        Files.writeString(cat, catalog("lib/b.xsl"));
        Files.setLastModifiedTime(cat, FileTime.fromMillis(System.currentTimeMillis() + 10_000));
        Catalogs second = lookup.forFile(file);
        assertNotSame(first, second);
        assertEquals(dir.resolve("lib/b.xsl").toUri(), Workspace.norm(second.map("https://example.invalid/x.xsl", file.toUri())));
    }

    static String catalog(String target) {
        return "<catalog xmlns=\"urn:oasis:names:tc:entity:xmlns:xml:catalog\">"
                + "<uri name=\"https://example.invalid/x.xsl\" uri=\"" + target + "\"/></catalog>";
    }
}
