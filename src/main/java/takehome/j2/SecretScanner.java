package takehome.j2;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A small pre-merge check: fail the build if the repository contains a {@code .env} file or a line
 * that assigns a key-like value. It is what would have stopped the admin key from being committed.
 *
 * <p>A real project should use a maintained scanner (ABCA runs one as {@code mise run
 * security:secrets}). This shows the check as a test that runs with the rest.
 */
public final class SecretScanner {

    public record Finding(Path file, int line, String rule) { }

    private static final Set<String> SKIP_DIRS = Set.of(".git", "target", "node_modules", ".idea");
    private static final Set<String> TEXT_SUFFIXES = Set.of(
            ".java", ".xml", ".md", ".txt", ".json", ".yml", ".yaml", ".properties", ".env", ".sh", ".py", ".ts");

    /** NAME_KEY=value, NAME_TOKEN: value and similar, where the value is long enough to be real. */
    private static final Pattern ASSIGNMENT = Pattern.compile(
            "(?i)\\b[A-Z0-9_]*(api[_-]?key|secret|token|password|admin[_-]?key)[A-Z0-9_]*\\s*[=:]\\s*[\"']?[A-Za-z0-9/+_=-]{16,}");

    private SecretScanner() { }

    public static List<Finding> scan(Path root) throws IOException {
        List<Finding> findings = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                if (!Files.isRegularFile(path) || inSkippedDir(root, path)) {
                    continue;
                }
                String name = path.getFileName().toString();
                if (name.equals(".env") || name.startsWith(".env.")) {
                    findings.add(new Finding(path, 0, "env file committed"));
                }
                if (!isText(name)) {
                    continue;
                }
                List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    if (ASSIGNMENT.matcher(lines.get(i)).find()) {
                        findings.add(new Finding(path, i + 1, "key-like value assigned"));
                    }
                }
            }
        }
        return findings;
    }

    private static boolean inSkippedDir(Path root, Path path) {
        for (Path part : root.relativize(path)) {
            if (SKIP_DIRS.contains(part.toString())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isText(String name) {
        if (name.equals(".env") || name.startsWith(".env.")) {
            return true;
        }
        int dot = name.lastIndexOf('.');
        return dot >= 0 && TEXT_SUFFIXES.contains(name.substring(dot));
    }
}
