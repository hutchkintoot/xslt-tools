package io.github.hutchkintoot.xslt.lsp;

import org.eclipse.lsp4j.*;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.jsonrpc.messages.Either3;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageClientAware;
import org.eclipse.lsp4j.services.LanguageServer;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;
import org.eclipse.lsp4j.launch.LSPLauncher;
import io.github.hutchkintoot.xslt.Main;
import io.github.hutchkintoot.xslt.core.Catalogue;
import io.github.hutchkintoot.xslt.core.Symbols;
import io.github.hutchkintoot.xslt.core.Symbols.Decl;
import io.github.hutchkintoot.xslt.core.Symbols.Ref;
import io.github.hutchkintoot.xslt.core.Symbols.SymKind;
import io.github.hutchkintoot.xslt.core.Validator;
import io.github.hutchkintoot.xslt.core.Workspace;
import io.github.hutchkintoot.xslt.core.Workspace.Module;
import io.github.hutchkintoot.xslt.core.XmlDoc;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** xslt-ls: diagnostics, completion, hover, navigation and rename for XSLT 1.0–3.0. */
public final class XsltLanguageServer implements LanguageServer, LanguageClientAware, TextDocumentService, WorkspaceService {

    public static void launch(InputStream in, OutputStream out) throws Exception {
        XsltLanguageServer server = new XsltLanguageServer();
        Launcher<LanguageClient> launcher = LSPLauncher.createServerLauncher(server, in, out);
        server.connect(launcher.getRemoteProxy());
        launcher.startListening().get();
    }

