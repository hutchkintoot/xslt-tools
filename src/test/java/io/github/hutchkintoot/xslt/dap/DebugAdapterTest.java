package io.github.hutchkintoot.xslt.dap;

import org.eclipse.lsp4j.debug.*;
import java.lang.Thread;
import org.eclipse.lsp4j.debug.launch.DSPLauncher;
import org.eclipse.lsp4j.debug.services.IDebugProtocolClient;
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import io.github.hutchkintoot.xslt.core.ExtensionProject;

import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Drives the debug adapter over DAP, as Zed does. */
@Timeout(60)
class DebugAdapterTest {

    static final Path EXAMPLES = Path.of("src/test/resources/examples").toAbsolutePath().normalize();

    final BlockingQueue<Object> events = new LinkedBlockingQueue<>();
    final StringBuffer console = new StringBuffer();
    IDebugProtocolServer server;
    Thread serverThread;

    @BeforeEach
    void connect() throws Exception {
        PipedInputStream serverIn = new PipedInputStream(1 << 16);
        PipedOutputStream clientOut = new PipedOutputStream(serverIn);
        PipedInputStream clientIn = new PipedInputStream(1 << 16);
        PipedOutputStream serverOut = new PipedOutputStream(clientIn);

        XsltDebugAdapter adapter = new XsltDebugAdapter();
        Launcher<IDebugProtocolClient> sl = DSPLauncher.createServerLauncher(adapter, serverIn, serverOut);
        adapter.client = sl.getRemoteProxy();
        serverThread = new Thread(() -> {
            try {
                sl.startListening().get();
            } catch (Exception ignored) {
            }
        });
        serverThread.setDaemon(true);
        serverThread.start();

        IDebugProtocolClient client = new IDebugProtocolClient() {
            @Override public void initialized() { events.add("initialized"); }
            @Override public void stopped(StoppedEventArguments a) { events.add(a); }
            @Override public void terminated(TerminatedEventArguments a) { events.add("terminated"); }
            @Override public void exited(ExitedEventArguments a) { events.add("exited:" + a.getExitCode()); }
            @Override public void output(OutputEventArguments a) { console.append(a.getOutput()); }
        };
        Launcher<IDebugProtocolServer> cl = DSPLauncher.createClientLauncher(client, clientIn, clientOut);
        cl.startListening();
        server = cl.getRemoteProxy();
        InitializeRequestArguments init = new InitializeRequestArguments();
        init.setAdapterID("XSLT");
        init.setLinesStartAt1(true);
        init.setColumnsStartAt1(true);
        Capabilities caps = server.initialize(init).get(10, TimeUnit.SECONDS);
        assertTrue(caps.getSupportsConditionalBreakpoints());
    }

    @AfterEach
    void disconnect() {
        serverThread.interrupt();
    }

    <T> T next(Class<T> type) throws InterruptedException {
        while (true) {
            Object e = events.poll(20, TimeUnit.SECONDS);
            assertNotNull(e, "timed out waiting for " + type.getSimpleName() + "; console:\n" + console);
            if (type.isInstance(e)) return type.cast(e);
            if (e.equals("terminated") && type != String.class) fail("terminated while waiting for " + type.getSimpleName() + "; console:\n" + console);
            if (type == String.class) return type.cast(e);
        }
    }

    void awaitEvent(String name) throws InterruptedException {
        while (true) {
            Object e = events.poll(20, TimeUnit.SECONDS);
            assertNotNull(e, "timed out waiting for " + name + "; console:\n" + console);
            if (name.equals(e)) return;
        }
    }

    static int lineOf(Path file, String needle) throws Exception {
        List<String> lines = Files.readAllLines(file);
        for (int i = 0; i < lines.size(); i++) if (lines.get(i).contains(needle)) return i + 1;
        throw new AssertionError(needle + " not in " + file);
    }

    void launch(Map<String, Object> args) throws Exception {
        args.putIfAbsent("cwd", EXAMPLES.toString());
        server.launch(args).get(10, TimeUnit.SECONDS);
        awaitEvent("initialized");
    }

