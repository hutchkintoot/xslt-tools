package io.github.hutchkintoot.xslt.core;

import net.sf.saxon.lib.Feature;
import net.sf.saxon.lib.TraceListener;
import net.sf.saxon.s9api.*;

import javax.xml.transform.Source;
import javax.xml.transform.stream.StreamSource;
import java.io.File;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;

/** Compiles and runs stylesheets with Saxon-HE. */
public final class SaxonRunner {

    /** A compile or run-time problem with its location. Lines and columns are 1-based; 0 means unknown. */
    public record Diag(String systemId, int line, int column, String code, String message, boolean warning) {

        public String path() {
            return displayPath(systemId);
        }

        /** "path:line:col: error CODE: message", the form most editors and terminals turn into links. */
        public String format() {
            StringBuilder sb = new StringBuilder();
            if (systemId != null) {
                sb.append(path());
                if (line > 0) sb.append(':').append(line);
                if (line > 0 && column > 0) sb.append(':').append(column);
                sb.append(": ");
            }
            sb.append(warning ? "warning" : "error");
            if (code != null) sb.append(' ').append(code);
            sb.append(": ").append(message);
            return sb.toString();
        }

        public static Diag of(XmlProcessingError e) {
            Location loc = e.getLocation();
            String sys = loc == null ? null : loc.getSystemId();
            if (sys == null) sys = e.getModuleUri();
            QName code = e.getErrorCode();
            return new Diag(sys, loc == null ? 0 : Math.max(0, loc.getLineNumber()),
                    loc == null ? 0 : Math.max(0, loc.getColumnNumber()),
                    code == null ? null : code.getLocalName(), e.getMessage(), e.isWarning());
        }

        public static Diag of(SaxonApiException e) {
            QName code = e.getErrorCode();
            return new Diag(e.getSystemId(), Math.max(0, e.getLineNumber()), 0,
                    code == null ? null : code.getLocalName(), e.getMessage(), false);
        }
    }

    public static String displayPath(String systemId) {
        if (systemId == null) return "";
        if (systemId.startsWith("file:")) {
            try {
                Path p = Path.of(URI.create(systemId));
                Path cwd = Path.of("").toAbsolutePath();
                return p.startsWith(cwd) ? cwd.relativize(p).toString() : p.toString();
            } catch (RuntimeException ignored) {
            }
        }
        return systemId;
    }

    public final Processor processor;

    public SaxonRunner() {
        this(Catalogs.NONE);
    }

    /** A runner that resolves stylesheet modules, documents and entities through the given XML catalogs. */
    public SaxonRunner(Catalogs catalogs) {
        processor = new Processor(false);
        processor.setConfigurationProperty(Feature.LINE_NUMBERING, true);
        catalogs.applyTo(processor);
    }

    /** A runner with the given catalogs, whose configuration the project's initializers have set up. */
    public SaxonRunner(Catalogs catalogs, Extensions extensions) throws Extensions.ExtensionsException {
        this(catalogs);
        extensions.applyTo(processor);
    }

    /** A runner set up as the request's project says (catalogs and extensions). */
    public static SaxonRunner forRequest(RunRequest r) throws Extensions.ExtensionsException {
        return new SaxonRunner(r.catalogs(), r.extensions());
    }

    /** Compiles a stylesheet. Diagnostics are reported as they come; throws if there were errors. */
    public XsltExecutable compile(Path stylesheet, boolean tracing, Consumer<Diag> onDiag) throws SaxonApiException {
        XsltCompiler c = processor.newXsltCompiler();
        c.setErrorReporter(e -> onDiag.accept(Diag.of(e)));
        if (tracing) {
            c.setCompileWithTracing(true);
            // keep instructions in place so stepping follows the source
            processor.getUnderlyingConfiguration().setConfigurationProperty(Feature.OPTIMIZATION_LEVEL, "0");
        }
        return c.compile(new StreamSource(stylesheet.toFile()));
    }

    /** Hooks a debugger (or anything else) can set before {@link #run}. */
    public static final class Hooks {
        public Consumer<Diag> onDiag = d -> {};
        public Consumer<String> onMessage = m -> {};
        public TraceListener traceListener;
        /** Called with the parsed source document (line-numbered) before the transformation starts. */
        public Consumer<XdmNode> onSource = n -> {};
    }

    /**
     * Runs a compiled stylesheet. The principal result goes to {@code out} when no output file
     * is given; secondary results (xsl:result-document) are written relative to the output file
     * (or the working directory).
     */
    public void run(RunRequest r, XsltExecutable exe, OutputStream out, Hooks hooks) throws SaxonApiException {
        Xslt30Transformer t = exe.load30();
        t.setErrorReporter(e -> hooks.onDiag.accept(Diag.of(e)));
        t.setMessageHandler(m -> {
            Location loc = m.getLocation();
            String where = loc == null || loc.getSystemId() == null ? "" : displayPath(loc.getSystemId()) + ":" + loc.getLineNumber() + ": ";
            hooks.onMessage.accept(where + (m.isTerminate() ? "terminate: " : "message: ") + m.getContent().getStringValue());
        });
        if (hooks.traceListener != null) t.setTraceListener(hooks.traceListener);

        XdmNode sourceDoc = null;
        if (r.source != null) {
            DocumentBuilder b = processor.newDocumentBuilder();
            b.setLineNumbering(true);
            sourceDoc = b.build(r.source.toFile());
            hooks.onSource.accept(sourceDoc);
            t.setGlobalContextItem(sourceDoc);
        }
        t.setStylesheetParameters(params(r));
        if (r.initialMode != null && !r.initialMode.isBlank()) t.setInitialMode(qname(r.initialMode, false));

        Serializer dest;
        if (r.output != null) {
            try {
                Files.createDirectories(r.output.toAbsolutePath().getParent());
            } catch (java.io.IOException e) {
                throw new SaxonApiException("cannot create folder for " + r.output + ": " + e.getMessage());
            }
            dest = processor.newSerializer(r.output.toFile());
            t.setBaseOutputURI(r.output.toUri().toString());
        } else {
            dest = processor.newSerializer(out);
            t.setBaseOutputURI(new File("out").getAbsoluteFile().toURI().toString());
        }

        if (r.initialTemplate != null) {
            t.callTemplate(r.initialTemplate.isBlank() || r.initialTemplate.equals("#default") ? null : qname(r.initialTemplate, true), dest);
        } else if (sourceDoc != null) {
            t.applyTemplates(sourceDoc, dest);
        } else {
            throw new SaxonApiException("no source document and no initial template");
        }
    }

    private java.util.Map<QName, XdmValue> params(RunRequest r) throws SaxonApiException {
        java.util.Map<QName, XdmValue> map = new java.util.LinkedHashMap<>();
        for (var e : r.params.entrySet()) {
            String key = e.getKey();
            if (key.startsWith("?")) {
                XPathCompiler xp = processor.newXPathCompiler();
                map.put(qname(key.substring(1), false), xp.evaluate(e.getValue(), null));
            } else {
                map.put(qname(key, false), new XdmAtomicValue(e.getValue(), ItemType.UNTYPED_ATOMIC));
            }
        }
        return map;
    }

    /** Accepts "local", "Q{uri}local" and "xsl:initial-template". */
    static QName qname(String s, boolean template) {
        s = s.trim();
        if (s.startsWith("Q{")) return QName.fromEQName(s);
        if (s.equals("xsl:initial-template")) return new QName(XmlDoc.XSL_NS, "initial-template");
        return new QName(s);
    }

    public static Source source(Path p) {
        return new StreamSource(p.toFile());
    }
}
