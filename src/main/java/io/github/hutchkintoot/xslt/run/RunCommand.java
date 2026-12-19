package io.github.hutchkintoot.xslt.run;

import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.XsltExecutable;
import io.github.hutchkintoot.xslt.core.Extensions;
import io.github.hutchkintoot.xslt.core.RunRequest;
import io.github.hutchkintoot.xslt.core.SaxonRunner;
import io.github.hutchkintoot.xslt.core.Scenarios;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@code xslt run <file> [--scenario NAME] [--pick] [--no-open]} and {@code xslt scenarios <file>}.
 * Exit codes: 0 ok, 1 transformation or compile error, 2 usage or configuration problem.
 */
public final class RunCommand {

    public static int run(List<String> args) throws IOException {
        String file = null, scenario = null;
        boolean pick = false, open = true;
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            switch (a) {
                case "--scenario", "-s" -> scenario = i + 1 < args.size() ? args.get(++i) : null;
                case "--pick" -> pick = true;
                case "--open" -> open = true;
                case "--no-open" -> open = false;
                default -> {
                    if (a.startsWith("-")) return usage("unknown option " + a);
                    file = a;
                }
            }
        }
        if (file == null) return usage("no file given");
        Path path = Path.of(file).toAbsolutePath().normalize();
        if (!Files.isRegularFile(path)) return usage("no such file: " + path);

