package xslttools;

import xslttools.dap.XsltDebugAdapter;
import xslttools.lsp.XsltLanguageServer;
import xslttools.run.RunCommand;

import java.util.Arrays;
import java.util.List;

public final class Main {
    public static final String VERSION = "0.1.0";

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
