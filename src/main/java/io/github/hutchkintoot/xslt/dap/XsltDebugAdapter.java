package io.github.hutchkintoot.xslt.dap;

import net.sf.saxon.Controller;
import net.sf.saxon.expr.Component;
import net.sf.saxon.expr.LastPositionFinder;
import net.sf.saxon.expr.XPathContext;
import net.sf.saxon.expr.instruct.GlobalVariable;
import net.sf.saxon.expr.instruct.NamedTemplate;
import net.sf.saxon.expr.instruct.SlotManager;
import net.sf.saxon.expr.instruct.TemplateRule;
import net.sf.saxon.expr.instruct.UserFunction;
import net.sf.saxon.lib.TraceListener;
import net.sf.saxon.om.FocusIterator;
import net.sf.saxon.om.GroundedValue;
import net.sf.saxon.om.Item;
import net.sf.saxon.om.NamespaceUri;
import net.sf.saxon.om.NodeInfo;
import net.sf.saxon.om.Sequence;
import net.sf.saxon.om.StructuredQName;
import net.sf.saxon.om.TreeInfo;
import net.sf.saxon.s9api.*;
import net.sf.saxon.s9api.Location;
import net.sf.saxon.sxpath.IndependentContext;
import net.sf.saxon.trans.SymbolicName;
import net.sf.saxon.trace.Traceable;
import net.sf.saxon.trace.TraceableComponent;
import org.eclipse.lsp4j.debug.*;
import org.eclipse.lsp4j.debug.Thread;
import org.eclipse.lsp4j.debug.launch.DSPLauncher;
import org.eclipse.lsp4j.debug.services.IDebugProtocolClient;
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import io.github.hutchkintoot.xslt.core.Extensions;
import io.github.hutchkintoot.xslt.core.RunRequest;
import io.github.hutchkintoot.xslt.core.SaxonRunner;
import io.github.hutchkintoot.xslt.core.Scenarios;
import io.github.hutchkintoot.xslt.core.XmlDoc;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Debug Adapter Protocol server for XSLT. The transformation runs on its own thread with a
 * Saxon TraceListener; when it must stop, that thread blocks until the client resumes it.
 */
public final class XsltDebugAdapter implements IDebugProtocolServer {

    public static void launch(InputStream in, OutputStream out) throws Exception {
        XsltDebugAdapter adapter = new XsltDebugAdapter();
        adapter.exitOnDisconnect = true;
        Launcher<IDebugProtocolClient> launcher = DSPLauncher.createServerLauncher(adapter, in, out);
        adapter.client = launcher.getRemoteProxy();
        launcher.startListening().get();
    }

    static final int THREAD_ID = 1;

    IDebugProtocolClient client;
    /** The process exits after a disconnect (not in tests). */
    boolean exitOnDisconnect;
    private boolean linesStartAt1 = true;
    private boolean columnsStartAt1 = true;

    // launch state
    private RunRequest request;
    private boolean stopOnEntry;
    private boolean showContextFrame = true;
    private boolean launched, configured, started;
    private SaxonRunner runner;
    private java.lang.Thread worker;

    /** Breakpoints by normalised file path. */
    private final Map<Path, List<Bp>> breakpoints = new ConcurrentHashMap<>();
    private int nextBpId = 1;

    private static final class Bp {
        int id;
        int line;
        String condition, hitCondition, logMessage;
        int hits;
    }

    // execution state, guarded by lock
    private final Object lock = new Object();
    private enum Step { NONE, IN, OVER, OUT }
    private Step step = Step.NONE;
    private int stepFrameDepth;
    private String stepFile;
    private int stepLine;
    private boolean pauseRequested, terminateRequested, suspended, resume;
    private boolean pendingSourceBreak;
    private String pendingSourceDescription;

    /** Component-level frames (templates, functions, global variables), innermost last. */
    private final List<Frame> frames = new ArrayList<>();
    /** Every traced construct currently being executed, innermost last. */
    private final List<Traceable> active = new ArrayList<>();
    private Item currentItem;

    private static final class Frame {
        final String name;
        final Traceable component;
        XPathContext ctx;
        String systemId;
        int line, column;

        Frame(String name, Traceable component, XPathContext ctx) {
            this.name = name;
            this.component = component;
            this.ctx = ctx;
        }
    }

    // variable references, valid while suspended
    private final Map<Integer, Supplier<List<Variable>>> refs = new HashMap<>();
    private int nextRef = 1;
    /** Frame ids of the last stackTrace: id -> frame (null for the synthetic context-node frame). */
    private final Map<Integer, Frame> frameIds = new HashMap<>();
    private final Map<Integer, Item> contextFrameItems = new HashMap<>();
    /** The source document's tree; with the controller's document pool, the trees that were parsed from a file. */
    private volatile TreeInfo sourceTree;
    private volatile Controller controller;
    private final Values.Registry reg = new Values.Registry() {
        @Override
        public int register(Supplier<List<Variable>> children) {
            return XsltDebugAdapter.this.register(children);
        }

        @Override
        public boolean inFile(NodeInfo n) {
            return XsltDebugAdapter.this.inFile(n);
        }
    };

    // ------------------------------------------------------------------ setup

    @Override
    public CompletableFuture<Capabilities> initialize(InitializeRequestArguments args) {
        if (args.getLinesStartAt1() != null) linesStartAt1 = args.getLinesStartAt1();
        if (args.getColumnsStartAt1() != null) columnsStartAt1 = args.getColumnsStartAt1();
        Capabilities c = new Capabilities();
        c.setSupportsConfigurationDoneRequest(true);
        c.setSupportsConditionalBreakpoints(true);
        c.setSupportsHitConditionalBreakpoints(true);
        c.setSupportsLogPoints(true);
        c.setSupportsEvaluateForHovers(true);
        c.setSupportsTerminateRequest(true);
        c.setSupportTerminateDebuggee(true);
        return CompletableFuture.completedFuture(c);
    }