        Scenarios scenarios;
        try {
            scenarios = Scenarios.find(path);
        } catch (IOException e) {
            System.err.println("error: " + e.getMessage());
            return 2;
        }
        if (pick) {
            scenario = pickScenario(scenarios, path);
            if (scenario == null) return 2;
        }
        RunRequest req;
        try {
            req = RunRequest.resolve(path, scenario, scenarios);
        } catch (RunRequest.Unresolvable e) {
            System.err.println("error: " + e.getMessage());
            return 2;
        }
        int rc = execute(req, System.out, System.err);
        if (rc == 0 && open && req.output != null) openInEditor(req.output);
        return rc;
    }

    public static int execute(RunRequest req, PrintStream out, PrintStream err) {
        SaxonRunner runner;
        try {
            runner = SaxonRunner.forRequest(req);
        } catch (Extensions.ExtensionsException e) {
            err.println("error: " + e.getMessage());
            return 2;
        }
        SaxonRunner.Hooks hooks = new SaxonRunner.Hooks();
        boolean[] reported = {false};
        hooks.onDiag = d -> {
            err.println(d.format());
            if (!d.warning()) reported[0] = true;
        };
        hooks.onMessage = err::println;
        err.println("» " + describe(req));
        long t0 = System.nanoTime();
        XsltExecutable exe;
        try {
            exe = runner.compile(req.stylesheet, false, hooks.onDiag);
        } catch (SaxonApiException e) {
            if (!reported[0]) err.println(SaxonRunner.Diag.of(e).format());
            err.println("✗ compilation failed");
            return 1;
        }
        reported[0] = false;
        try {
            runner.run(req, exe, out, hooks);
            out.flush();
        } catch (SaxonApiException e) {
            out.flush();
            err.println();
            if (!reported[0]) err.println(SaxonRunner.Diag.of(e).format());
            err.println("✗ transformation failed");
            return 1;
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        if (req.output != null) err.println("✓ wrote " + SaxonRunner.displayPath(req.output.toUri().toString()) + " (" + ms + " ms)");
        else err.println("\n✓ done (" + ms + " ms)");
        return 0;
    }

    static String describe(RunRequest r) {
        StringBuilder sb = new StringBuilder(SaxonRunner.displayPath(r.stylesheet.toUri().toString()));
        if (r.source != null) sb.append(" on ").append(SaxonRunner.displayPath(r.source.toUri().toString()));
        if (r.initialTemplate != null) sb.append(" from template ").append(r.initialTemplate.equals("#default") ? "xsl:initial-template" : r.initialTemplate);
        if (r.initialMode != null) sb.append(" in mode ").append(r.initialMode);
        if (!r.params.isEmpty()) sb.append(" with ").append(r.params);
        return sb.toString();
    }

    private static String pickScenario(Scenarios scenarios, Path file) throws IOException {
        if (scenarios.list.isEmpty()) {
            System.err.println("error: no scenarios; create " + scenarios.file);
            return null;
        }
        List<Scenarios.Scenario> ordered = new ArrayList<>(scenarios.forFile(file));
        for (Scenarios.Scenario s : scenarios.list) if (!ordered.contains(s)) ordered.add(s);
        for (int i = 0; i < ordered.size(); i++) {
            Scenarios.Scenario s = ordered.get(i);
            System.err.printf("%3d) %s  (%s)%n", i + 1, s.name, describe(RunRequest.of(s)));
        }
        System.err.print("Scenario [1]: ");
        System.err.flush();
        String line = new BufferedReader(new InputStreamReader(System.in)).readLine();
        int n = 1;
        if (line != null && !line.isBlank()) {
            try {
                n = Integer.parseInt(line.trim());
            } catch (NumberFormatException e) {
                for (Scenarios.Scenario s : ordered) if (s.name.equals(line.trim())) return s.name;
                System.err.println("error: no such scenario");
                return null;
            }
        }
        if (n < 1 || n > ordered.size()) {
            System.err.println("error: no such scenario");
            return null;
        }
        return ordered.get(n - 1).name;
    }

    public static int listScenarios(List<String> args) throws IOException {
        Path start = Path.of(args.isEmpty() ? "." : args.get(0)).toAbsolutePath();
        Scenarios s = Scenarios.find(start);
        for (Scenarios.Scenario sc : s.list) System.out.println(sc.name + "\t" + describe(RunRequest.of(sc)));
        return 0;
    }

    /**
     * Opens the output file. {@code XSLT_EDITOR} (a command; the file is appended) wins; otherwise
     * the editor whose terminal we run in, recognised by the environment it sets. In a plain
     * terminal nothing is opened.
     */
    private static void openInEditor(Path p) {
        Map<String, String> env = System.getenv();
        String file = p.toString();
        String custom = env.getOrDefault("XSLT_EDITOR", "").strip();
        if (!custom.isEmpty()) {
            List<String> cmd = new ArrayList<>(List.of(custom.split("\\s+")));
            cmd.add(file);
            // May be a terminal editor: wait for as long as it runs.
            if (!launch(cmd, 0)) System.err.println("could not open " + p + " with XSLT_EDITOR=" + custom);
            return;
        }
        for (List<String> cmd : hostEditorCommands(env, file)) {
            if (launch(cmd, 15)) return;
        }
    }

    /** Commands that open a file in the editor hosting this terminal, most specific first. */
    static List<List<String>> hostEditorCommands(Map<String, String> env, String file) {
        String term = env.getOrDefault("TERM_PROGRAM", "");
        List<List<String>> cmds = new ArrayList<>();
        if (env.containsKey("ZED_TERM") || term.equalsIgnoreCase("zed")) {
            cmds.add(List.of("zed", file));
            cmds.add(List.of("zeditor", file));
        }
        if (term.equals("vscode")) cmds.add(List.of("code", "--reuse-window", file));
        if (env.containsKey("NVIM")) cmds.add(List.of("nvim", "--server", env.get("NVIM"), "--remote", file));
        if (env.containsKey("INSIDE_EMACS")) cmds.add(List.of("emacsclient", "--no-wait", file));
        return cmds;
    }

    /**
     * Runs an editor command and waits for it ({@code timeoutSeconds} 0: no limit). Editor CLIs
     * hand the file to the running editor and return; if we exited first, the task terminal
     * would close and SIGHUP would kill them on the way. Returns false if it could not start.
     */
    private static boolean launch(List<String> cmd, int timeoutSeconds) {
        Process proc;
        try {
            proc = new ProcessBuilder(cmd).inheritIO().start();
        } catch (IOException e) {
            return false;
        }
        try {
            if (timeoutSeconds == 0) proc.waitFor();
            else if (!proc.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS))
                System.err.println(cmd.get(0) + " still running; leaving it");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return true;
    }

    private static int usage(String msg) {
        System.err.println("error: " + msg);
        System.err.println("usage: xslt run <file> [--scenario NAME | --pick] [--no-open]");
        return 2;
    }
}