    void breakpoints(Path file, int... lines) throws Exception {
        SetBreakpointsArguments a = new SetBreakpointsArguments();
        Source s = new Source();
        s.setPath(file.toString());
        a.setSource(s);
        a.setBreakpoints(Arrays.stream(lines).mapToObj(l -> {
            SourceBreakpoint b = new SourceBreakpoint();
            b.setLine(l);
            return b;
        }).toArray(SourceBreakpoint[]::new));
        server.setBreakpoints(a).get(10, TimeUnit.SECONDS);
    }

    StackFrame[] stack() throws Exception {
        StackTraceArguments a = new StackTraceArguments();
        a.setThreadId(1);
        return server.stackTrace(a).get(10, TimeUnit.SECONDS).getStackFrames();
    }

    Map<String, String> variables(int frameId, String scope) throws Exception {
        ScopesArguments sa = new ScopesArguments();
        sa.setFrameId(frameId);
        for (Scope s : server.scopes(sa).get(10, TimeUnit.SECONDS).getScopes()) {
            if (!s.getName().equals(scope)) continue;
            VariablesArguments va = new VariablesArguments();
            va.setVariablesReference(s.getVariablesReference());
            Map<String, String> out = new HashMap<>();
            for (Variable v : server.variables(va).get(10, TimeUnit.SECONDS).getVariables()) out.put(v.getName(), v.getValue());
            return out;
        }
        throw new AssertionError("no scope " + scope);
    }

    String evaluate(int frameId, String expr) throws Exception {
        EvaluateArguments ea = new EvaluateArguments();
        ea.setExpression(expr);
        ea.setFrameId(frameId);
        ea.setContext("repl");
        return server.evaluate(ea).get(10, TimeUnit.SECONDS).getResult();
    }

    @Test
    void breakpointStackVariablesEvaluateStepAndContinue() throws Exception {
        Path xsl = EXAMPLES.resolve("xsl/v2-group.xsl");
        int bpLine = lineOf(xsl, "<author name=");
        launch(new HashMap<>(Map.of("scenario", "authors (2.0)")));
        breakpoints(xsl, bpLine);
        server.configurationDone(new ConfigurationDoneArguments()).get();

        StoppedEventArguments stop = next(StoppedEventArguments.class);
        assertEquals("breakpoint", stop.getReason());
        StackFrame[] frames = stack();
        assertEquals(bpLine, frames[0].getLine());
        assertTrue(frames[0].getSource().getPath().endsWith("v2-group.xsl"));
        assertTrue(frames[0].getName().contains("template match"), frames[0].getName());
        // the synthetic frame for the context node points into the source document
        assertTrue(frames[1].getName().startsWith("context: <book"), frames[1].getName());
        assertTrue(frames[1].getSource().getPath().endsWith("books.xml"));

        Map<String, String> locals = variables(frames[0].getId(), "Locals");
        assertEquals("12.5", locals.get("$total"), locals.toString());
        Map<String, String> ctx = variables(frames[0].getId(), "Context");
        assertTrue(ctx.get(".").startsWith("<book"), ctx.toString());
        assertTrue(ctx.containsKey("current-grouping-key()"), ctx.toString());
        Map<String, String> globals = variables(frames[0].getId(), "Globals");
        assertEquals("\"€\"", globals.get("$currency"), globals.toString());

        assertEquals("\"Frank Herbert\"", evaluate(frames[0].getId(), "string(author)"));
        assertEquals("25", evaluate(frames[0].getId(), "$total * 2"));

        server.next(new NextArguments()).get();
        assertEquals("step", next(StoppedEventArguments.class).getReason());
        assertTrue(stack()[0].getLine() > bpLine, "stepped to a later line");

        server.continue_(new ContinueArguments()).get();
        assertEquals("breakpoint", next(StoppedEventArguments.class).getReason(), "second group hits the breakpoint again");
        breakpoints(xsl);
        server.continue_(new ContinueArguments()).get();
        awaitEvent("terminated");
        assertTrue(console.toString().contains("THE HOBBIT"), console.toString());
    }

