package com.emall.migration;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

final class MigrationScriptSafetyValidator {
    private static final Pattern DESTRUCTIVE_DDL = Pattern.compile(
            "(?is)\\b(?:DROP\\s+(?:DATABASE|SCHEMA|TABLE|COLUMN|INDEX)|TRUNCATE\\s+TABLE|RENAME\\s+(?:TABLE|COLUMN))\\b"
                    + "|\\bALTER\\s+TABLE\\b[^;]*\\bDROP\\b");

    private final PathMatchingResourcePatternResolver resources = new PathMatchingResourcePatternResolver();

    void validate(MigrationTarget target) {
        inspect(target).offline();
    }

    MigrationApprovalPolicy inspect(MigrationTarget target) {
        var byName = new HashMap<String, Script>();
        for (var script : scripts(target.locations())) {
            if (byName.putIfAbsent(script.filename(), script) != null) {
                throw new IllegalStateException("ambiguous migration asset name: " + script.filename());
            }
        }
        return new MigrationApprovalPolicy(target, byName);
    }

    private List<Script> scripts(List<String> locations) {
        List<Script> result = new ArrayList<>();
        for (String location : locations) {
            if (location.toLowerCase(Locale.ROOT).startsWith("filesystem:")) {
                addFilesystemScripts(result, Path.of(location.substring("filesystem:".length())));
            } else if (location.toLowerCase(Locale.ROOT).startsWith("classpath:")) {
                addClasspathScripts(result, location.substring("classpath:".length()));
            } else {
                throw new IllegalArgumentException("cannot inspect migration location: " + location);
            }
        }
        return result;
    }

    private void addFilesystemScripts(List<Script> target, Path location) {
        if (!Files.isDirectory(location)) {
            return;
        }
        try (var files = Files.walk(location)) {
            for (Path script : files.filter(Files::isRegularFile).filter(this::isSql).sorted().toList()) {
                target.add(Script.inspect(script.toString(), script.getFileName().toString(),
                        () -> Files.readString(script, StandardCharsets.UTF_8)));
            }
        } catch (IOException exception) {
            throw new IllegalStateException("failed to inspect migration scripts in " + location, exception);
        }
    }

    private void addClasspathScripts(List<Script> target, String location) {
        String normalized = location.startsWith("/") ? location.substring(1) : location;
        try {
            for (Resource resource : resources.getResources("classpath*:" + normalized + "/**/*.sql")) {
                target.add(Script.inspect(resource.getDescription(), resource.getFilename(),
                        () -> resource.getContentAsString(StandardCharsets.UTF_8)));
            }
        } catch (IOException exception) {
            throw new IllegalStateException("failed to inspect classpath migration scripts in " + location, exception);
        }
    }

    private boolean isSql(Path path) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".sql");
    }

    @FunctionalInterface
    interface Source {
        String read() throws IOException;
    }

    record Script(String name, String filename, Source source, String inspected, boolean destructive) {
        static Script inspect(String name, String filename, Source source) throws IOException {
            String text = source.read();
            return new Script(name, filename, source, text, DESTRUCTIVE_DDL.matcher(text).find());
        }

        boolean unchanged() {
            try {
                return inspected.equals(source.read());
            } catch (IOException ex) {
                throw new IllegalStateException("cannot reread migration asset: " + name, ex);
            }
        }
    }
}
