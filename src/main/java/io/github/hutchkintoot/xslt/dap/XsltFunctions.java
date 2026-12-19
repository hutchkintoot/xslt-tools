package io.github.hutchkintoot.xslt.dap;

import net.sf.saxon.Configuration;
import net.sf.saxon.Controller;
import net.sf.saxon.expr.PackageData;
import net.sf.saxon.expr.XPathContext;
import net.sf.saxon.expr.sort.GlobalOrderComparer;
import net.sf.saxon.expr.sort.GroupIterator;
import net.sf.saxon.functions.DocumentFn;
import net.sf.saxon.functions.FunctionLibrary;
import net.sf.saxon.functions.FunctionLibraryList;
import net.sf.saxon.functions.IntegratedFunctionLibrary;
import net.sf.saxon.lib.ExtensionFunctionCall;
import net.sf.saxon.lib.ExtensionFunctionDefinition;
import net.sf.saxon.om.*;
import net.sf.saxon.regex.RegexIterator;
import net.sf.saxon.str.UnicodeString;
import net.sf.saxon.trans.KeyDefinitionSet;
import net.sf.saxon.trans.KeyManager;
import net.sf.saxon.trans.SymbolicName;
import net.sf.saxon.trans.XPathException;
import net.sf.saxon.tree.iter.AtomicIterator;
import net.sf.saxon.tree.util.Navigator;
import net.sf.saxon.type.Type;
import net.sf.saxon.value.AtomicValue;
import net.sf.saxon.value.BooleanValue;
import net.sf.saxon.value.EmptySequence;
import net.sf.saxon.value.Int64Value;
import net.sf.saxon.value.SequenceExtent;
import net.sf.saxon.value.SequenceType;
import net.sf.saxon.value.StringValue;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * XSLT's own functions for XPath evaluated in the debugger. A plain XPath compiler knows only the XPath
 * function library; these functions read the state of the suspended frame instead of the evaluation's
 * fresh dynamic context, which has no current group, regex match or keys.
 */
final class XsltFunctions {

    private static final NamespaceUri FN = NamespaceUri.FN;

    private final XPathContext ctx;
    private final Item current;
    private final String baseUri;
    private final Map<String, String> namespaces;
    /** Every function the evaluation can call, for function-available(). */
    private FunctionLibraryList all;

    /**
     * @param ctx        the frame's dynamic context, or null when there is none
     * @param current    the frame's context item, which is what current() returns
     * @param baseUri    the systemId of the stylesheet module the frame is in
     * @param namespaces the module's namespace declarations, for key names
     */
    private XsltFunctions(XPathContext ctx, Item current, String baseUri, Map<String, String> namespaces) {
        this.ctx = ctx;
        this.current = current;
        this.baseUri = baseUri;
        this.namespaces = namespaces;
    }

    /**
     * The function library for one evaluation: these functions first, then {@code standard} (the XPath
     * compiler's own), then Saxon's XSLT function set for the ones that need only the static context
     * (system-property(), element-available(), …).
     */
    static FunctionLibraryList library(XPathContext ctx, Item current, String baseUri, Map<String, String> namespaces,
                                       FunctionLibrary standard, Configuration config) {
        XsltFunctions x = new XsltFunctions(ctx, current, baseUri, namespaces);
        IntegratedFunctionLibrary lib = new IntegratedFunctionLibrary();
        lib.registerFunction(x.def("current", 0, 0, a -> x.current == null ? EmptySequence.getInstance() : x.current));
        lib.registerFunction(x.def("current-group", 0, 0, a -> x.group(x.groupIterator(false), false)));
        lib.registerFunction(x.def("current-grouping-key", 0, 0, a -> x.group(x.groupIterator(false), true)));
        lib.registerFunction(x.def("current-merge-group", 0, 0, a -> x.group(x.groupIterator(true), false)));
        lib.registerFunction(x.def("current-merge-key", 0, 0, a -> x.group(x.groupIterator(true), true)));
        lib.registerFunction(x.def("regex-group", 1, 1, x::regexGroup));
        lib.registerFunction(x.def("key", 2, 3, x::key));
        lib.registerFunction(x.def("document", 1, 2, x::document));
        // Saxon's own function-available() asks the running executable, which here is the XPath
        // evaluator's, not this library, unless the optimizer folded it at compile time
        lib.registerFunction(x.def("function-available", 1, 2, x::functionAvailable));
        FunctionLibraryList all = new FunctionLibraryList();
        all.addFunctionLibrary(lib);
        all.addFunctionLibrary(standard);
        all.addFunctionLibrary(config.getXSLTFunctionSet(30));
        x.all = all;
        return all;
    }

