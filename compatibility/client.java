// Copyright (c) Microsoft Corporation.
// SPDX-License-Identifier: MIT

// Isolated Java entry point; stdout is a single machine-readable report.

import com.mongodb.MongoException;
import com.mongodb.MongoExecutionTimeoutException;
import com.mongodb.MongoServerException;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.bson.Document;

final class CompatibilityClient {
    private static final Pattern SCENARIO = Pattern.compile("^test_[a-z0-9_]+$");
    private static final Path JARS = Path.of("/app/jars");
    private static final Path LOCK = Path.of("/app/dependencies.lock.json");
    // Integration-specific rejections of data that does not match the declared model.
    private static final Set<String> MAPPING_FAILURES = Set.of(
        "org.springframework.core.convert.ConversionException",
        "org.springframework.data.mapping.MappingException");

    private record Installed(Path jar, Document entry) {}

    private CompatibilityClient() {}

    public static void main(String[] arguments) {
        PrintStream stdout = System.out;
        System.setOut(System.err);
        try {
            int exitCode = run(stdout);
            stdout.flush();
            System.exit(exitCode);
        } catch (Throwable error) {
            error.printStackTrace(System.err);
            System.exit(2);
        }
    }

    private static int run(PrintStream stdout) throws Exception {
        List<Installed> installed = installed();
        String selectedName = ":" + System.getenv("COMPATIBILITY_PACKAGE");
        List<Installed> matches = installed.stream()
            .filter(item -> item.entry().getString("name").endsWith(selectedName))
            .toList();
        if (matches.size() != 1) {
            throw new IllegalStateException("Selected integration is missing from the installation");
        }
        Installed selected = matches.get(0);
        String version;
        try (JarFile jar = new JarFile(selected.jar().toFile())) {
            version = jar.getManifest().getMainAttributes().getValue("Implementation-Version");
        }
        if (!selected.entry().getString("version").equals(version)) {
            throw new IllegalStateException("Installed integration version does not match its jar");
        }
        List<Document> dependencies = installed.stream().map(Installed::entry).toList();
        List<String> files = new ArrayList<>(List.of(System.getenv("COMPATIBILITY_TEST_FILE")));
        if ("1".equals(System.getenv("COMPATIBILITY_DEMONSTRATION"))) {
            files.add(System.getenv("COMPATIBILITY_DEMONSTRATION_FILE"));
        }
        Map<String, Document> tests = new java.util.LinkedHashMap<>();
        for (String file : files) {
            for (Document test : runSuite(file)) {
                if (tests.put(test.getString("id"), test) != null) {
                    throw new IllegalStateException("Duplicate scenario names are not supported");
                }
            }
        }
        List<Document> results = new ArrayList<>(tests.values());
        boolean unsuccessful = results.stream()
            .anyMatch(test -> List.of("failed", "error").contains(test.getString("outcome")));
        int exitCode = unsuccessful ? 1 : 0;
        Runtime.Version runtime = Runtime.version();
        Document report = new Document("version", version)
            .append("runtime", new Document("name", "java").append(
                "version", runtime.feature() + "." + runtime.interim() + "." + runtime.update()))
            .append("artifact_sha256", selected.entry().getString("sha256"))
            .append("dependencies", dependencies)
            .append("exit_code", exitCode)
            .append("tests", results)
            .append("junit", junit(results, Path.of(files.get(0)).getParent().getFileName().toString()));
        stdout.println(report.toJson());
        return exitCode;
    }

    /** Identify every installed jar by hash against the reviewed lock the controller verified. */
    private static List<Installed> installed() throws Exception {
        Map<String, Document> locked = new HashMap<>();
        for (Document entry : Document.parse(Files.readString(LOCK)).getList("artifacts", Document.class)) {
            locked.put(entry.getString("sha256"), new Document(
                "name", entry.getString("group") + ":" + entry.getString("artifact"))
                .append("version", entry.getString("version"))
                .append("sha256", entry.getString("sha256")));
        }
        List<Installed> installed = new ArrayList<>();
        try (Stream<Path> jars = Files.list(JARS)) {
            for (Path jar : jars.sorted().toList()) {
                Document entry = locked.remove(sha256(jar));
                if (entry == null) {
                    throw new IllegalStateException("Installed jar is not in the reviewed lock: " + jar);
                }
                installed.add(new Installed(jar, entry));
            }
        }
        if (!locked.isEmpty()) {
            throw new IllegalStateException("Locked jars are missing from the installation");
        }
        installed.sort(Comparator.comparing(item -> item.entry().getString("name")));
        return installed;
    }