    @Override
    public CompletableFuture<Void> launch(Map<String, Object> args) {
        try {
            request = toRequest(args);
            // a missing class is a launch error; an initializer that fails is reported when it runs
            request.extensions().load();
        } catch (Exception e) {
            CompletableFuture<Void> f = new CompletableFuture<>();
            f.completeExceptionally(new org.eclipse.lsp4j.jsonrpc.ResponseErrorException(
                    new org.eclipse.lsp4j.jsonrpc.messages.ResponseError(1, e.getMessage(), null)));
            // let the client show the error, then end the session
            CompletableFuture.runAsync(() -> {
                sleep(100);
                client.terminated(new TerminatedEventArguments());
            });
            return f;
        }
        stopOnEntry = bool(args.get("stopOnEntry"), false);
        showContextFrame = bool(args.get("showContextFrame"), true);
        synchronized (lock) {
            launched = true;
        }
        CompletableFuture.runAsync(() -> {
            sleep(20); // after the launch response
            client.initialized();
        });
        maybeStart();
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> configurationDone(ConfigurationDoneArguments args) {
        synchronized (lock) {
            configured = true;
        }
        maybeStart();
        return CompletableFuture.completedFuture(null);
    }

    private static void sleep(long ms) {
        try {
            java.lang.Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private static boolean bool(Object o, boolean dflt) {
        if (o instanceof Boolean b) return b;
        if (o instanceof String s) return s.equals("true") || s.equals("yes");
        return dflt;
    }

    private static String str(Map<String, Object> args, String key) {
        Object o = args.get(key);
        if (o == null) return null;
        String s = o.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static String expandHome(String p) {
        return p.startsWith("~/") ? System.getProperty("user.home") + p.substring(1) : p;
    }

    /** A string, or the strings of a list; blanks left out. */
    private static List<String> strings(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> l) {
            for (Object c : l) if (c != null && !c.toString().isBlank()) out.add(c.toString().trim());
        } else if (o != null && !o.toString().isBlank()) {
            out.add(o.toString().trim());
        }
        return out;
    }

    /** Builds the run request from launch arguments: a scenario, a file to resolve, or explicit fields. */
    static RunRequest toRequest(Map<String, Object> args) throws Exception {
        Path cwd = str(args, "cwd") != null ? Path.of(str(args, "cwd")) : Path.of("").toAbsolutePath();
        String scenario = str(args, "scenario");
        String file = str(args, "file");
        String stylesheet = str(args, "stylesheet");
        RunRequest r;
        if (stylesheet != null) {
            r = new RunRequest();
            r.stylesheet = cwd.resolve(stylesheet).normalize();
            r.name = r.stylesheet.getFileName().toString();
            r.useProject(Scenarios.find(r.stylesheet));
        } else if (scenario != null || file != null) {
            Path start = file != null ? cwd.resolve(file) : cwd;
            Scenarios sc = Scenarios.find(start);
            if (file != null) r = RunRequest.resolve(cwd.resolve(file), scenario, sc);
            else r = sc.named(scenario).map(RunRequest::of)
                    .orElseThrow(() -> new IllegalArgumentException("no scenario named '" + scenario + "' in " + sc.file));
            r.useProject(sc);
        } else {
            throw new IllegalArgumentException("launch configuration needs \"stylesheet\", \"file\" or \"scenario\"");
        }
        if (str(args, "source") != null) r.source = cwd.resolve(str(args, "source")).normalize();
        if (str(args, "output") != null) r.output = cwd.resolve(str(args, "output")).normalize();
        if (str(args, "initialTemplate") != null) r.initialTemplate = str(args, "initialTemplate");
        if (str(args, "initialMode") != null) r.initialMode = str(args, "initialMode");
        if (args.get("catalogs") instanceof List<?> cats) {
            // the launch configuration's catalogs replace the project's
            List<Path> list = new ArrayList<>();
            for (Object c : cats) if (c != null && !c.toString().isBlank()) list.add(cwd.resolve(expandHome(c.toString().trim())).normalize());
            r.catalogs = list;
        } else if (str(args, "catalogs") != null) {
            r.catalogs = List.of(cwd.resolve(expandHome(str(args, "catalogs"))).normalize());
        }
        // the launch configuration's extensions replace the project's
        if (args.containsKey("classpath")) {
            List<Path> list = new ArrayList<>();
            for (String c : strings(args.get("classpath"))) list.add(cwd.resolve(expandHome(c)).normalize());
            r.classpath = list;
        }
        if (args.containsKey("initializer")) r.initializers = strings(args.get("initializer"));
        if (args.get("params") instanceof Map<?, ?> p) {
            for (var e : p.entrySet()) r.params.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
        }
        if (r.source == null && r.initialTemplate == null) {
            String it = RunRequest.initialTemplateOf(XmlDoc.parse(Files.readString(r.stylesheet)));
            if (it == null) throw new IllegalArgumentException("no source document: set \"source\" or \"initialTemplate\", or use a scenario");
            r.initialTemplate = it;
        }
        return r;
    }

    private void maybeStart() {
        synchronized (lock) {
            if (!launched || !configured || started) return;
            started = true;
        }
        worker = new java.lang.Thread(this::runTransformation, "xslt-debuggee");
        worker.setDaemon(true);
        worker.start();
        ThreadEventArguments te = new ThreadEventArguments();
        te.setReason("started");
        te.setThreadId(THREAD_ID);
        client.thread(te);
    }

    private void runTransformation() {
        try {
            runner = SaxonRunner.forRequest(request);
        } catch (Extensions.ExtensionsException e) {
            output("stderr", "✗ " + e.getMessage() + "\n");
            ExitedEventArguments ex = new ExitedEventArguments();
            ex.setExitCode(2);
            client.exited(ex);
            client.terminated(new TerminatedEventArguments());
            return;
        }
        SaxonRunner.Hooks hooks = new SaxonRunner.Hooks();
        hooks.onDiag = d -> output(d.warning() ? "console" : "stderr", d.format() + "\n");
        hooks.onMessage = m -> output("console", m + "\n");
        hooks.traceListener = new Listener();
        hooks.onSource = n -> sourceTree = n.getUnderlyingNode().getTreeInfo();
        int exit = 0;
        output("console", "» " + describe(request) + "\n");
        try {
            XsltExecutable exe = runner.compile(request.stylesheet, true, hooks.onDiag);
            if (stopOnEntry) {
                synchronized (lock) {
                    step = Step.IN;
                }
            }
            OutputStream out = request.output == null ? new ConsoleStream() : OutputStream.nullOutputStream();
            runner.run(request, exe, out, hooks);
            out.flush();
            if (request.output != null) output("console", "\n✓ wrote " + request.output + "\n");
            else output("console", "\n✓ done\n");
        } catch (Terminated t) {
            output("console", "\n■ terminated\n");
            exit = 1;
        } catch (SaxonApiException e) {
            if (e.getCause() instanceof Terminated || (e.getCause() != null && e.getCause().getCause() instanceof Terminated)) {
                output("console", "\n■ terminated\n");
            } else {
                output("stderr", "\n" + SaxonRunner.Diag.of(e).format() + "\n✗ failed\n");
            }
            exit = 1;
        } catch (Throwable e) {
            Throwable c = e;
            while (c != null && !(c instanceof Terminated)) c = c.getCause();
            if (c != null) output("console", "\n■ terminated\n");
            else output("stderr", "\n✗ " + e + "\n");
            exit = 1;
        }
        ExitedEventArguments ex = new ExitedEventArguments();
        ex.setExitCode(exit);
        client.exited(ex);
        client.terminated(new TerminatedEventArguments());
    }

    private static String describe(RunRequest r) {
        StringBuilder sb = new StringBuilder(r.stylesheet.toString());
        if (r.source != null) sb.append(" on ").append(r.source);
        if (r.initialTemplate != null) sb.append(" from template ").append(r.initialTemplate);
        return sb.toString();
    }

    private void output(String category, String text) {
        OutputEventArguments o = new OutputEventArguments();
        o.setCategory(category);
        o.setOutput(text);
        client.output(o);
    }

    /** Principal result sent to the debug console as it is written. */
    private final class ConsoleStream extends OutputStream {
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

        @Override
        public void write(int b) {
            buf.write(b);
            if (b == '\n' && buf.size() > 4096) flush();
        }

        @Override
        public void write(byte[] b, int off, int len) {
            buf.write(b, off, len);
            if (buf.size() > 4096) flush();
        }

        @Override
        public void flush() {
            if (buf.size() == 0) return;
            output("stdout", buf.toString(StandardCharsets.UTF_8));
            buf.reset();
        }
    }

    static final class Terminated extends RuntimeException {
        Terminated() {
            super("terminated by the debugger", null, false, false);
        }
    }

    // ------------------------------------------------------------------ breakpoints

    @Override
    public CompletableFuture<SetBreakpointsResponse> setBreakpoints(SetBreakpointsArguments args) {
        Path path = normPath(args.getSource().getPath());
        List<Bp> list = new ArrayList<>();
        List<Breakpoint> result = new ArrayList<>();
        if (args.getBreakpoints() != null) {
            for (SourceBreakpoint sb : args.getBreakpoints()) {
                Bp bp = new Bp();
                bp.id = nextBpId++;
                bp.line = linesStartAt1 ? sb.getLine() : sb.getLine() + 1;
                bp.condition = blankToNull(sb.getCondition());
                bp.hitCondition = blankToNull(sb.getHitCondition());
                bp.logMessage = blankToNull(sb.getLogMessage());
                list.add(bp);
                Breakpoint b = new Breakpoint();
                b.setId(bp.id);
                b.setVerified(true);
                b.setLine(sb.getLine());
                b.setSource(args.getSource());
                result.add(b);
            }
        }
        if (path != null) breakpoints.put(path, list);
        SetBreakpointsResponse r = new SetBreakpointsResponse();
        r.setBreakpoints(result.toArray(new Breakpoint[0]));
        return CompletableFuture.completedFuture(r);
    }

    @Override
    public CompletableFuture<SetExceptionBreakpointsResponse> setExceptionBreakpoints(SetExceptionBreakpointsArguments args) {
        return CompletableFuture.completedFuture(new SetExceptionBreakpointsResponse());
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    static Path normPath(String p) {
        if (p == null) return null;
        try {
            Path path = p.startsWith("file:") ? Path.of(URI.create(p)) : Path.of(p);
            return path.toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return null;
        }
    }

    static Path pathOfSystemId(String systemId) {
        if (systemId == null) return null;
        try {
            return systemId.startsWith("file:") ? Path.of(URI.create(systemId)).normalize() : Path.of(systemId).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ trace listener

    /**
     * Whether the node's line number is a place in the file its system id names: true for the source document and
     * the documents loaded with doc() or document(). A tree the stylesheet built (a temporary tree, a copy) has the
     * lines of the instructions that wrote its nodes, and no file of its own.
     */
    private boolean inFile(NodeInfo n) {
        if (n.getLineNumber() <= 0 || n.getSystemId() == null) return false;
        TreeInfo t = n.getTreeInfo();
        if (t == sourceTree) return true;
        Controller c = controller;
        return c != null && c.getDocumentPool().contains(t);
    }

    private final class Listener implements TraceListener {

        @Override
        public void open(Controller c) {
            controller = c;
        }

        @Override
        public void enter(Traceable t, Map<String, Object> props, XPathContext ctx) {
            if (java.lang.Thread.currentThread() != worker) return;
            synchronized (lock) {
                if (terminateRequested) throw new Terminated();
                Traceable parent = active.isEmpty() ? null : active.get(active.size() - 1);
                active.add(t);
                Location loc = t.getLocation();
                if (t instanceof TraceableComponent) {
                    Frame f = new Frame(componentName(t), t, ctx);
                    if (loc != null) {
                        f.systemId = loc.getSystemId();
                        f.line = loc.getLineNumber();
                        f.column = loc.getColumnNumber();
                    }
                    frames.add(f);
                    return;
                }
                if (loc == null || loc.getLineNumber() <= 0 || loc.getSystemId() == null) return;
                if (frames.isEmpty()) frames.add(new Frame("(transformation)", null, ctx));
                Frame top = frames.get(frames.size() - 1);
                top.ctx = ctx;
                top.systemId = loc.getSystemId();
                top.line = loc.getLineNumber();
                top.column = loc.getColumnNumber();
                String reason = stopReason(t, parent, top, ctx);
                if (reason != null) suspend(reason, pendingSourceDescription);
            }
        }

        @Override
        public void leave(Traceable t) {
            if (java.lang.Thread.currentThread() != worker) return;
            synchronized (lock) {
                for (int i = active.size() - 1; i >= 0; i--) {
                    if (active.get(i) == t) {
                        while (active.size() > i) active.remove(active.size() - 1);
                        break;
                    }
                }
                if (t instanceof TraceableComponent) {
                    for (int i = frames.size() - 1; i >= 0; i--) {
                        if (frames.get(i).component == t) {
                            while (frames.size() > i) frames.remove(frames.size() - 1);
                            break;
                        }
                    }
                }
            }
        }

        @Override
        public void startCurrentItem(Item item) {
            if (java.lang.Thread.currentThread() != worker) return;
            synchronized (lock) {
                currentItem = item;
                if (item instanceof NodeInfo n && inFile(n)) {
                    Path p = pathOfSystemId(n.getSystemId());
                    List<Bp> bps = p == null ? null : breakpoints.get(p);
                    if (bps != null) {
                        for (Bp bp : bps) {
                            if (bp.line == n.getLineNumber()) {
                                pendingSourceBreak = true;
                                pendingSourceDescription = "source node " + Values.node(n, true);
                            }
                        }
                    }
                }
            }
        }

        @Override
        public void endCurrentItem(Item item) {
        }
    }

    private static String componentName(Traceable t) {
        try {
            if (t instanceof TemplateRule tr) {
                String m = tr.getMatchPattern() == null ? "?" : tr.getMatchPattern().toShortString();
                return "template match=\"" + m + "\"";
            }
            if (t instanceof NamedTemplate nt) return "template " + nt.getTemplateName().getDisplayName();
            if (t instanceof UserFunction uf) return "function " + uf.getFunctionName().getDisplayName() + "#" + uf.getArity();
            if (t instanceof GlobalVariable gv) return "$" + gv.getVariableQName().getDisplayName();
            StructuredQName n = t.getObjectName();
            return n == null ? t.getClass().getSimpleName() : n.getDisplayName();
        } catch (RuntimeException e) {
            return t.getClass().getSimpleName();
        }
    }

    /** Decides whether to stop before this instruction. Called with the lock held. */
    private String stopReason(Traceable t, Traceable parent, Frame top, XPathContext ctx) {
        int depth = frames.size();
        String file = top.systemId;
        int line = top.line;
        if (pauseRequested) {
            pauseRequested = false;
            return "pause";
        }
        if (pendingSourceBreak) {
            pendingSourceBreak = false;
            return "breakpoint";
        }
        pendingSourceDescription = null;
        boolean newLine = !(file.equals(stepFile) && line == stepLine);
        switch (step) {
            case IN -> {
                if (newLine || depth != stepFrameDepth) return "step";
            }
            case OVER -> {
                if (depth < stepFrameDepth || (depth == stepFrameDepth && newLine)) return "step";
            }
            case OUT -> {
                if (depth < stepFrameDepth) return "step";
            }
            default -> {}
        }
        // line breakpoints: stop at the outermost instruction on the line
        Path p = pathOfSystemId(file);
        List<Bp> bps = p == null ? null : breakpoints.get(p);
        if (bps == null || bps.isEmpty()) return null;
        if (parent != null && !(parent instanceof TraceableComponent)) {
            Location pl = parent.getLocation();
            if (pl != null && pl.getLineNumber() == line && file.equals(pl.getSystemId())) return null;
        }
        for (Bp bp : bps) {
            if (bp.line != line) continue;
            if (bp.condition != null && !conditionTrue(bp.condition, top)) continue;
            bp.hits++;
            if (bp.hitCondition != null && !hitConditionMet(bp.hitCondition, bp.hits)) continue;
            if (bp.logMessage != null) {
                output("console", interpolate(bp.logMessage, top) + "\n");
                continue;
            }
            return "breakpoint";
        }
        return null;
    }

    private static boolean hitConditionMet(String cond, int hits) {
        String c = cond.trim();
        try {
            if (c.startsWith(">=")) return hits >= Integer.parseInt(c.substring(2).trim());
            if (c.startsWith(">")) return hits > Integer.parseInt(c.substring(1).trim());
            if (c.startsWith("%")) return hits % Integer.parseInt(c.substring(1).trim()) == 0;
            if (c.startsWith("==")) return hits == Integer.parseInt(c.substring(2).trim());
            return hits == Integer.parseInt(c);
        } catch (NumberFormatException e) {
            return true;
        }
    }

    private boolean conditionTrue(String xpath, Frame f) {
        try {
            XdmValue v = evaluateIn(xpath, f);
            return effectiveBoolean(v);
        } catch (Exception e) {
            output("stderr", "breakpoint condition " + xpath + ": " + e.getMessage() + "\n");
            return true;
        }
    }

    private static boolean effectiveBoolean(XdmValue v) {
        if (v.size() == 0) return false;
        XdmItem first = v.itemAt(0);
        if (first.isNode()) return true;
        if (v.size() > 1) return true;
        Object o = ((XdmAtomicValue) first).getValue();
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.doubleValue() != 0 && !Double.isNaN(n.doubleValue());
        return !first.getStringValue().isEmpty();
    }

    /** Log message with {xpath} parts evaluated. */
    private String interpolate(String msg, Frame f) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < msg.length()) {
            int open = msg.indexOf('{', i);
            int close = open < 0 ? -1 : msg.indexOf('}', open);
            if (open < 0 || close < 0) {
                sb.append(msg.substring(i));
                break;
            }
            sb.append(msg, i, open);
            String expr = msg.substring(open + 1, close);
            try {
                XdmValue v = evaluateIn(expr, f);
                StringBuilder vs = new StringBuilder();
                for (XdmItem it : v) {
                    if (!vs.isEmpty()) vs.append(' ');
                    vs.append(it.getStringValue());
                }
                sb.append(vs);
            } catch (Exception e) {
                sb.append("<").append(e.getMessage()).append(">");
            }
            i = close + 1;
        }
        return sb.toString();
    }

    /** Blocks the transformation thread until resumed. Called with the lock held. */
    private void suspend(String reason, String description) {
        step = Step.NONE;
        suspended = true;
        resume = false;
        refs.clear();
        nextRef = 1;
        StoppedEventArguments ev = new StoppedEventArguments();
        ev.setReason(reason);
        ev.setThreadId(THREAD_ID);
        ev.setAllThreadsStopped(true);
        if (description != null) ev.setDescription(description);
        client.stopped(ev);
        while (!resume && !terminateRequested) {
            try {
                lock.wait();
            } catch (InterruptedException e) {
                break;
            }
        }
        suspended = false;
        pendingSourceDescription = null;
        if (terminateRequested) throw new Terminated();
    }

    private void resume(Step s) {
        synchronized (lock) {
            step = s;
            Frame top = frames.isEmpty() ? null : frames.get(frames.size() - 1);
            stepFrameDepth = frames.size();
            stepFile = top == null ? null : top.systemId;
            stepLine = top == null ? -1 : top.line;
            resume = true;
            lock.notifyAll();
        }
    }

    // ------------------------------------------------------------------ execution control

    @Override
    public CompletableFuture<ContinueResponse> continue_(ContinueArguments args) {
        resume(Step.NONE);
        ContinueResponse r = new ContinueResponse();
        r.setAllThreadsContinued(true);
        return CompletableFuture.completedFuture(r);
    }

    @Override
    public CompletableFuture<Void> next(NextArguments args) {
        resume(Step.OVER);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> stepIn(StepInArguments args) {
        resume(Step.IN);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> stepOut(StepOutArguments args) {
        resume(Step.OUT);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> pause(PauseArguments args) {
        synchronized (lock) {
            pauseRequested = true;
        }
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> terminate(TerminateArguments args) {
        stopWorker();
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> disconnect(DisconnectArguments args) {
        stopWorker();
        if (exitOnDisconnect) {
            CompletableFuture.runAsync(() -> {
                sleep(200);
                System.exit(0);
            });
        }
        return CompletableFuture.completedFuture(null);
    }

    private void stopWorker() {
        synchronized (lock) {
            terminateRequested = true;
            lock.notifyAll();
        }
        if (worker == null) {
            client.terminated(new TerminatedEventArguments());
        }
    }

    @Override
    public CompletableFuture<ThreadsResponse> threads() {
        ThreadsResponse r = new ThreadsResponse();
        Thread t = new Thread();
        t.setId(THREAD_ID);
        t.setName("XSLT " + (request == null ? "" : request.stylesheet.getFileName()));
        r.setThreads(new Thread[]{t});
        return CompletableFuture.completedFuture(r);
    }

    // ------------------------------------------------------------------ inspection

    @Override
    public CompletableFuture<StackTraceResponse> stackTrace(StackTraceArguments args) {
        List<StackFrame> out = new ArrayList<>();
        synchronized (lock) {
            frameIds.clear();
            contextFrameItems.clear();
            int id = 1;
            for (int i = frames.size() - 1; i >= 0; i--) {
                Frame f = frames.get(i);
                if (f.line <= 0) continue;
                out.add(frame(id, f.name, f.systemId, f.line, f.column));
                frameIds.put(id++, f);
                if (i == frames.size() - 1 && showContextFrame) {
                    Item ci = contextItem(f);
                    if (ci instanceof NodeInfo n && inFile(n)) {
                        StackFrame cf = frame(id, "context: " + Values.node(n, true), n.getSystemId(), n.getLineNumber(), Math.max(1, n.getColumnNumber()));
                        cf.setPresentationHint(StackFramePresentationHint.LABEL);
                        out.add(cf);
                        frameIds.put(id, f);
                        contextFrameItems.put(id++, n);
                    }
                }
            }
        }
        StackTraceResponse r = new StackTraceResponse();
        r.setStackFrames(out.toArray(new StackFrame[0]));
        r.setTotalFrames(out.size());
        return CompletableFuture.completedFuture(r);
    }

    private StackFrame frame(int id, String name, String systemId, int line, int column) {
        StackFrame sf = new StackFrame();
        sf.setId(id);
        sf.setName(name);
        Source src = new Source();
        Path p = pathOfSystemId(systemId);
        src.setPath(p == null ? systemId : p.toString());
        src.setName(p == null ? systemId : p.getFileName().toString());
        sf.setSource(src);
        sf.setLine(linesStartAt1 ? line : line - 1);
        int col = Math.max(1, column);
        sf.setColumn(columnsStartAt1 ? col : col - 1);
        return sf;
    }

    private Item contextItem(Frame f) {
        try {
            return f.ctx == null ? currentItem : f.ctx.getContextItem();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private int register(Supplier<List<Variable>> s) {
        int id = nextRef++;
        refs.put(id, s);
        return id;
    }

    @Override
    public CompletableFuture<ScopesResponse> scopes(ScopesArguments args) {
        List<Scope> scopes = new ArrayList<>();
        synchronized (lock) {
            Frame f = frameIds.get(args.getFrameId());
            if (f != null) {
                Item ctxItem = contextFrameItems.containsKey(args.getFrameId()) ? contextFrameItems.get(args.getFrameId()) : contextItem(f);
                scopes.add(scope("Context", register(() -> contextVariables(f, ctxItem)), false));
                scopes.add(scope("Locals", register(() -> localVariables(f)), false));
                scopes.add(scope("Globals", register(this::globalVariables), true));
            }
        }
        ScopesResponse r = new ScopesResponse();
        r.setScopes(scopes.toArray(new Scope[0]));
        return CompletableFuture.completedFuture(r);
    }

    private static Scope scope(String name, int ref, boolean expensive) {
        Scope s = new Scope();
        s.setName(name);
        s.setVariablesReference(ref);
        s.setExpensive(expensive);
        return s;
    }

    @Override
    public CompletableFuture<VariablesResponse> variables(VariablesArguments args) {
        List<Variable> vars;
        synchronized (lock) {
            Supplier<List<Variable>> s = refs.get(args.getVariablesReference());
            vars = s == null ? List.of() : Values.safe(s::get, e -> List.of(Values.text("error", e.toString())));
        }
        VariablesResponse r = new VariablesResponse();
        r.setVariables(vars.toArray(new Variable[0]));
        return CompletableFuture.completedFuture(r);
    }

    private List<Variable> contextVariables(Frame f, Item ctxItem) {
        List<Variable> out = new ArrayList<>();
        out.add(Values.variable(".", ctxItem, reg));
        XPathContext ctx = f.ctx;
        if (ctx != null) {
            try {
                FocusIterator it = ctx.getCurrentIterator();
                if (it != null) {
                    out.add(Values.text("position()", String.valueOf(it.position())));
                    if (it instanceof LastPositionFinder lpf && lpf.supportsGetLength()) {
                        out.add(Values.text("last()", String.valueOf(lpf.getLength())));
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                Component.M mode = ctx.getCurrentMode();
                if (mode != null && mode.getActor() != null) {
                    StructuredQName mn = mode.getActor().getModeName();
                    out.add(Values.text("mode", mn == null ? "#unnamed" : mn.getDisplayName().replace("xsl:unnamed", "#unnamed")));
                }
            } catch (Throwable ignored) {
            }
            try {
                if (ctx.getCurrentTemplateRule() != null) {
                    out.add(Values.text("template rule", "match=\"" + ctx.getCurrentTemplateRule().getPattern().toShortString() + "\""));
                }
            } catch (Throwable ignored) {
            }
            try {
                var gi = ctx.getCurrentGroupIterator();
                if (gi != null) {
                    out.add(Values.variable("current-grouping-key()", gi.getCurrentGroupingKey(), reg));
                    out.add(Values.variable("current-group()", gi.currentGroup().materialize(), reg));
                }
            } catch (Throwable ignored) {
            }
            try {
                var ri = ctx.getCurrentRegexIterator();
                if (ri != null) {
                    out.add(Values.text("regex-match", ri.isMatching() ? "matching" : "non-matching"));
                    if (ri.isMatching()) {
                        for (int g = 0; g <= Math.min(9, ri.getNumberOfGroups()); g++) {
                            var v = ri.getRegexGroup(g);
                            out.add(Values.text("regex-group(" + g + ")", "\"" + (v == null ? "" : v.toString()) + "\""));
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (ctxItem instanceof NodeInfo n && inFile(n)) {
            out.add(Values.text("source", Values.fileName(n.getSystemId()) + (n.getLineNumber() > 0 ? ":" + n.getLineNumber() : "")));
        }
        return out;
    }

    private List<Variable> localVariables(Frame f) {
        List<Variable> out = new ArrayList<>();
        for (var e : locals(f).entrySet()) out.add(Values.variable("$" + e.getKey().getDisplayName(), e.getValue(), reg));
        return out;
    }

    /** Local variables of a frame that hold a value (slot name to value). */
    private Map<StructuredQName, Sequence> locals(Frame f) {
        Map<StructuredQName, Sequence> out = new LinkedHashMap<>();
        if (f.ctx == null) return out;
        try {
            net.sf.saxon.expr.StackFrame sf = f.ctx.getStackFrame();
            if (sf == null) return out;
            SlotManager map = sf.getStackFrameMap();
            Sequence[] values = sf.getStackFrameValues();
            if (map == null || values == null) return out;
            List<StructuredQName> names = map.getVariableMap();
            for (int i = 0; i < Math.min(names.size(), values.length); i++) {
                StructuredQName n = names.get(i);
                if (n == null || values[i] == null) continue;
                if (n.getLocalPart().startsWith("zz") || n.getURI().equals("http://saxon.sf.net/generated-variable")) continue;
                out.put(n, values[i]); // later slots shadow earlier ones with the same name
            }
        } catch (Throwable ignored) {
        }
        try {
            out.putAll(constantLocals(f));
        } catch (Throwable ignored) {
        }
        return out;
    }

    private final Map<String, XmlDoc> docCache = new HashMap<>();
    /** Constant value of a local xsl:variable (by module and element offset); empty when it isn't a constant. */
    private final Map<String, Optional<GroundedValue>> constantCache = new HashMap<>();

    /**
     * Local variables in scope at the frame's instruction whose nearest declaration has a constant {@code select}.
     * Saxon replaces references to these with the constant and gives them no stack slot, whatever the optimization
     * level, so they are read from the stylesheet source instead.
     */
    private Map<StructuredQName, Sequence> constantLocals(Frame f) {
        Map<StructuredQName, Sequence> out = new LinkedHashMap<>();
        if (f.systemId == null || f.line <= 0) return out;
        XmlDoc d = docCache.computeIfAbsent(f.systemId, sid -> {
            try {
                return XmlDoc.parse(Files.readString(pathOfSystemId(sid)));
            } catch (IOException | RuntimeException e) {
                return null;
            }
        });
        if (d == null || d.root == null) return out;
        XmlDoc.Element at = instructionAt(d, f.line, f.column);
        if (at == null) return out;
        // the in-scope declarations, outermost first: preceding siblings of each ancestor-or-self below the declarations
        List<XmlDoc.Element> chain = new ArrayList<>();
        for (XmlDoc.Element e = at; e != null && e.parent != null && e.parent != d.root; e = e.parent) chain.add(0, e);
        Map<StructuredQName, XmlDoc.Element> nearest = new LinkedHashMap<>();
        for (XmlDoc.Element e : chain) {
            for (XmlDoc.Element s : e.parent.children) {
                if (s == e) break;
                if (!s.isXsl("variable") && !s.isXsl("param")) continue;
                StructuredQName name = variableName(s);
                if (name == null) continue;
                nearest.remove(name);
                nearest.put(name, s);
            }
        }
        for (var e : nearest.entrySet()) {
            XmlDoc.Element v = e.getValue();
            if (!v.isXsl("variable")) continue; // parameters always get a slot
            Optional<GroundedValue> c = constantCache.computeIfAbsent(f.systemId + "#" + v.start, k -> constantValue(v, f.systemId));
            c.ifPresent(g -> out.put(e.getKey(), g));
        }
        return out;
    }

    /** The innermost element at a Saxon location (the line and column just after the instruction's start tag). */
    private static XmlDoc.Element instructionAt(XmlDoc d, int line, int column) {
        if (column > 0) return d.elementAt(Math.max(0, d.offset(line - 1, column - 1) - 1));
        XmlDoc.Element best = null;
        for (XmlDoc.Element e : d.all) {
            int tagEnd = e.startTagEnd >= 0 ? e.startTagEnd - 1 : e.nameEnd;
            if (d.line(tagEnd) == line - 1 && (best == null || e.start > best.start)) best = e;
        }
        return best;
    }

    private static StructuredQName variableName(XmlDoc.Element v) {
        String n = v.attrValue("name");
        if (n == null || n.isBlank()) return null;
        n = n.trim();
        int colon = n.indexOf(':');
        if (colon < 0) return new StructuredQName("", NamespaceUri.NULL, n);
        String uri = v.resolvePrefix(n.substring(0, colon));
        if (uri == null) return null;
        return new StructuredQName(n.substring(0, colon), NamespaceUri.of(uri), n.substring(colon + 1));
    }

    /** The variable's value if its select expression compiles to a constant, as Saxon would inline it. */
    private Optional<GroundedValue> constantValue(XmlDoc.Element v, String systemId) {
        String select = v.attrValue("select");
        if (select == null || select.isBlank()) return Optional.empty();
        try {
            XPathCompiler xpc = runner.processor.newXPathCompiler();
            xpc.setLanguageVersion("3.1");
            declareNamespaces(xpc, systemId);
            var exp = xpc.compile(select).getUnderlyingExpression().getInternalExpression();
            if (exp instanceof net.sf.saxon.expr.Literal lit) return Optional.of(lit.getGroundedValue());
        } catch (SaxonApiException | RuntimeException ignored) {
        }
        return Optional.empty();
    }

    private List<Variable> globalVariables() {
        List<Variable> out = new ArrayList<>();
        for (var e : globals().entrySet()) {
            out.add(Values.variable("$" + e.getKey().getDisplayName(), e.getValue(), reg));
        }
        if (out.isEmpty()) out.add(Values.text("(none)", ""));
        return out;
    }

    /** Global variables and parameters; unevaluated ones map to null. */
    private Map<StructuredQName, Sequence> globals() {
        Map<StructuredQName, Sequence> out = new LinkedHashMap<>();
        Frame any = frames.isEmpty() ? null : frames.get(frames.size() - 1);
        if (any == null || any.ctx == null) return out;
        try {
            Controller c = any.ctx.getController();
            var pkg = c.getExecutable().getTopLevelPackage();
            List<GlobalVariable> gvs = new ArrayList<>(pkg.getGlobalVariableList());
            if (pkg instanceof net.sf.saxon.style.StylesheetPackage sp) {
                for (Component comp : sp.getComponentIndex().values()) {
                    if (comp.getActor() instanceof GlobalVariable gv && !gvs.contains(gv)) gvs.add(gv);
                }
            }
            gvs.sort(Comparator.comparing(gv -> gv.getVariableQName().getDisplayName()));
            for (GlobalVariable gv : gvs) {
                if (gv.getVariableQName().getURI().equals("http://saxon.sf.net/generated-variable")) continue;
                Sequence v = null;
                try {
                    v = c.getBindery(gv.getPackageData()).getGlobalVariableValue(gv);
                    if (v == null) {
                        // Saxon evaluates globals lazily; evaluating one here is what the transformation would do
                        // later anyway, and the result is cached in the same way
                        v = gv.evaluateVariable(any.ctx);
                    }
                } catch (Throwable ignored) {
                }
                out.put(gv.getVariableQName(), v);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    // ------------------------------------------------------------------ evaluate

    @Override
    public CompletableFuture<EvaluateResponse> evaluate(EvaluateArguments args) {
        EvaluateResponse r = new EvaluateResponse();
        synchronized (lock) {
            if (!suspended) {
                r.setResult("(not paused)");
                return CompletableFuture.completedFuture(r);
            }
            Frame f = args.getFrameId() != null ? frameIds.get(args.getFrameId()) : null;
            if (f == null && !frames.isEmpty()) f = frames.get(frames.size() - 1);
            String expr = args.getExpression().trim();
            // hovering over a bare variable name
            if (expr.matches("[\\p{L}_][\\w.\\-]*(:[\\p{L}_][\\w.\\-]*)?") && "hover".equals(args.getContext())) expr = "$" + expr;
            try {
                XdmValue v = evaluateIn(expr, f);
                Variable var = Values.variable(expr, v.getUnderlyingValue(), reg);
                r.setResult(var.getValue());
                r.setType(var.getType());
                r.setVariablesReference(var.getVariablesReference());
            } catch (Exception e) {
                if ("hover".equals(args.getContext())) {
                    CompletableFuture<EvaluateResponse> fail = new CompletableFuture<>();
                    fail.completeExceptionally(new org.eclipse.lsp4j.jsonrpc.ResponseErrorException(
                            new org.eclipse.lsp4j.jsonrpc.messages.ResponseError(2, e.getMessage(), null)));
                    return fail;
                }
                r.setResult("error: " + e.getMessage());
            }
        }
        return CompletableFuture.completedFuture(r);
    }

    /**
     * Evaluates XPath with the frame's context item, local and global variables, the stylesheet's namespaces,
     * and XSLT's own functions ({@link XsltFunctions}).
     */
    private XdmValue evaluateIn(String expr, Frame f) throws SaxonApiException {
        XPathCompiler xpc = runner.processor.newXPathCompiler();
        xpc.setLanguageVersion("3.1");
        Map<String, String> ns = f != null && f.systemId != null ? declareNamespaces(xpc, f.systemId) : Map.of();
        Item ci = f == null ? currentItem : contextItem(f);
        addXsltFunctions(xpc, f, ci, ns);
        Map<StructuredQName, Sequence> vars = new LinkedHashMap<>(globals());
        if (f != null) vars.putAll(locals(f));
        Map<QName, XdmValue> bound = new LinkedHashMap<>();
        for (var e : vars.entrySet()) {
            if (e.getValue() == null) continue;
            GroundedValue g = Values.ground(e.getValue());
            if (g == null) continue;
            QName q = new QName(e.getKey());
            if (!expr.contains(q.getLocalName())) continue;
            xpc.declareVariable(q);
            bound.put(q, XdmValue.wrap(g));
        }
        XPathSelector sel;
        try {
            sel = xpc.compile(expr).load();
        } catch (SaxonApiException e) {
            throw explainUnknownFunction(e, ns);
        }
        for (var e : bound.entrySet()) sel.setVariable(e.getKey(), e.getValue());
        if (ci != null) {
            XdmValue w = XdmValue.wrap(ci);
            if (w instanceof XdmItem xi) sel.setContextItem(xi);
        }
        return sel.evaluate();
    }

    /** Gives the compiler XSLT's own functions, bound to the frame ({@link XsltFunctions}). */
    private void addXsltFunctions(XPathCompiler xpc, Frame f, Item ci, Map<String, String> ns) {
        if (!(xpc.getUnderlyingStaticContext() instanceof IndependentContext sc)) return;
        sc.setFunctionLibrary(XsltFunctions.library(f == null ? null : f.ctx, ci, f == null ? null : f.systemId, ns,
                sc.getFunctionLibrary(), runner.processor.getUnderlyingConfiguration()));
    }

    private static final java.util.regex.Pattern UNKNOWN_FUNCTION =
            java.util.regex.Pattern.compile("Cannot find a (\\d+)-argument function named Q\\{([^}]*)\\}([^\\s(]+)\\(\\)");

    /** Says so when an unknown function is one of the stylesheet's own, which the debugger cannot call. */
    private SaxonApiException explainUnknownFunction(SaxonApiException e, Map<String, String> ns) {
        java.util.regex.Matcher m = e.getMessage() == null ? null : UNKNOWN_FUNCTION.matcher(e.getMessage());
        if (m == null || !m.find()) return e;
        int arity = Integer.parseInt(m.group(1));
        StructuredQName name = new StructuredQName("", NamespaceUri.of(m.group(2)), m.group(3));
        if (!isStylesheetFunction(name, arity)) return e;
        String prefix = null;
        for (var n : ns.entrySet()) if (n.getValue().equals(m.group(2)) && !n.getKey().isEmpty()) prefix = n.getKey();
        String shown = (prefix != null ? prefix + ":" : "Q{" + m.group(2) + "}") + m.group(3) + "#" + arity;
        return new SaxonApiException(shown + " is a stylesheet function: calling the stylesheet's own functions is not available in the debugger");
    }

    private boolean isStylesheetFunction(StructuredQName name, int arity) {
        Frame any = frames.isEmpty() ? null : frames.get(frames.size() - 1);
        if (any == null || any.ctx == null) return false;
        try {
            return any.ctx.getController().getExecutable().getFunctionLibrary().isAvailable(new SymbolicName.F(name, arity), 31);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private final Map<String, Map<String, String>> nsCache = new HashMap<>();

    /** Declares the stylesheet module's namespaces on the compiler, and returns them (prefix to URI). */
    private Map<String, String> declareNamespaces(XPathCompiler xpc, String systemId) {
        Map<String, String> ns = nsCache.computeIfAbsent(systemId, sid -> {
            Map<String, String> m = new LinkedHashMap<>();
            try {
                Path p = pathOfSystemId(sid);
                XmlDoc d = XmlDoc.parse(Files.readString(p));
                if (d.root != null) m.putAll(d.root.nsDecls);
                String xdn = d.root == null ? null : d.root.attrValue("xpath-default-namespace");
                if (xdn != null) m.put("#xpath-default-namespace", xdn);
            } catch (IOException | RuntimeException ignored) {
            }
            return m;
        });
        for (var e : ns.entrySet()) {
            // the default namespace of literal result elements is not XPath's default element namespace
            if (e.getKey().isEmpty() || e.getKey().startsWith("#")) continue;
            xpc.declareNamespace(e.getKey(), e.getValue());
        }
        String xdn = ns.get("#xpath-default-namespace");
        if (xdn != null) xpc.declareNamespace("", xdn);
        return ns;
    }
}
