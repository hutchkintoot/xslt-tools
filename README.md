# xslt-tools

XSLT 1.0, 2.0 and 3.0 tooling built on [Saxon-HE](https://www.saxonica.com/), for any editor:

- **`xslt run`**: runs transformations from the command line or an editor task, with Oxygen-style transformation scenarios.
- **`xslt lsp`**: a language server (LSP) with Saxon diagnostics, completion, hover, navigation and rename.
- **`xslt dap`**: a debug adapter (DAP) with breakpoints in the stylesheet and in the source XML, stepping, variables and XPath evaluation.

It is one jar that needs Java 21 or newer. Editor integrations:
- **Zed**: [zed-xslt](https://github.com/hutchkintoot/zed-xslt) downloads the jar for you.
- **Other editors**: see [Editor setup](#editor-setup).

## Install

Download `xslt-tools-VERSION-all.jar` and `xslt` from the [latest release](https://github.com/hutchkintoot/xslt-tools/releases/latest). Then:

```sh
install -D xslt-tools-*-all.jar ~/.local/share/xslt-tools/xslt-tools.jar
install -D -m 755 xslt ~/.local/bin/xslt
xslt version
```

The `xslt` launcher picks the jar like this:
1. `$XSLT_TOOLS_JAR`, if set.
2. A jar next to the launcher.
3. Otherwise the most recently installed of `~/.local/share/xslt-tools/xslt-tools.jar` and the jar the [Zed extension](https://github.com/hutchkintoot/zed-xslt) downloaded. So with the Zed extension, the launcher is all you need to install, and it follows the extension's updates.

`JAVA` picks the java binary, and `XSLT_JVM_OPTS` replaces the default JVM options (`-Xss8m -XX:+UseSerialGC`).

From source: `make install` (needs Maven) builds the jar and installs both files in those places.

As a library from Maven Central:

```xml
<dependency>
  <groupId>io.github.hutchkintoot</groupId>
  <artifactId>xslt-tools</artifactId>
  <version>0.1.1</version>
</dependency>
```

The main artifact is a plain jar with Saxon-HE and LSP4J as ordinary dependencies. The `all` classifier is the self-contained runnable jar.

## Running transformations

Scenarios, like Oxygen's transformation scenarios, live in `.xslt/scenarios.json` in the project. `.zed/xslt.json` is also read; in a folder with both, `.xslt/scenarios.json` wins. The file is JSON with `//` comments allowed, and paths are relative to the folder holding `.xslt/` (or `.zed/`). Schema: [`schemas/scenarios.schema.json`](schemas/scenarios.schema.json).

```jsonc
{
  "scenarios": [
    {
      "name": "books",
      "stylesheet": "xsl/books.xsl",
      "source": "data/books.xml",
      "output": "out/books.html",          // omit to print the result in the terminal
      "params": { "lang": "en", "?limit": "10 * 2" },   // "?name": an XPath expression
      "initialTemplate": "xsl:initial-template",           // instead of a source document
      "initialMode": "toc"
    }
  ]
}
```

```
xslt run FILE [--scenario NAME | --pick] [--no-open]
xslt scenarios [DIR]
```

`xslt run FILE` picks what to do like this:

1. The first scenario that uses FILE as its stylesheet or source, or the scenario named with `--scenario`. `--pick` asks which one to use.
2. A stylesheet without a scenario starts at its `xsl:initial-template` (3.0) or a template named `main`.
3. An XML document without a scenario uses its `<?xml-stylesheet href="…"?>`.

Errors and `xsl:message` output appear as `file:line:col: …`, which most editors and terminals turn into links. Exit codes: 0 for success, 1 for a compile or run-time error, 2 for a usage or configuration problem.

**Opening the output.** When the run writes a file, it opens in the editor whose terminal it runs in:
- **Zed:** `zed`, then `zeditor`.
- **VS Code:** `code`.
- **Neovim:** `nvim --remote` to the parent Neovim.
- **Emacs:** `emacsclient`.

In a plain terminal nothing opens. `XSLT_EDITOR` overrides this with a command of your own, arguments allowed; the file is appended. `xslt` waits for that command to exit, so a terminal editor such as `XSLT_EDITOR=hx` works too. `--no-open` skips opening.

**XML catalogs.** List the project's catalogs (OASIS XML Catalogs) at the top of the scenario file:

```jsonc
{
  "catalogs": ["catalogs/catalog.xml", "~/xml/catalogs/tei.xml"],
  "scenarios": [ … ]
}
```

Running, debugging and the language server all use them: `xsl:include` and `xsl:import`, `doc()` and `document()`, and the DTDs and external entities of source documents resolve through them. Without a `catalogs` list, the catalogs in `XML_CATALOG_FILES` are used (separated by `;` or spaces).

**Extension functions.** Saxon-HE can call extension functions written in Java (integrated extension functions). Register them with a Saxon initializer, a class implementing `net.sf.saxon.lib.Initializer` with a public no-argument constructor (the same as Saxon's `-init:` option), and name it and its classes at the top of the scenario file:

```jsonc
{
  "classpath": ["lib/my-functions.jar", "build/classes"],
  "initializer": "com.example.MyInitializer",
  "scenarios": [ … ]
}
```

```java
public class MyInitializer implements net.sf.saxon.lib.Initializer {
    public void initialize(net.sf.saxon.Configuration config) {
        config.registerExtensionFunction(new MyFunction()); // an ExtensionFunctionDefinition
    }
}
```

`classpath` is a list of jars and class folders, relative to the project; `initializer` is a class name or a list of them. Running and debugging use them. Saxon always comes from xslt-tools, so a copy of Saxon in your jars is not used; compile against Saxon-HE 12. A missing class, a class that is not an initializer, or an initializer that fails stops the run with a message saying so. The language server uses them only when you allow it (see `loadExtensions` [below](#language-server)).

Saxon-HE runs all three versions: `version="1.0"` stylesheets in backwards-compatible mode, 2.0 and 3.0 natively (with XPath 3.1). Schema-aware processing (`xsl:import-schema`), streaming and other Saxon-PE/EE features are not available.

## Language server

`xslt lsp` speaks LSP over stdio.

- **Diagnostics** from Saxon as you type, unsaved buffers included. A module that is only `xsl:include`d or `xsl:import`ed is compiled through the stylesheet that includes it, so its references to the including stylesheet's variables are not errors.
- **Version warnings**: an instruction, attribute or function newer than the stylesheet's `version` (say `xsl:for-each-group` or `upper-case()` in a `version="1.0"` stylesheet) is flagged. Saxon itself runs such a stylesheet in backwards-compatible mode, but an XSLT 1.0 processor (a browser, libxslt) would not.
- **Completion** for:
  - `xsl:` elements allowed where you are, for the stylesheet's version, with required attributes filled in.
  - Attribute names and values (`method`, `mode`, `as` types…).
  - XPath in `select`, `test`, `match`, `{…}` value templates and text value templates: functions for the version, `$` variables in scope, stylesheet functions, axes.
  - Template names in `call-template`, parameter names in `with-param`, key names in `key('…')`, files in `href`.

  Completion items are snippets when the client supports them, and plain text otherwise.
- **Hover** docs for instructions, attributes and functions; for your own variables, functions and templates, their declaration.
- **Go to definition, references, highlight and rename** across the whole include/import tree. They work for:
  - variables and parameters, scoped correctly, including `for`/`let` range variables;
  - functions, named templates, modes, keys and attribute sets.

  The `href`s in `xsl:include`/`xsl:import`, and literal `doc('…')` URIs, open the file. Include and import `href`s go through the project's [XML catalogs](#running-transformations).
- **Document symbols**: templates, functions, global variables and parameters, keys, modes.

Initialization options, optional:

- `validateDelayMs`: how long to wait after a change before validating (default 400).
- `loadExtensions`: run the project's [Saxon initializer](#running-transformations) when validating, so calls to its extension functions are checked (default false). It is off by default because it runs the project's own Java code as soon as you open one of its stylesheets, so turn it on only for projects you trust. While it is off, calls to functions in other namespaces than the built-in ones and the stylesheets' own are not reported, and a note on the first call says so. It can also be changed through workspace settings (`didChangeConfiguration`).

In Zed:

```jsonc
"lsp": { "xslt-ls": { "initialization_options": { "loadExtensions": true } } }
```

## Debugger

`xslt dap` speaks DAP over stdio. Launch arguments ([`schemas/debug-launch.schema.json`](schemas/debug-launch.schema.json)):

| Argument | Meaning |
|---|---|
| `file` | Run this file the way `xslt run` would. Usually the current file |
| `scenario` | Run a named scenario |
| `stylesheet`, `source`, `output`, `params`, `initialTemplate`, `initialMode` | Or spell the run out |
| `stopOnEntry` | Stop at the first instruction |
| `showContextFrame` | Show the context node as a stack frame (default true) |
| `catalogs` | XML catalogs to use instead of the project's; `[]` turns them off |
| `classpath`, `initializer` | Extension jars and Saxon initializer to use instead of the project's |
| `cwd` | Folder that relative paths are resolved against (default: the adapter's working directory) |

What it offers:
- **Breakpoints in the stylesheet**, with XPath conditions (`$i > 3`), hit counts and log points (`total is {$total}`).
- **Breakpoints in the source XML**: the debugger stops when a node on that line becomes the context item.
- **Stepping in, over and out.** *Over* stays at the current template level.
- **Stack** of templates, named templates, functions and global variables. Below the top frame, a `context: <book id="b2">` frame points at the context node in the XML. Only nodes of documents read from a file get one: the source document and those loaded with `doc()` or `document()`. A node of a tree the stylesheet built, such as a copy of the source made by a preprocessing pass, has no place in a file, so it gets no frame and does not stop at breakpoints in the source XML.
- **Variables** in three scopes:
  - **Context:** `.`, `position()`, `last()`, mode, template rule, `current-group()`, `current-grouping-key()`, `regex-group()`.
  - **Locals** and **Globals.**

  Nodes, sequences, maps and arrays expand.
- **Evaluate**: XPath in the selected frame, with its context item and variables. This covers watch expressions, the debug console, hover, breakpoint conditions and log points. XSLT's own functions work too: `current()`, `current-group()`, `current-grouping-key()`, `regex-group()`, `key()`, `document()`, `system-property()` and the `*-available()` functions. Calling the stylesheet's own `xsl:function`s is not available.
- **Output**: the result streams into the debug console unless `output` is given; `xsl:message` output too.

## Editor setup

Install the `xslt` command first (see [Install](#install)), or use `java -Xss8m -jar /path/to/xslt-tools-all.jar` in its place.

**Zed:** install the [zed-xslt](https://github.com/hutchkintoot/zed-xslt) extension.

**Neovim** (0.11+), in `init.lua`. Neovim already gives `.xsl`/`.xslt` files the filetype `xslt`:

```lua
vim.lsp.config("xslt_ls", { cmd = { "xslt", "lsp" }, filetypes = { "xslt" }, root_markers = { ".xslt", ".zed", ".git" } })
vim.lsp.enable("xslt_ls")

-- debugger, with nvim-dap
local dap = require("dap")
dap.adapters.xslt = { type = "executable", command = "xslt", args = { "dap" } }
dap.configurations.xslt = {
  { type = "xslt", request = "launch", name = "Run this file", file = "${file}", cwd = "${workspaceFolder}" },
}
```

**Helix**, in `languages.toml`:

```toml
[language-server.xslt-ls]
command = "xslt"
args = ["lsp"]

[[language]]
name = "xslt"
scope = "text.xml.xslt"
file-types = ["xsl", "xslt"]
grammar = "xml"
block-comment-tokens = { start = "<!--", end = "-->" }
language-servers = ["xslt-ls"]
```

**Emacs** (eglot), assuming `.xsl` files open in `nxml-mode`:

```elisp
(add-to-list 'eglot-server-programs '(nxml-mode . ("xslt" "lsp")))
```

**VS Code** can't start a language server from settings alone. It needs a small extension that launches `xslt lsp` with `vscode-languageclient`, and declares a debugger type that runs `xslt dap`.

## Development

```sh
make test       # mvn verify: language features, scenarios, and full debug sessions over DAP
make install    # build and install the jar and the launcher in ~/.local
```

The test fixtures in `src/test/resources/examples/` double as examples: stylesheets for each version, an include/import tree, broken stylesheets, and scenarios.

Releases: pushing a tag `vX.Y.Z` that matches the pom version builds, signs and publishes the jars to Maven Central, then publishes a GitHub release with the runnable jar and the launcher (`.github/workflows/release.yml`, which lists the secrets it needs).

## License

MIT, see [LICENSE](LICENSE). The runnable jar bundles Saxon-HE (MPL-2.0), LSP4J (EPL-2.0 or EDL-1.0), Gson and XML Resolver (Apache-2.0): see [THIRD-PARTY-NOTICES](THIRD-PARTY-NOTICES).