    @Test
    void evaluateXsltFunctionsInsideForEachGroup() throws Exception {
        Path xsl = EXAMPLES.resolve("xsl/v2-group.xsl");
        int bpLine = lineOf(xsl, "<author name=");
        launch(new HashMap<>(Map.of("scenario", "authors (2.0)")));
        SetBreakpointsArguments a = new SetBreakpointsArguments();
        Source s = new Source();
        s.setPath(xsl.toString());
        a.setSource(s);
        SourceBreakpoint b = new SourceBreakpoint();
        b.setLine(bpLine);
        b.setCondition("count(current-group()) > 1");
        a.setBreakpoints(new SourceBreakpoint[]{b});
        server.setBreakpoints(a).get();
        server.configurationDone(new ConfigurationDoneArguments()).get();

        assertEquals("breakpoint", next(StoppedEventArguments.class).getReason());
        int id = stack()[0].getId();
        // the condition holds only for Tolkien, the one author with more than one book
        assertEquals("\"J. R. R. Tolkien\"", evaluate(id, "current-grouping-key()"));
        assertEquals("2", evaluate(id, "count(current-group())"));
        assertEquals("\"The Hobbit\"", evaluate(id, "string(current-group()[1]/title)"));
        assertEquals("true", evaluate(id, "current() is ."));
        assertEquals("true", evaluate(id, "function-available('current-group')"));
        assertFalse(evaluate(id, "system-property('xsl:version')").isBlank());
        assertEquals("\"library\"", evaluate(id, "name(document('../data/books.xml')/*)"));
        String err = evaluate(id, "f:money(1)");
        assertTrue(err.contains("f:money#1 is a stylesheet function"), err);

        server.disconnect(new DisconnectArguments());
        awaitEvent("terminated");
    }

    @Test
    void evaluateKeyAndRegexGroup() throws Exception {
        Path xsl = EXAMPLES.resolve("xsl/v3-keys.xsl");
        int bookLine = lineOf(xsl, "<xsl:analyze-string");
        int matchLine = lineOf(xsl, "<xsl:value-of select=\"regex-group(2)\"/>");
        launch(new HashMap<>(Map.of("stylesheet", "xsl/v3-keys.xsl", "source", "data/books.xml")));
        breakpoints(xsl, bookLine, matchLine);
        server.configurationDone(new ConfigurationDoneArguments()).get();

        // in xsl:for-each, the context item is a book
        assertEquals("breakpoint", next(StoppedEventArguments.class).getReason());
        int id = stack()[0].getId();
        assertEquals(bookLine, stack()[0].getLine());
        assertEquals("\"b1 b3\"", evaluate(id, "string-join(key('by-genre', 'fantasy')/@id, ' ')"));
        assertEquals("\"b1\"", evaluate(id, "string-join(key('by-genre', ('fantasy', 'nope'), current())/@id, ' ')"));
        String noKey = evaluate(id, "key('nope', 'x')");
        assertTrue(noKey.contains("No key named nope"), noKey);

        // in xsl:matching-substring, the context item is the matched string
        server.continue_(new ContinueArguments()).get();
        assertEquals("breakpoint", next(StoppedEventArguments.class).getReason());
        id = stack()[0].getId();
        assertEquals(matchLine, stack()[0].getLine());
        assertEquals("\"The\"", evaluate(id, "regex-group(1)"));
        assertEquals("\"Hobbit\"", evaluate(id, "regex-group(2)"));
        assertEquals("\"\"", evaluate(id, "regex-group(7)"));
        assertTrue(evaluate(id, "key('by-genre', 'fantasy')").startsWith("error:"), "the context item is not a node");
        assertTrue(evaluate(id, "current-grouping-key()").startsWith("error:"), "no group here");
        assertEquals("()", evaluate(id, "current-group()"));

        server.disconnect(new DisconnectArguments());
        awaitEvent("terminated");
    }

    static final Path CATALOG_PROJECT = Path.of("src/test/resources/catalog-project").toAbsolutePath().normalize();