    @FunctionalInterface
    private interface Body {
        Sequence call(Sequence[] args) throws XPathException;
    }

    private ExtensionFunctionDefinition def(String name, int min, int max, Body body) {
        SequenceType[] argTypes = new SequenceType[max];
        java.util.Arrays.fill(argTypes, SequenceType.ANY_SEQUENCE);
        return new ExtensionFunctionDefinition() {
            @Override public StructuredQName getFunctionQName() { return new StructuredQName("", FN, name); }
            @Override public int getMinimumNumberOfArguments() { return min; }
            @Override public int getMaximumNumberOfArguments() { return max; }
            @Override public SequenceType[] getArgumentTypes() { return argTypes; }
            @Override public SequenceType getResultType(SequenceType[] suppliedArgumentTypes) { return SequenceType.ANY_SEQUENCE; }
            // the result depends on the frame, not the compiled expression: never pre-evaluate it
            @Override public boolean hasSideEffects() { return true; }
            @Override
            public ExtensionFunctionCall makeCallExpression() {
                return new ExtensionFunctionCall() {
                    @Override
                    public Sequence call(XPathContext context, Sequence[] arguments) throws XPathException {
                        return body.call(arguments);
                    }
                };
            }
        };
    }

    private GroupIterator groupIterator(boolean merge) {
        if (ctx == null) return null;
        try {
            return merge ? ctx.getCurrentMergeGroupIterator() : ctx.getCurrentGroupIterator();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Sequence group(GroupIterator gi, boolean key) throws XPathException {
        if (gi == null) {
            // XSLT 3.0: current-group() is empty outside a group; current-grouping-key() is an error
            if (!key) return EmptySequence.getInstance();
            throw new XPathException("There is no current grouping key", "XTDE1071");
        }
        return key ? gi.getCurrentGroupingKey() : gi.currentGroup();
    }

    private Sequence regexGroup(Sequence[] a) throws XPathException {
        Item n = a[0].head();
        if (!(n instanceof AtomicValue av) || a[0].materialize().getLength() != 1) {
            throw new XPathException("regex-group() expects one integer", "XPTY0004");
        }
        long g = av instanceof Int64Value iv ? iv.longValue() : (long) Double.parseDouble(av.getStringValue());
        RegexIterator ri = ctx == null ? null : ctx.getCurrentRegexIterator();
        if (ri == null || !ri.isMatching() || g < 0 || g > ri.getNumberOfGroups()) return StringValue.EMPTY_STRING;
        UnicodeString s = ri.getRegexGroup((int) g);
        return s == null ? StringValue.EMPTY_STRING : new StringValue(s);
    }

    private Controller controller() throws XPathException {
        Controller c = ctx == null ? null : ctx.getController();
        if (c == null) throw new XPathException("No transformation is running", "XPDY0002");
        return c;
    }

    private Sequence key(Sequence[] a) throws XPathException {
        Controller c = controller();
        StructuredQName name = keyName(a[0].head() == null ? "" : a[0].head().getStringValue());
        KeyManager km = c.getExecutable().getTopLevelPackage().getKeyManager();
        KeyDefinitionSet set = km == null ? null : km.getKeyDefinitionSet(name);
        if (set == null) throw new XPathException("No key named " + name.getDisplayName() + " is declared", "XTDE1260");

        Item topItem = a.length > 2 ? a[2].head() : current;
        if (!(topItem instanceof NodeInfo top)) {
            throw new XPathException("key() needs a node: the context item is not one", a.length > 2 ? "XPTY0004" : "XTDE1270");
        }
        if (top.getRoot().getNodeKind() != Type.DOCUMENT) {
            throw new XPathException("The node's root is not a document node", "XTDE1270");
        }
        TreeSet<NodeInfo> found = new TreeSet<>(GlobalOrderComparer.getInstance()::compare);
        SequenceIterator values = a[1].iterate();
        for (Item v; (v = values.next()) != null; ) {
            AtomicIterator atoms = v.atomize().iterate();
            for (AtomicValue av; (av = atoms.next()) != null; ) {
                SequenceIterator hits = km.selectByKey(set, top.getTreeInfo(), av, ctx);
                for (Item h; (h = hits.next()) != null; ) {
                    NodeInfo n = (NodeInfo) h;
                    if (a.length < 3 || Navigator.isAncestorOrSelf(top, n)) found.add(n);
                }
            }
        }
        return SequenceExtent.makeSequenceExtent(new ArrayList<>(found));
    }

    private Sequence functionAvailable(Sequence[] a) throws XPathException {
        Item n = a[0].head();
        if (n == null) throw new XPathException("function-available() expects a function name", "XPTY0004");
        int arity = -1;
        if (a.length > 1) {
            Item ar = a[1].head();
            if (!(ar instanceof AtomicValue av)) throw new XPathException("function-available() expects an integer arity", "XPTY0004");
            arity = (int) Double.parseDouble(av.getStringValue());
        }
        StructuredQName name = qname(n.getStringValue(), NamespaceUri.FN);
        return BooleanValue.get(all.isAvailable(new SymbolicName.F(name, arity), 31));
    }

    private StructuredQName keyName(String lexical) throws XPathException {
        return qname(lexical, NamespaceUri.NULL);
    }

    /** Resolves a lexical QName or EQName with the stylesheet module's namespaces. */
    private StructuredQName qname(String lexical, NamespaceUri defaultNs) throws XPathException {
        String s = lexical.trim();
        if (s.startsWith("Q{")) return StructuredQName.fromEQName(s);
        int colon = s.indexOf(':');
        if (colon < 0) return new StructuredQName("", defaultNs, s);
        String prefix = s.substring(0, colon);
        String uri = namespaces.get(prefix);
        if (uri == null) throw new XPathException("Namespace prefix " + prefix + " is not declared in the stylesheet", "XTDE1400");
        return new StructuredQName(prefix, NamespaceUri.of(uri), s.substring(colon + 1));
    }

    private Sequence document(Sequence[] a) throws XPathException {
        Controller c = controller();
        PackageData pkg = c.getExecutable().getTopLevelPackage();
        String fixedBase = null;
        if (a.length > 1) {
            Item b = a[1].head();
            if (!(b instanceof NodeInfo bn)) throw new XPathException("The second argument of document() must be a node", "XPTY0004");
            fixedBase = bn.getBaseURI();
        }
        List<NodeInfo> docs = new ArrayList<>();
        SequenceIterator it = a[0].iterate();
        for (Item i; (i = it.next()) != null; ) {
            if (i instanceof NodeInfo n) {
                // a node supplies URIs, resolved against its own base URI
                AtomicIterator atoms = n.atomize().iterate();
                for (AtomicValue av; (av = atoms.next()) != null; ) {
                    add(docs, av.getStringValue(), fixedBase != null ? fixedBase : n.getBaseURI(), pkg);
                }
            } else {
                add(docs, i.getStringValue(), fixedBase != null ? fixedBase : baseUri, pkg);
            }
        }
        TreeSet<NodeInfo> unique = new TreeSet<>(GlobalOrderComparer.getInstance()::compare);
        unique.addAll(docs);
        return SequenceExtent.makeSequenceExtent(new ArrayList<>(unique));
    }

    private void add(List<NodeInfo> docs, String href, String base, PackageData pkg) throws XPathException {
        if (base == null) base = baseUri;
        try {
            if (base != null) URI.create(base); // fail early with a clear message for a broken base URI
        } catch (IllegalArgumentException e) {
            throw new XPathException("Invalid base URI " + base, "FODC0002");
        }
        NodeInfo d = DocumentFn.makeDoc(href, base, pkg, null, ctx, null, false);
        if (d != null) docs.add(d);
    }
}
