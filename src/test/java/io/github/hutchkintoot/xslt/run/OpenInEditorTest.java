package io.github.hutchkintoot.xslt.run;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class OpenInEditorTest {

    @Test
    void recognisesTheHostEditorFromItsTerminalEnvironment() {
        assertEquals(List.of(List.of("zed", "f.xml"), List.of("zeditor", "f.xml")),
                RunCommand.hostEditorCommands(Map.of("ZED_TERM", "true", "TERM_PROGRAM", "zed"), "f.xml"));
        assertEquals(List.of(List.of("code", "--reuse-window", "f.xml")),
                RunCommand.hostEditorCommands(Map.of("TERM_PROGRAM", "vscode"), "f.xml"));
        assertEquals(List.of(List.of("nvim", "--server", "/run/nvim.sock", "--remote", "f.xml")),
                RunCommand.hostEditorCommands(Map.of("NVIM", "/run/nvim.sock"), "f.xml"));
        assertEquals(List.of(List.of("emacsclient", "--no-wait", "f.xml")),
                RunCommand.hostEditorCommands(Map.of("INSIDE_EMACS", "29.1,vterm"), "f.xml"));
    }

    @Test
    void plainTerminalOpensNothing() {
        assertTrue(RunCommand.hostEditorCommands(Map.of("TERM_PROGRAM", "ghostty"), "f.xml").isEmpty());
    }
}