    @Test
    void breakpointInAModuleReachedThroughTheCatalog() throws Exception {
        Path common = CATALOG_PROJECT.resolve("lib/common.xsl");
        int line = lineOf(common, "== banner ==");
        launch(new HashMap<>(Map.of("scenario", "report", "cwd", CATALOG_PROJECT.toString())));
        breakpoints(common, line);
        server.configurationDone(new ConfigurationDoneArguments()).get();

        assertEquals("breakpoint", next(StoppedEventArguments.class).getReason());
        StackFrame top = stack()[0];
        assertEquals(line, top.getLine());
        assertEquals(common, Path.of(top.getSource().getPath()));
        assertEquals("\"Hello, catalog\"", evaluate(top.getId(), "'Hello, ' || /doc/@to"));

        server.continue_(new ContinueArguments()).get();
        awaitEvent("terminated");
        assertTrue(console.toString().contains("info from a catalog-mapped document"), console.toString());
    }

    @Test
    void launchCatalogsReplaceTheProjects() throws Exception {
        Map<String, Object> args = new HashMap<>(Map.of("scenario", "report", "cwd", CATALOG_PROJECT.toString()));
        args.put("catalogs", List.of());
        launch(args);
        server.configurationDone(new ConfigurationDoneArguments()).get();
        awaitEvent("terminated");
        assertTrue(console.toString().contains("example.invalid"), console.toString());
    }

    @Test
    void extensionFunctionsInARunAndInEvaluate(@TempDir Path dir) throws Exception {
        Path project = ExtensionProject.copy(dir);
        Path main = project.resolve("xsl/main.xsl");
        int line = lineOf(main, "ex:shout($word)");
        launch(new HashMap<>(Map.of("scenario", "shout", "cwd", project.toString())));
        breakpoints(main, line);
        server.configurationDone(new ConfigurationDoneArguments()).get();

        assertEquals("breakpoint", next(StoppedEventArguments.class).getReason());
        StackFrame top = stack()[0];
        assertEquals(line, top.getLine());
        assertEquals("\"ABC\"", evaluate(top.getId(), "ex:shout('abc')"));
        assertEquals("\"HELLO\"", evaluate(top.getId(), "ex:shout($word)"));

        server.continue_(new ContinueArguments()).get();
        awaitEvent("terminated");
        assertTrue(console.toString().contains("<out>HELLO</out>"), console.toString());
    }

    @Test
    void localVariablesWithAConstantValueAreShown(@TempDir Path dir) throws Exception {
        Path xsl = dir.resolve("vars.xsl");
        Files.writeString(xsl, """
                <?xml version="1.0" encoding="UTF-8"?>
                <xsl:stylesheet version="3.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform">
                  <xsl:template name="xsl:initial-template">
                    <xsl:variable name="word" select="'hello'"/>
                    <xsl:variable name="n" select="string-length($word)"/>
                    <out>
                      <xsl:value-of select="upper-case($word)"/>
                      <xsl:for-each select="1 to 2">
                        <xsl:variable name="word" select="'inner'"/>
                        <xsl:value-of select="$word, $n"/>
                      </xsl:for-each>
                      <xsl:value-of select="$n"/>
                    </out>
                  </xsl:template>
                </xsl:stylesheet>
                """);
        int first = lineOf(xsl, "upper-case($word)");
        int inner = lineOf(xsl, "select=\"$word, $n\"");
        int after = lineOf(xsl, "select=\"$n\"");
        launch(new HashMap<>(Map.of("file", xsl.toString())));
        breakpoints(xsl, first, inner, after);
        server.configurationDone(new ConfigurationDoneArguments()).get();

        assertEquals("breakpoint", next(StoppedEventArguments.class).getReason());
        StackFrame top = stack()[0];
        assertEquals(first, top.getLine());
        Map<String, String> locals = variables(top.getId(), "Locals");
        assertEquals("\"hello\"", locals.get("$word"), locals.toString());
        assertEquals("5", locals.get("$n"), locals.toString());
        assertEquals("\"hello\"", evaluate(top.getId(), "$word"));
        assertEquals("\"HELLO!\"", evaluate(top.getId(), "upper-case($word) || '!'"));

        server.continue_(new ContinueArguments()).get();
        assertEquals("breakpoint", next(StoppedEventArguments.class).getReason());
        top = stack()[0];
        assertEquals(inner, top.getLine());
        assertEquals("\"inner\"", evaluate(top.getId(), "$word"), "the inner declaration shadows the outer one");

        breakpoints(xsl, after);
        server.continue_(new ContinueArguments()).get();
        assertEquals("breakpoint", next(StoppedEventArguments.class).getReason());
        top = stack()[0];
        assertEquals(after, top.getLine());
        assertEquals("\"hello\"", evaluate(top.getId(), "$word"), "back out of the for-each");

        breakpoints(xsl);
        server.continue_(new ContinueArguments()).get();
        awaitEvent("terminated");
    }