    private static String sha256(Path path) throws Exception {
        return HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    /** Suite files contain one class named after the file, such as TestSpringDataMongodb. */
    private static List<Document> runSuite(String file) throws Exception {
        String stem = Path.of(file).getFileName().toString().replaceFirst("\\.java$", "");
        StringBuilder name = new StringBuilder();
        for (String part : stem.split("_")) {
            name.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        Class<?> suite = Class.forName(name.toString());
        Method fixture = suite.getDeclaredMethod("fixture");
        fixture.setAccessible(true);
        List<Method> scenarios = Arrays.stream(suite.getDeclaredMethods())
            .filter(method -> SCENARIO.matcher(method.getName()).matches())
            .sorted(Comparator.comparing(Method::getName))
            .toList();
        List<Document> results = new ArrayList<>();
        for (Method scenario : scenarios) {
            if (!Modifier.isStatic(scenario.getModifiers()) || scenario.getParameterCount() != 1) {
                throw new IllegalStateException("Scenarios must be static one-argument methods");
            }
            scenario.setAccessible(true);
            results.add(runScenario(fixture, scenario));
        }
        return results;
    }

    private static Document runScenario(Method fixture, Method scenario) {
        Document result = new Document("id", scenario.getName());
        if (!"1".equals(System.getenv("COMPATIBILITY_ACTIVE"))) {
            return result.append("outcome", "skipped")
                .append("message", "Run this version-pinned profile through compatibility.runner");
        }
        AutoCloseable resource;
        try {
            resource = (AutoCloseable) fixture.invoke(null);
        } catch (Throwable error) {
            return result.append("outcome", "error")
                .append("message", message("Fixture setup failed", unwrap(error)));
        }
        Throwable failure = null;
        try {
            scenario.invoke(null, resource);
        } catch (Throwable error) {
            failure = unwrap(error);
        }
        try {
            resource.close();
        } catch (Throwable error) {
            if (failure != null && classify(failure).equals("failed")) {
                System.err.println("Fixture cleanup also failed: " + error);
            } else {
                return result.append("outcome", "error")
                    .append("message", message("Fixture cleanup failed", error));
            }
        }
        if (failure == null) {
            return result.append("outcome", "passed").append("message", "");
        }
        failure.printStackTrace(System.err);
        return result.append("outcome", classify(failure)).append("message", message(null, failure));
    }

    private static Throwable unwrap(Throwable error) {
        return error instanceof InvocationTargetException && error.getCause() != null
            ? error.getCause() : error;
    }

    /** Assertions and server or mapping rejections are conclusive; timeouts and I/O are not. */
    static String classify(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof AssertionError) {
                return "failed";
            }
            if (cause instanceof MongoExecutionTimeoutException) {
                return "error";
            }
            if (cause instanceof MongoServerException server) {
                return server.getCode() == 50 || server.getCode() == 262 ? "error" : "failed";
            }
            for (Class<?> type = cause.getClass(); type != null; type = type.getSuperclass()) {
                if (MAPPING_FAILURES.contains(type.getName())) {
                    return "failed";
                }
            }
            if (cause instanceof MongoException) {
                return "error";
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return "error";
    }

    private static String message(String prefix, Throwable error) {
        java.io.StringWriter text = new java.io.StringWriter();
        if (prefix != null) {
            text.append(prefix).append(": ");
        }
        error.printStackTrace(new java.io.PrintWriter(text));
        String value = text.toString();
        return value.length() > 2000 ? value.substring(0, 2000) : value;
    }

    private static String xml(String value) {
        StringBuilder escaped = new StringBuilder();
        for (char character : value.toCharArray()) {
            switch (character) {
                case '&' -> escaped.append("&amp;");
                case '<' -> escaped.append("&lt;");
                case '>' -> escaped.append("&gt;");
                case '"' -> escaped.append("&quot;");
                case '\'' -> escaped.append("&apos;");
                default -> {
                    if (character >= 0x20 || character == '\t' || character == '\n' || character == '\r') {
                        escaped.append(character);
                    }
                }
            }
        }
        return escaped.toString();
    }

    private static String junit(List<Document> tests, String integration) {
        Map<String, String> tags = Map.of("failed", "failure", "error", "error", "skipped", "skipped");
        StringBuilder cases = new StringBuilder();
        Map<String, Integer> counts = new HashMap<>();
        for (Document test : tests) {
            String outcome = test.getString("outcome");
            counts.merge(outcome, 1, Integer::sum);
            cases.append("<testcase name=\"").append(xml(test.getString("id"))).append("\">");
            String tag = tags.get(outcome);
            if (tag != null) {
                cases.append('<').append(tag).append('>').append(xml(test.getString("message")))
                    .append("</").append(tag).append('>');
            }
            cases.append("</testcase>");
        }
        return "<testsuites><testsuite name=\"" + xml(integration) + "\" tests=\"" + tests.size()
            + "\" failures=\"" + counts.getOrDefault("failed", 0)
            + "\" errors=\"" + counts.getOrDefault("error", 0)
            + "\" skipped=\"" + counts.getOrDefault("skipped", 0) + "\">" + cases
            + "</testsuite></testsuites>";
    }
}
