package io.github.hutchkintoot.xslt.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ScenarioFileTest {

    static void write(Path file, String name) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{ // comment\n \"scenarios\": [{\"name\": \"" + name + "\", \"stylesheet\": \"a.xsl\"}] }");
    }

    @Test
    void neutralFileIsFoundAndWinsOverZedFile(@TempDir Path dir) throws Exception {
        Path sub = Files.createDirectories(dir.resolve("xsl"));
        write(dir.resolve(".zed/xslt.json"), "zed");
        Scenarios s = Scenarios.find(sub);
        assertEquals("zed", s.list.get(0).name);
        assertEquals(dir.resolve("xsl/../a.xsl").normalize(), s.list.get(0).stylesheet.normalize());

        write(dir.resolve(".xslt/scenarios.json"), "neutral");
        s = Scenarios.find(sub);
        assertEquals("neutral", s.list.get(0).name);
        assertEquals(dir.resolve(".xslt/scenarios.json"), s.file);
        assertEquals(dir, s.root);
    }

    @Test
    void withoutAFileTheNeutralLocationIsSuggested(@TempDir Path dir) throws Exception {
        Scenarios s = Scenarios.find(dir);
        assertTrue(s.list.isEmpty());
        assertEquals(dir.resolve(".xslt/scenarios.json"), s.file);
    }
}
