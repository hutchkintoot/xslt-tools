package io.github.hutchkintoot.xslt.dap;

import net.sf.saxon.ma.arrays.ArrayItem;
import net.sf.saxon.ma.map.KeyValuePair;
import net.sf.saxon.ma.map.MapItem;
import net.sf.saxon.om.AxisInfo;
import net.sf.saxon.om.FunctionItem;
import net.sf.saxon.om.GroundedValue;
import net.sf.saxon.om.Item;
import net.sf.saxon.om.NodeInfo;
import net.sf.saxon.om.Sequence;
import net.sf.saxon.om.SequenceIterator;
import net.sf.saxon.type.Type;
import net.sf.saxon.value.AtomicValue;
import org.eclipse.lsp4j.debug.Variable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** Renders XDM values for the debugger's Variables view, with lazy expansion of children. */
final class Values {

    static final int MAX_CHILDREN = 500;

    private Values() {}

    interface Registry {
        /** Registers expandable children and returns their reference id (0 if none). */
        int register(java.util.function.Supplier<List<Variable>> children);

        /** Whether the node's line number is a line of the file its system id names (see {@link #node}). */
        boolean inFile(NodeInfo n);
    }

    static GroundedValue ground(Sequence s) {
        try {
            return s == null ? null : s.materialize();
        } catch (Throwable e) {
            return null;
        }
    }

    static Variable variable(String name, Sequence value, Registry reg) {
        Variable v = new Variable();
        v.setName(name);
        GroundedValue g = ground(value);
        if (g == null) {
            v.setValue(value == null ? "(not yet evaluated)" : "(cannot be shown)");
            return v;
        }
        int n = g.getLength();
        if (n == 1) {
            Item it = g.head();
            v.setValue(item(it, reg));
            v.setType(type(it));
            v.setVariablesReference(childrenRef(it, reg));
        } else {
            v.setValue(n == 0 ? "()" : "(" + n + " items) " + preview(g, reg));
            v.setType(n == 0 ? "empty-sequence()" : "sequence");
            if (n > 0) v.setVariablesReference(reg.register(() -> sequenceChildren(g, reg)));
        }
        return v;
    }

    static List<Variable> sequenceChildren(GroundedValue g, Registry reg) {
        List<Variable> out = new ArrayList<>();
        int n = Math.min(g.getLength(), MAX_CHILDREN);
        for (int i = 0; i < n; i++) out.add(variable("[" + (i + 1) + "]", g.itemAt(i), reg));
        if (g.getLength() > n) out.add(text("…", (g.getLength() - n) + " more"));
        return out;
    }

    static Variable text(String name, String value) {
        Variable v = new Variable();
        v.setName(name);
        v.setValue(value);
        return v;
    }

