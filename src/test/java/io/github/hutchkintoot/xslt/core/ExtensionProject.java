package io.github.hutchkintoot.xslt.core;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * The extension-project fixture, copied to a temporary folder with its initializer compiled into
 * build/classes. The initializer's source is a test resource, so its classes are not on the test
 * classpath: they can only come from the project's classpath setting.
 */
public final class ExtensionProject {

    public static final Path FIXTURE = Path.of("src/test/resources/extension-project").toAbsolutePath();

    private ExtensionProject() {
    }

    public static Path copy(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(FIXTURE)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path t = dir.resolve(FIXTURE.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(t);
                else Files.copy(p, t);
            }
        }
        build(dir);
        return dir;
    }

    /** Compiles ext/src into build/classes, and moves the class files' times on so a change is seen. */
    public static void build(Path dir) throws IOException {
        Path out = dir.resolve("build/classes");
        Files.createDirectories(out);
        List<String> args = new ArrayList<>(List.of("-d", out.toString(), "-cp", System.getProperty("java.class.path"), "-proc:none"));
        try (Stream<Path> s = Files.walk(dir.resolve("ext/src"))) {
            s.filter(p -> p.toString().endsWith(".java")).forEach(p -> args.add(p.toString()));
        }
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int rc = javac.run(null, null, err, args.toArray(String[]::new));
        if (rc != 0) throw new IOException("javac failed: " + err);
        FileTime later = FileTime.fromMillis(System.currentTimeMillis() + 5_000 + (long) (Math.random() * 1000));
        try (Stream<Path> s = Files.walk(out)) {
            for (Path p : (Iterable<Path>) s::iterator) Files.setLastModifiedTime(p, later);
        }
    }
}