    @Test
    void launchInitializerThatIsMissingIsALaunchError(@TempDir Path dir) throws Exception {
        Path project = ExtensionProject.copy(dir);
        Map<String, Object> args = new HashMap<>(Map.of("scenario", "shout", "cwd", project.toString()));
        args.put("initializer", "ex.Missing");
        java.util.concurrent.ExecutionException e = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> server.launch(args).get(10, TimeUnit.SECONDS));
        assertTrue(e.getCause().getMessage().contains("initializer class ex.Missing not found"), e.getCause().getMessage());
    }

    @Test
    void launchInitializerThatFailsIsReported(@TempDir Path dir) throws Exception {
        Path project = ExtensionProject.copy(dir);
        Map<String, Object> args = new HashMap<>(Map.of("scenario", "shout", "cwd", project.toString()));
        args.put("initializer", List.of("ex.Failing"));
        launch(args);
        server.configurationDone(new ConfigurationDoneArguments()).get();
        awaitEvent("terminated");
        assertTrue(console.toString().contains("initializer ex.Failing failed"), console.toString());
    }

    @Test
    void breakpointInSourceDocumentAndStepIntoTemplate() throws Exception {
        Path xml = EXAMPLES.resolve("data/books.xml");
        int bookLine = lineOf(xml, "id=\"b4\"");
        launch(new HashMap<>(Map.of("scenario", "books by genre (1.0)")));
        breakpoints(xml, bookLine);
        server.configurationDone(new ConfigurationDoneArguments()).get();

        StoppedEventArguments stop = next(StoppedEventArguments.class);
        assertEquals("breakpoint", stop.getReason());
        StackFrame[] frames = stack();
        Map<String, String> ctx = variables(frames[0].getId(), "Context");
        assertTrue(ctx.get(".").contains("id=\"b4\""), ctx.toString());
        assertEquals("\"The Left Hand of Darkness (1969)\"", evaluate(frames[0].getId(), "concat(title, ' (', @year, ')')"));

        server.disconnect(new DisconnectArguments());
        awaitEvent("terminated");
    }

    /** A node of a tree the stylesheet built has no place in a file, so it gets no context frame; one loaded with doc() does. */
    @Test
    void contextFrameOnlyForNodesParsedFromAFile(@TempDir Path dir) throws Exception {
        Path xml = dir.resolve("doc.xml");
        Files.writeString(xml, """
                <doc>
                  <para>one</para>
                </doc>
                """);
        Path other = dir.resolve("other.xml");
        Files.writeString(other, """
                <other>
                  <item>two</item>
                </other>
                """);
        Path xsl = dir.resolve("copy.xsl");
        Files.writeString(xsl, """
                <?xml version="1.0" encoding="UTF-8"?>
                <xsl:stylesheet version="3.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform">
                  <xsl:template match="/">
                    <xsl:variable name="copy">
                      <xsl:document>
                        <xsl:apply-templates mode="copy"/>
                      </xsl:document>
                    </xsl:variable>
                    <xsl:apply-templates select="$copy/doc/para"/>
                    <xsl:apply-templates select="doc('other.xml')/other/item"/>
                  </xsl:template>
                  <xsl:template match="node()" mode="copy">
                    <xsl:copy>
                      <xsl:apply-templates mode="copy"/>
                    </xsl:copy>
                  </xsl:template>
                  <xsl:template match="para">
                    <p><xsl:value-of select="."/></p>
                  </xsl:template>
                  <xsl:template match="item">
                    <li><xsl:value-of select="."/></li>
                  </xsl:template>
                </xsl:stylesheet>
                """);
        int bpLine = lineOf(xsl, "<p><xsl:value-of");
        int itemLine = lineOf(xsl, "<li><xsl:value-of");
        launch(new HashMap<>(Map.of("stylesheet", xsl.toString(), "source", xml.toString(), "cwd", dir.toString())));
        breakpoints(xsl, bpLine, itemLine);
        // the copy of <para> has the copy instruction's line: it must not trigger a breakpoint there in the source
        breakpoints(xml, lineOf(xsl, "<xsl:copy>"));
        server.configurationDone(new ConfigurationDoneArguments()).get();

        assertEquals("breakpoint", next(StoppedEventArguments.class).getReason());
        StackFrame[] frames = stack();
        assertEquals(bpLine, frames[0].getLine());
        for (StackFrame f : frames) {
            assertFalse(f.getName().startsWith("context:"), "context frame " + f.getName() + " at " + f.getSource().getPath() + ":" + f.getLine());
        }
        Map<String, String> ctx = variables(frames[0].getId(), "Context");
        assertEquals("<para>", ctx.get("."), "no line of an instruction: " + ctx);
        assertFalse(ctx.containsKey("source"), ctx.toString());

        server.continue_(new ContinueArguments()).get();
        assertEquals("breakpoint", next(StoppedEventArguments.class).getReason());
        frames = stack();
        assertEquals(itemLine, frames[0].getLine());
        assertTrue(frames[1].getName().startsWith("context: <item"), frames[1].getName());
        assertEquals(other.toRealPath(), Path.of(frames[1].getSource().getPath()).toRealPath());
        assertEquals(lineOf(other, "<item>"), frames[1].getLine());
        ctx = variables(frames[0].getId(), "Context");
        assertEquals("<item>  @" + lineOf(other, "<item>"), ctx.get("."), ctx.toString());
        assertEquals("other.xml:" + lineOf(other, "<item>"), ctx.get("source"), ctx.toString());

        breakpoints(xsl);
        server.continue_(new ContinueArguments()).get();
        awaitEvent("terminated");
    }

    @Test
    void stopOnEntryWithInitialTemplateAndConditionalBreakpoint() throws Exception {
        Path xsl = EXAMPLES.resolve("xsl/v3-main.xsl");
        int line = lineOf(xsl, "<xsl:next-iteration>");
        launch(new HashMap<>(Map.of("stylesheet", "xsl/v3-main.xsl", "stopOnEntry", true)));
        SetBreakpointsArguments a = new SetBreakpointsArguments();
        Source s = new Source();
        s.setPath(xsl.toString());
        a.setSource(s);
        SourceBreakpoint b = new SourceBreakpoint();
        b.setLine(line);
        b.setCondition("$running > 20");
        a.setBreakpoints(new SourceBreakpoint[]{b});
        server.setBreakpoints(a).get();
        server.configurationDone(new ConfigurationDoneArguments()).get();

        assertEquals("step", next(StoppedEventArguments.class).getReason(), "stopped on entry");
        assertTrue(stack()[0].getName().contains("initial-template"), stack()[0].getName());

        server.continue_(new ContinueArguments()).get();
        assertEquals("breakpoint", next(StoppedEventArguments.class).getReason());
        StackFrame top = stack()[0];
        assertEquals(line, top.getLine());
        double running = Double.parseDouble(variables(top.getId(), "Locals").get("$running"));
        assertTrue(running > 20, "condition respected: " + running);
        server.continue_(new ContinueArguments()).get();
        // later iterations also satisfy the condition
        Object ev;
        do {
            ev = events.poll(20, TimeUnit.SECONDS);
            if (ev instanceof StoppedEventArguments) server.continue_(new ContinueArguments()).get();
        } while (ev != null && !"terminated".equals(ev));
        assertTrue(console.toString().matches("(?s).*Total: [0-9.]+.*"), console.toString());
    }
}