    private static String preview(GroundedValue g, Registry reg) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(3, g.getLength()); i++) {
            if (i > 0) sb.append(", ");
            sb.append(item(g.itemAt(i), reg));
        }
        if (g.getLength() > 3) sb.append(", …");
        return shorten(sb.toString(), 200);
    }

    static String type(Item it) {
        if (it instanceof NodeInfo n) {
            return switch (n.getNodeKind()) {
                case Type.DOCUMENT -> "document-node()";
                case Type.ELEMENT -> "element()";
                case Type.ATTRIBUTE -> "attribute()";
                case Type.TEXT -> "text()";
                case Type.COMMENT -> "comment()";
                case Type.PROCESSING_INSTRUCTION -> "processing-instruction()";
                case Type.NAMESPACE -> "namespace-node()";
                default -> "node()";
            };
        }
        if (it instanceof AtomicValue a) return a.getItemType().toString();
        if (it instanceof MapItem) return "map(*)";
        if (it instanceof ArrayItem) return "array(*)";
        if (it instanceof FunctionItem) return "function(*)";
        return "item()";
    }

    static String item(Item it, Registry reg) {
        if (it instanceof NodeInfo n) return node(n, reg.inFile(n));
        if (it instanceof AtomicValue a) {
            String s = a.getStringValue();
            return a instanceof net.sf.saxon.value.StringValue ? "\"" + shorten(s, 300) + "\"" : shorten(s, 300);
        }
        if (it instanceof MapItem m) return "map{" + m.size() + " entries}";
        if (it instanceof ArrayItem a) return "array[" + a.arrayLength() + "]";
        if (it instanceof FunctionItem f) {
            return (f.getFunctionName() == null ? "function" : f.getFunctionName().getDisplayName()) + "#" + f.getArity();
        }
        return shorten(String.valueOf(it), 300);
    }

    /**
     * A one-line summary of the node. {@code inFile}: whether its line number is a line of a file, so worth showing;
     * the nodes of a tree the stylesheet built carry the lines of the instructions that wrote them.
     */
    static String node(NodeInfo n, boolean inFile) {
        return switch (n.getNodeKind()) {
            case Type.DOCUMENT -> "document(" + (n.getSystemId() == null ? "" : fileName(n.getSystemId())) + ")";
            case Type.ELEMENT -> {
                StringBuilder sb = new StringBuilder("<").append(n.getDisplayName());
                int count = 0;
                for (NodeInfo a : attributes(n)) {
                    if (count++ == 4) {
                        sb.append(" …");
                        break;
                    }
                    sb.append(' ').append(a.getDisplayName()).append("=\"").append(shorten(a.getStringValue(), 40)).append('"');
                }
                sb.append(n.hasChildNodes() ? ">" : "/>");
                if (inFile && n.getLineNumber() > 0) sb.append("  @").append(n.getLineNumber());
                yield sb.toString();
            }
            case Type.ATTRIBUTE -> "@" + n.getDisplayName() + "=\"" + shorten(n.getStringValue(), 200) + "\"";
            case Type.TEXT -> "text \"" + shorten(n.getStringValue().replace("\n", "⏎"), 200) + "\"";
            case Type.COMMENT -> "<!--" + shorten(n.getStringValue(), 100) + "-->";
            case Type.PROCESSING_INSTRUCTION -> "<?" + n.getDisplayName() + " " + shorten(n.getStringValue(), 100) + "?>";
            case Type.NAMESPACE -> "xmlns:" + n.getLocalPart() + "=\"" + n.getStringValue() + "\"";
            default -> n.getStringValue();
        };
    }

    private static List<NodeInfo> attributes(NodeInfo n) {
        List<NodeInfo> out = new ArrayList<>();
        try {
            SequenceIterator it = n.iterateAxis(AxisInfo.ATTRIBUTE);
            for (Item a; (a = it.next()) != null; ) out.add((NodeInfo) a);
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static int childrenRef(Item it, Registry reg) {
        if (it instanceof NodeInfo n) {
            if (n.getNodeKind() == Type.ELEMENT || n.getNodeKind() == Type.DOCUMENT) {
                return reg.register(() -> nodeChildren(n, reg));
            }
            return 0;
        }
        if (it instanceof MapItem m) {
            return reg.register(() -> {
                List<Variable> out = new ArrayList<>();
                for (KeyValuePair kv : m.keyValuePairs()) {
                    out.add(variable(item(kv.key, reg), kv.value, reg));
                    if (out.size() >= MAX_CHILDREN) break;
                }
                return out;
            });
        }
        if (it instanceof ArrayItem a) {
            return reg.register(() -> {
                List<Variable> out = new ArrayList<>();
                for (int i = 0; i < Math.min(a.arrayLength(), MAX_CHILDREN); i++) out.add(variable("[" + (i + 1) + "]", a.get(i), reg));
                return out;
            });
        }
        return 0;
    }

    static List<Variable> nodeChildren(NodeInfo n, Registry reg) {
        List<Variable> out = new ArrayList<>();
        for (NodeInfo a : attributes(n)) out.add(text("@" + a.getDisplayName(), "\"" + shorten(a.getStringValue(), 500) + "\""));
        try {
            SequenceIterator it = n.iterateAxis(AxisInfo.CHILD);
            int i = 0;
            for (Item c; (c = it.next()) != null && out.size() < MAX_CHILDREN; ) {
                NodeInfo cn = (NodeInfo) c;
                if (cn.getNodeKind() == Type.TEXT && cn.getStringValue().isBlank()) continue;
                i++;
                out.add(variable(cn.getNodeKind() == Type.ELEMENT ? cn.getDisplayName() : "[" + i + "]", cn, reg));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    static String shorten(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    static String fileName(String systemId) {
        int i = systemId.lastIndexOf('/');
        return i < 0 ? systemId : systemId.substring(i + 1);
    }

    static <T> T safe(java.util.concurrent.Callable<T> c, Function<Throwable, T> onError) {
        try {
            return c.call();
        } catch (Throwable t) {
            return onError.apply(t);
        }
    }
}
