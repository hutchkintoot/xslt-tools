package io.github.hutchkintoot.xslt;

import io.github.hutchkintoot.xslt.dap.XsltDebugAdapter;
import io.github.hutchkintoot.xslt.lsp.XsltLanguageServer;
import io.github.hutchkintoot.xslt.run.RunCommand;

import java.util.Arrays;
import java.util.List;

public final class Main {
    /** From the jar manifest (set by Maven); "dev" when run from classes. */
    public static final String VERSION = java.util.Objects.requireNonNullElse(Main.class.getPackage().getImplementationVersion(), "dev");

    public static void main(String[] argv) throws Exception {
        List<String> args = Arrays.asList(argv);
        String cmd = args.isEmpty() ? "help" : args.get(0);
        List<String> rest = args.isEmpty() ? List.of() : args.subList(1, args.size());
        int rc = switch (cmd) {
            case "run" -> RunCommand.run(rest);
            case "scenarios" -> RunCommand.listScenarios(rest);
            case "lsp" -> {
                XsltLanguageServer.launch(System.in, System.out);
                yield -1;
            }
            case "dap" -> {
                XsltDebugAdapter.launch(System.in, System.out);
                yield -1;
            }
            case "version", "--version" -> {
                System.out.println("xslt-tools " + VERSION + " (Saxon-HE " + net.sf.saxon.Version.getProductVersion() + ")");
                yield 0;
            }
            default -> {
                System.err.println("""
                        usage: xslt run <file> [--scenario NAME | --pick] [--no-open]
                               xslt scenarios [dir]
                               xslt lsp        (language server on stdio)
                               xslt dap        (debug adapter on stdio)
                               xslt version""");
                yield cmd.equals("help") ? 0 : 2;
            }
        };
        if (rc >= 0) System.exit(rc);
    }
}
