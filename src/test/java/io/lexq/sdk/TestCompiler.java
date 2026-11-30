package io.lexq.sdk;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

/** Compiles code that a caller writes against the client's classes, with the JDK's compiler. */
final class TestCompiler {

    private TestCompiler() {
    }

    /** The compiler's errors for the source of one class, one per line, or an empty string when it compiles. */
    static String errors(String className, String source) throws Exception {
        JavaFileObject file = new SimpleJavaFileObject(URI.create("string:///" + className + ".java"),
                JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        String classes = Path.of(LexqClient.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toString();
        Path output = Files.createTempDirectory(Files.createDirectories(Path.of("target", "callers")), className);
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        boolean compiled = compiler.getTask(null, null, diagnostics,
                List.of("-classpath", classes, "-d", output.toString(), "-proc:none"), null, List.of(file)).call();
        if (compiled) {
            return "";
        }
        String errors = diagnostics.getDiagnostics().stream()
                .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
                .map(diagnostic -> "line " + diagnostic.getLineNumber() + ": " + diagnostic.getMessage(Locale.ROOT))
                .collect(Collectors.joining("\n"));
        return errors.isEmpty() ? "the compiler failed without an error" : errors;
    }
}