    final Workspace ws = new Workspace();
    private final Validator validator = new Validator(ws);
    private final Completer completer = new Completer(ws);
    private volatile boolean snippetSupport = true;
    private LanguageClient client;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "xslt-ls-validate");
        t.setDaemon(true);
        return t;
    });
    private final Map<URI, ScheduledFuture<?>> pending = new ConcurrentHashMap<>();
    /** Files we published diagnostics for, per validated file, so they can be cleared later. */
    private final Map<URI, Set<URI>> published = new ConcurrentHashMap<>();
    private volatile int validateDelayMs = 400;

    @Override
    public void connect(LanguageClient client) {
        this.client = client;
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public CompletableFuture<InitializeResult> initialize(InitializeParams params) {
        if (params.getWorkspaceFolders() != null) {
            for (WorkspaceFolder f : params.getWorkspaceFolders()) addRoot(f.getUri());
        } else if (params.getRootUri() != null) {
            addRoot(params.getRootUri());
        }
        snippetSupport = snippetSupport(params.getCapabilities());
        if (params.getInitializationOptions() instanceof com.google.gson.JsonObject o && o.has("validateDelayMs")) {
            validateDelayMs = o.get("validateDelayMs").getAsInt();
        }
        Boolean load = loadExtensions(params.getInitializationOptions());
        if (load != null) validator.setLoadExtensions(load);
        ServerCapabilities caps = new ServerCapabilities();
        caps.setTextDocumentSync(TextDocumentSyncKind.Full);
        CompletionOptions co = new CompletionOptions(false, List.of("<", " ", "$", ":", "\"", "'", "(", "{", "/", "#", ","));
        caps.setCompletionProvider(co);
        caps.setHoverProvider(true);
        caps.setDefinitionProvider(true);
        caps.setReferencesProvider(true);
        caps.setDocumentSymbolProvider(true);
        caps.setDocumentHighlightProvider(true);
        caps.setRenameProvider(new RenameOptions(true));
        ServerInfo info = new ServerInfo("xslt-ls", Main.VERSION);
        return CompletableFuture.completedFuture(new InitializeResult(caps, info));
    }

    /** Whether the client accepts snippet completions (placeholders like {@code $1}). */
    private static boolean snippetSupport(ClientCapabilities caps) {
        try {
            Boolean b = caps.getTextDocument().getCompletion().getCompletionItem().getSnippetSupport();
            return b != null && b;
        } catch (NullPointerException e) {
            return false;
        }
    }

    private void addRoot(String uri) {
        try {
            ws.addRoot(Path.of(URI.create(uri)));
        } catch (RuntimeException ignored) {
        }
    }

    @Override
    public CompletableFuture<Object> shutdown() {
        scheduler.shutdownNow();
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void exit() {
        System.exit(0);
    }

    @Override
    public TextDocumentService getTextDocumentService() {
        return this;
    }

    @Override
    public WorkspaceService getWorkspaceService() {
        return this;
    }

    // ------------------------------------------------------------------ documents

    @Override
    public void didOpen(DidOpenTextDocumentParams p) {
        URI uri = uri(p.getTextDocument().getUri());
        ws.setOpen(uri, p.getTextDocument().getText());
        scheduleValidation(uri, 0);
    }

    @Override
    public void didChange(DidChangeTextDocumentParams p) {
        URI uri = uri(p.getTextDocument().getUri());
        List<TextDocumentContentChangeEvent> changes = p.getContentChanges();
        if (changes.isEmpty()) return;
        ws.setOpen(uri, changes.get(changes.size() - 1).getText());
        scheduleValidation(uri, validateDelayMs);
    }

    @Override
    public void didClose(DidCloseTextDocumentParams p) {
        URI uri = uri(p.getTextDocument().getUri());
        ws.close(uri);
    }

    @Override
    public void didSave(DidSaveTextDocumentParams p) {
        URI uri = uri(p.getTextDocument().getUri());
        ws.invalidate(uri, false);
        scheduleValidation(uri, 0);
    }

    @Override
    public void didChangeConfiguration(DidChangeConfigurationParams params) {
        Boolean load = loadExtensions(params.getSettings());
        if (load == null) return;
        validator.setLoadExtensions(load);
        for (URI u : ws.openUris()) scheduleValidation(u, 0);
    }

    /**
     * The {@code loadExtensions} setting ({@code {"loadExtensions": true}}, also accepted under
     * {@code "xslt"}), or null when the options don't say.
     */
    static Boolean loadExtensions(Object options) {
        if (!(options instanceof com.google.gson.JsonObject o)) return null;
        if (o.has("xslt") && o.get("xslt").isJsonObject()) {
            Boolean nested = loadExtensions(o.get("xslt"));
            if (nested != null) return nested;
        }
        com.google.gson.JsonElement e = o.get("loadExtensions");
        if (e == null || !e.isJsonPrimitive()) return null;
        return e.getAsJsonPrimitive().isBoolean() ? e.getAsBoolean() : Boolean.parseBoolean(e.getAsString());
    }

    @Override
    public void didChangeWatchedFiles(DidChangeWatchedFilesParams params) {
        for (FileEvent e : params.getChanges()) ws.invalidate(uri(e.getUri()), e.getType() != FileChangeType.Changed);
    }

    private static URI uri(String s) {
        return Workspace.norm(URI.create(s));
    }

    private void scheduleValidation(URI uri, int delayMs) {
        ScheduledFuture<?> old = pending.remove(uri);
        if (old != null) old.cancel(false);
        pending.put(uri, scheduler.schedule(() -> validate(uri), delayMs, TimeUnit.MILLISECONDS));
    }

    private void validate(URI uri) {
        Map<URI, List<Validator.Problem>> result;
        try {
            Module m = ws.module(uri);
            if (m == null) return;
            result = validator.validate(uri);
        } catch (RuntimeException e) {
            log("validation failed: " + e);
            return;
        }
        Set<URI> now = new java.util.HashSet<>(result.keySet());
        Set<URI> before = published.getOrDefault(uri, Set.of());
        for (URI u : before) if (!now.contains(u)) result.put(u, List.of());
        published.put(uri, now);
        for (var e : result.entrySet()) {
            Module m = ws.module(e.getKey());
            List<Diagnostic> diags = new ArrayList<>();
            for (Validator.Problem pr : e.getValue()) {
                Diagnostic d = new Diagnostic();
                d.setRange(m == null ? new Range(new Position(0, 0), new Position(0, 0)) : LspUtil.range(m.doc, pr.start(), pr.end()));
                d.setSeverity(switch (pr.severity()) {
                    case ERROR -> DiagnosticSeverity.Error;
                    case WARNING -> DiagnosticSeverity.Warning;
                    case INFO -> DiagnosticSeverity.Information;
                });
                d.setMessage(pr.message());
                if (pr.code() != null) d.setCode(pr.code());
                d.setSource("saxon");
                diags.add(d);
            }
            client.publishDiagnostics(new PublishDiagnosticsParams(e.getKey().toString(), diags));
        }
    }

    private void log(String msg) {
        if (client != null) client.logMessage(new MessageParams(MessageType.Log, msg));
    }

    private <T> CompletableFuture<T> async(Supplier<T> s) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return s.get();
            } catch (RuntimeException e) {
                log("request failed: " + e);
                java.io.StringWriter sw = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(sw));
                log(sw.toString());
                return null;
            }
        });
    }

    private record At(Module module, int offset) {}

    private At at(TextDocumentIdentifier id, Position p) {
        Module m = ws.module(uri(id.getUri()));
        if (m == null) return null;
        return new At(m, LspUtil.offset(m.doc, p));
    }

    // ------------------------------------------------------------------ completion

    @Override
    public CompletableFuture<Either<List<CompletionItem>, CompletionList>> completion(CompletionParams p) {
        return async(() -> {
            At at = at(p.getTextDocument(), p.getPosition());
            if (at == null) return Either.forLeft(List.of());
            List<CompletionItem> items = completer.complete(at.module, at.offset);
            if (!snippetSupport) items.forEach(LspUtil::toPlainText);
            return Either.forRight(new CompletionList(false, items));
        });
    }

    // ------------------------------------------------------------------ hover

    @Override
    public CompletableFuture<Hover> hover(HoverParams p) {
        return async(() -> {
            At at = at(p.getTextDocument(), p.getPosition());
            if (at == null) return null;
            Module m = at.module;
            XmlDoc doc = m.doc;
            Catalogue cat = Catalogue.get();
            double version = doc.versionNumber();

            Ref r = Symbols.refAt(m, at.offset);
            if (r != null) {
                String md = null;
                if (r.kind() == SymKind.FUNCTION) {
                    String b = Symbols.builtinName(r.expanded());
                    Catalogue.FunctionDef f = b == null ? null : cat.function(b);
                    if (f != null) md = LspUtil.functionDoc(f);
                }
                if (md == null && r.kind() == SymKind.FILE) md = r.file() == null ? null : "`" + r.file() + "`";
                if (md == null) {
                    List<Decl> ds = Symbols.resolve(r, ws.tree(m.uri));
                    if (!ds.isEmpty()) {
                        StringBuilder sb = new StringBuilder();
                        boolean call = r.kind() == SymKind.FUNCTION && !r.isDecl();
                        if (call && r.arity() >= 0 && ds.stream().noneMatch(d -> d.arity() == r.arity())) {
                            sb.append("*No declaration of ").append(r.name()).append(" takes ").append(r.arity())
                                    .append(r.arity() == 1 ? " argument" : " arguments").append("; declared arities: ")
                                    .append(String.join(", ", ds.stream().map(d -> String.valueOf(d.arity())).distinct().toList()))
                                    .append(".*\n\n---\n\n");
                        }
                        for (Decl d : ds) {
                            if (!sb.isEmpty() && !sb.toString().endsWith("---\n\n")) sb.append("\n\n---\n\n");
                            if (r.kind() == SymKind.FUNCTION) {
                                String name = call ? r.name() : d.name();
                                sb.append(LspUtil.functionDeclDoc(d, name));
                            } else {
                                sb.append(LspUtil.declSummary(d));
                            }
                        }
                        md = sb.toString();
                    } else if (r.kind() == SymKind.FUNCTION || r.kind() == SymKind.VARIABLE) {
                        md = "*Not declared in this stylesheet tree.*";
                    }
                }
                if (md != null) return new Hover(new MarkupContent(MarkupKind.MARKDOWN, md), LspUtil.range(doc, r.start(), r.end()));
            }

            // element or attribute names
            for (XmlDoc.Element e : doc.all) {
                if (!e.isXsl()) continue;
                Catalogue.ElementDef def = cat.element(e.localName());
                if (def == null) continue;
                boolean onStart = at.offset >= e.nameStart && at.offset <= e.nameEnd;
                boolean onEnd = false;
                if (!onStart && e.end > 0 && !e.selfClosing) {
                    int close = doc.text.lastIndexOf("</" + e.name, e.end);
                    onEnd = close >= 0 && at.offset >= close + 2 && at.offset <= close + 2 + e.name.length() && close > e.start;
                }
                if (onStart || onEnd) {
                    return new Hover(new MarkupContent(MarkupKind.MARKDOWN, LspUtil.elementDoc(def, version)));
                }
                if (e.startTagEnd < 0 || at.offset < e.start || at.offset > e.startTagEnd) continue;
                for (XmlDoc.Attr a : e.attrs) {
                    if (at.offset >= a.nameStart && at.offset <= a.nameEnd) {
                        Catalogue.AttrDef ad = def.attr(a.name);
                        if (ad == null) continue;
                        String md = "`" + a.name + "` on xsl:" + def.name() + (ad.required() ? " (required)" : "")
                                + "\n\nXSLT " + Catalogue.versionLabel(ad.since())
                                + (ad.values().isEmpty() ? "" : "\n\nValues: " + String.join(" | ", ad.values()))
                                + (Catalogue.XPATH_ATTRS.contains(a.name) ? "\n\nXPath expression or pattern." : "");
                        return new Hover(new MarkupContent(MarkupKind.MARKDOWN, md), LspUtil.range(doc, a.nameStart, a.nameEnd));
                    }
                }
            }
            return null;
        });
    }

    // ------------------------------------------------------------------ navigation

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> definition(DefinitionParams p) {
        return async(() -> {
            At at = at(p.getTextDocument(), p.getPosition());
            if (at == null) return Either.forLeft(List.of());
            Ref r = Symbols.refAt(at.module, at.offset);
            if (r == null) return Either.forLeft(List.of());
            if (r.kind() == SymKind.FILE) {
                if (r.file() == null) return Either.forLeft(List.of());
                return Either.forLeft(List.of(new Location(r.file().toString(), new Range(new Position(0, 0), new Position(0, 0)))));
            }
            List<Location> locs = new ArrayList<>();
            for (Decl d : Symbols.resolve(r, ws.tree(at.module.uri))) locs.add(LspUtil.location(d));
            return Either.forLeft(locs);
        });
    }

    @Override
    public CompletableFuture<List<? extends Location>> references(ReferenceParams p) {
        return async(() -> {
            At at = at(p.getTextDocument(), p.getPosition());
            if (at == null) return List.of();
            Ref r = Symbols.refAt(at.module, at.offset);
            if (r == null || r.kind() == SymKind.FILE) return List.of();
            List<Module> tree = ws.tree(at.module.uri);
            List<Location> out = new ArrayList<>();
            Set<String> seen = new java.util.HashSet<>();
            for (Decl d : Symbols.resolve(r, tree)) {
                for (Ref x : Symbols.references(d, tree)) {
                    if (x.isDecl() && !p.getContext().isIncludeDeclaration()) continue;
                    if (seen.add(x.module().uri + "#" + x.start())) out.add(LspUtil.location(x));
                }
            }
            return out;
        });
    }

    @Override
    public CompletableFuture<List<? extends DocumentHighlight>> documentHighlight(DocumentHighlightParams p) {
        return async(() -> {
            At at = at(p.getTextDocument(), p.getPosition());
            if (at == null) return List.of();
            Ref r = Symbols.refAt(at.module, at.offset);
            if (r == null || r.kind() == SymKind.FILE) return List.of();
            List<Module> tree = ws.tree(at.module.uri);
            List<DocumentHighlight> out = new ArrayList<>();
            for (Decl d : Symbols.resolve(r, tree)) {
                for (Ref x : Symbols.references(d, tree)) {
                    if (!x.module().uri.equals(at.module.uri)) continue;
                    out.add(new DocumentHighlight(LspUtil.range(at.module.doc, x.start(), x.end()),
                            x.isDecl() ? DocumentHighlightKind.Write : DocumentHighlightKind.Read));
                }
            }
            return out;
        });
    }

    @Override
    public CompletableFuture<Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior>> prepareRename(PrepareRenameParams p) {
        return async(() -> {
            At at = at(p.getTextDocument(), p.getPosition());
            if (at == null) return null;
            Ref r = Symbols.refAt(at.module, at.offset);
            if (r == null || !Symbols.RENAMEABLE.contains(r.kind())) return null;
            if (Symbols.resolve(r, ws.tree(at.module.uri)).isEmpty()) return null;
            return Either3.forFirst(LspUtil.range(at.module.doc, r.start(), r.end()));
        });
    }

    @Override
    public CompletableFuture<WorkspaceEdit> rename(RenameParams p) {
        return async(() -> {
            At at = at(p.getTextDocument(), p.getPosition());
            if (at == null) return null;
            Ref r = Symbols.refAt(at.module, at.offset);
            if (r == null || !Symbols.RENAMEABLE.contains(r.kind())) return null;
            List<Module> tree = ws.tree(at.module.uri);
            Map<String, List<TextEdit>> edits = new HashMap<>();
            Set<String> seen = new java.util.HashSet<>();
            String newName = p.getNewName().startsWith("$") ? p.getNewName().substring(1) : p.getNewName();
            for (Decl d : Symbols.resolve(r, tree)) {
                for (Ref x : Symbols.references(d, tree)) {
                    if (!seen.add(x.module().uri + "#" + x.start())) continue;
                    edits.computeIfAbsent(x.module().uri.toString(), k -> new ArrayList<>())
                            .add(new TextEdit(LspUtil.range(x.module().doc, x.start(), x.end()), newName));
                }
                // xsl:with-param names passed to a renamed template parameter
                if (d.kind() == SymKind.VARIABLE && d.element() != null && d.element().isXsl("param")
                        && d.element().parent != null && d.element().parent.isXsl("template")) {
                    renameWithParams(d, tree, newName, edits, seen);
                }
            }
            return new WorkspaceEdit(edits);
        });
    }

    private void renameWithParams(Decl param, List<Module> tree, String newName, Map<String, List<TextEdit>> edits, Set<String> seen) {
        XmlDoc.Element tpl = param.element().parent;
        String tplName = tpl.attrValue("name");
        if (tplName == null) return;
        String tplExp = Symbols.expand(tpl, tplName, false);
        for (Module m : tree) {
            for (XmlDoc.Element e : m.doc.all) {
                if (!e.isXsl("with-param") || e.parent == null || !e.parent.isXsl("call-template")) continue;
                String called = e.parent.attrValue("name");
                if (called == null || !Symbols.expand(e.parent, called, false).equals(tplExp)) continue;
                XmlDoc.Attr a = e.attr("name");
                if (a == null || !Symbols.expand(e, a.value, false).equals(param.expanded())) continue;
                if (!seen.add(m.uri + "#" + a.valueStart)) continue;
                edits.computeIfAbsent(m.uri.toString(), k -> new ArrayList<>())
                        .add(new TextEdit(LspUtil.range(m.doc, a.valueStart, a.valueEnd), newName));
            }
        }
    }

    // ------------------------------------------------------------------ symbols

    @Override
    public CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> documentSymbol(DocumentSymbolParams p) {
        return async(() -> {
            Module m = ws.module(uri(p.getTextDocument().getUri()));
            if (m == null || m.doc.root == null) return List.of();
            List<Either<SymbolInformation, DocumentSymbol>> out = new ArrayList<>();
            for (XmlDoc.Element e : m.doc.root.children) {
                DocumentSymbol s = symbol(m, e);
                if (s != null) out.add(Either.forRight(s));
            }
            return out;
        });
    }

    private DocumentSymbol symbol(Module m, XmlDoc.Element e) {
        if (!e.isXsl()) return null;
        String local = e.localName();
        String name = e.attrValue("name");
        String detail = null;
        SymbolKind kind;
        switch (local) {
            case "template" -> {
                kind = name != null ? SymbolKind.Function : SymbolKind.Method;
                String match = e.attrValue("match");
                if (name == null) name = match == null ? "template" : "match=" + match;
                else if (match != null) detail = "match=" + match;
                String mode = e.attrValue("mode");
                if (mode != null) detail = (detail == null ? "" : detail + " ") + "mode=" + mode;
            }
            case "function" -> {
                kind = SymbolKind.Function;
                detail = "arity " + e.xslChildren("param").size() + (e.attrValue("as") != null ? " as " + e.attrValue("as") : "");
            }
            case "variable" -> kind = SymbolKind.Variable;
            case "param" -> kind = SymbolKind.Property;
            case "key" -> {
                kind = SymbolKind.Key;
                detail = "match=" + e.attrValue("match");
            }
            case "mode" -> {
                kind = SymbolKind.Enum;
                if (name == null) name = "#unnamed";
            }
            case "attribute-set" -> kind = SymbolKind.Struct;
            case "include", "import" -> {
                kind = SymbolKind.File;
                name = local + " " + e.attrValue("href");
            }
            case "output", "character-map", "decimal-format", "accumulator", "use-package" -> {
                kind = SymbolKind.Object;
                name = "xsl:" + local + (name == null ? "" : " " + name);
            }
            default -> {
                return null;
            }
        }
        if (name == null) name = "xsl:" + local;
        int end = e.effectiveEnd(m.text.length());
        DocumentSymbol s = new DocumentSymbol(name, kind, LspUtil.range(m.doc, e.start, end), LspUtil.range(m.doc, e.nameStart, e.nameEnd), detail);
        if (local.equals("template") || local.equals("function")) {
            List<DocumentSymbol> kids = new ArrayList<>();
            for (XmlDoc.Element c : e.children) {
                if (c.isXsl("param") || c.isXsl("variable")) {
                    String n = c.attrValue("name");
                    if (n != null) kids.add(new DocumentSymbol("$" + n, c.isXsl("param") ? SymbolKind.Property : SymbolKind.Variable,
                            LspUtil.range(m.doc, c.start, c.effectiveEnd(m.text.length())), LspUtil.range(m.doc, c.nameStart, c.nameEnd), c.attrValue("as")));
                }
            }
            s.setChildren(kids);
        }
        return s;
    }
}
