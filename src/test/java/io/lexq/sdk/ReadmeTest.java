package io.lexq.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** The Java code in README.md compiles against the client's classes, and its install snippets name this version. */
class ReadmeTest {

    private static final Pattern JAVA_BLOCK =
            Pattern.compile("^```java\\R(.*?)^```", Pattern.DOTALL | Pattern.MULTILINE);
    private static final Pattern MAVEN_VERSION =
            Pattern.compile("<artifactId>lexq-sdk</artifactId>\\s*<version>([^<]+)</version>");
    private static final Pattern GRADLE_COORDINATES = Pattern.compile("\"io\\.lexq:lexq-sdk:([^\"]+)\"");

    @Test
    void theInstallSnippetsNameTheVersionInPomXml() throws Exception {
        String version = only(MAVEN_VERSION, Files.readString(Path.of("pom.xml")), "pom.xml");
        String readme = Files.readString(Path.of("README.md"));
        assertEquals(version, only(MAVEN_VERSION, readme, "README.md's Maven snippet"));
        assertEquals(version, only(GRADLE_COORDINATES, readme, "README.md's Gradle snippet"));
    }

    private static String only(Pattern pattern, String text, String where) {
        Matcher matcher = pattern.matcher(text);
        assertTrue(matcher.find(), where + " names no version");
        String version = matcher.group(1);
        assertFalse(matcher.find(), where + " names a version more than once");
        return version;
    }

    @Test
    void theExampleInTheReadmeCompiles() throws Exception {
        String readme = Files.readString(Path.of("README.md"));
        List<String> blocks = new ArrayList<>();
        Matcher block = JAVA_BLOCK.matcher(readme);
        while (block.find()) {
            blocks.add(block.group(1));
        }
        assertEquals(1, blocks.size(), "README.md has " + blocks.size() + " Java blocks, and this test compiles one");
        StringBuilder imports = new StringBuilder();
        StringBuilder body = new StringBuilder();
        for (String line : blocks.get(0).split("\\R", -1)) {
            (line.startsWith("import ") ? imports : body).append(line).append('\n');
        }
        // The example uses a group, a customer, and an order that the caller's code already has.
        String source = imports + "class Readme {\n"
                + "    void example(String groupId, String customerKey, String orderId) {\n" + body + "    }\n}\n";
        assertEquals("", TestCompiler.errors("Readme", source));
    }
}
