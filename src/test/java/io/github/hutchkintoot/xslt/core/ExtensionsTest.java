package io.github.hutchkintoot.xslt.core;

import io.github.hutchkintoot.xslt.run.RunCommand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ExtensionsTest {

    private record Result(int rc, String out, String err) {}

    private static Result execute(RunRequest r) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        int rc = RunCommand.execute(r, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Result(rc, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static RunRequest request(Path project) throws Exception {
        return RunRequest.resolve(project.resolve("xsl/main.xsl"), "shout", Scenarios.find(project));
    }

    @Test
    void scenarioFileNamesTheClasspathAndInitializer() throws Exception {
        Scenarios s = Scenarios.find(ExtensionProject.FIXTURE.resolve("xsl"));
        assertEquals(List.of(ExtensionProject.FIXTURE.resolve("build/classes")), s.classpath);
        assertEquals(List.of("ex.Init"), s.initializers);
    }

    @Test
    void extensionFunctionWorksInARun(@TempDir Path dir) throws Exception {
        Path project = ExtensionProject.copy(dir);
        RunRequest r = request(project);
        assertEquals(List.of("ex.Init"), r.initializers);
        Result res = execute(r);
        assertEquals(0, res.rc, res.err);
        assertTrue(res.out.contains("<out>HELLO</out>"), res.out);
    }

    @Test
    void initializerClassesComeOnlyFromTheClasspath(@TempDir Path dir) throws Exception {
        Path project = ExtensionProject.copy(dir);
        assertThrows(ClassNotFoundException.class, () -> Class.forName("ex.Init"), "not on the test classpath");

        RunRequest r = request(project);
        r.classpath = List.of();
        Result res = execute(r);
        assertEquals(2, res.rc);
        assertTrue(res.err.contains("initializer class ex.Init not found on the classpath"), res.err);
    }

    @Test
    void withoutAnInitializerTheFunctionIsUnknown(@TempDir Path dir) throws Exception {
        Path project = ExtensionProject.copy(dir);
        RunRequest r = request(project);
        r.initializers = List.of();
        Result res = execute(r);
        assertEquals(1, res.rc);
        assertTrue(res.err.contains("XPST0017"), res.err);
    }

    @Test
    void clearErrors(@TempDir Path dir) throws Exception {
        Path project = ExtensionProject.copy(dir);
        RunRequest r = request(project);

        r.initializers = List.of("ex.NotAnInitializer");
        Result res = execute(r);
        assertEquals(2, res.rc);
        assertTrue(res.err.contains("ex.NotAnInitializer does not implement net.sf.saxon.lib.Initializer"), res.err);

        r.initializers = List.of("ex.Failing");
        res = execute(r);
        assertEquals(2, res.rc);
        assertTrue(res.err.contains("initializer ex.Failing failed: IllegalStateException: no licence for shouting"), res.err);

        r.initializers = List.of("ex.Init");
        r.classpath = List.of(project.resolve("lib/missing.jar"));
        res = execute(r);
        assertEquals(2, res.rc);
        assertTrue(res.err.contains("classpath entry not found: " + project.resolve("lib/missing.jar")), res.err);
    }

    @Test
    void lookupReloadsChangedClasses(@TempDir Path dir) throws Exception {
        Path project = ExtensionProject.copy(dir);
        ProjectLookup lookup = new ProjectLookup(java.util.Map.of());
        Path main = project.resolve("xsl/main.xsl");
        Extensions first = lookup.extensions(main);
        assertEquals(List.of("ex.Init"), first.initializers);
        assertSame(first, lookup.extensions(main), "unchanged classes give the same instance");
        Catalogs cats = lookup.catalogs(main);

        Path src = project.resolve("ext/src/ex/Init.java");
        Files.writeString(src, Files.readString(src).replace("ARITY = 1", "ARITY = 2"));
        ExtensionProject.build(project);
        assertNotSame(first, lookup.extensions(main));
        assertSame(cats, lookup.catalogs(main), "the catalogs are not affected");
    }
}
