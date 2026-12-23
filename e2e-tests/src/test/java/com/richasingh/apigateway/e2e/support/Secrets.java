package com.richasingh.apigateway.e2e.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * The deployment's secret files (the folder {@code APIGW_SECRETS_DIR} names), read only, plus values created during
 * the run (API keys, admin tokens). Nothing here is ever printed: {@link #redact} replaces every known value.
 */
public final class Secrets {

    private static final Set<String> KNOWN = ConcurrentHashMap.newKeySet();
    private static volatile Path directory;

    private Secrets() {
    }

    /**
     * The secrets folder: system property {@code e2e.secrets.dir}, else the environment variable
     * {@code APIGW_SECRETS_DIR}, else the {@code APIGW_SECRETS_DIR} line of {@code deploy/.env}.
     */
    public static Path directory(Path composeDirectory) {
        Path found = Optional.ofNullable(System.getProperty("e2e.secrets.dir"))
                .or(() -> Optional.ofNullable(System.getenv("APIGW_SECRETS_DIR")))
                .or(() -> fromEnvFile(composeDirectory.resolve(".env")))
                .filter(value -> !value.isBlank())
                .map(Path::of)
                .orElseThrow(() -> new IllegalStateException("APIGW_SECRETS_DIR is not set: run deploy/generate-secrets.ps1 "
                        + "(it writes deploy/.env) or pass -De2e.secrets.dir=<folder>"));
        if (!Files.isRegularFile(found.resolve("ADMIN_JWT_SECRET"))) {
            throw new IllegalStateException("no secret files in " + found + ": run deploy/generate-secrets.ps1");
        }
        directory = found;
        try (Stream<Path> files = Files.list(found)) {
            files.filter(Files::isRegularFile).forEach(file -> {
                String value = readFile(file);
                if (file.getFileName().toString().equals("redis_users.acl")) {
                    // Only the password hash in the ACL file is secret.
                    java.util.regex.Matcher hash = java.util.regex.Pattern.compile("#([0-9a-f]{64})").matcher(value);
                    while (hash.find()) {
                        register(hash.group(1));
                    }
                } else if (!file.getFileName().toString().equals("BOOTSTRAP_ADMIN_USERNAME")) {
                    register(value);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return found;
    }

    /** Contents of one secret file, without surrounding white space. */
    public static String read(String name) {
        Path dir = directory;
        if (dir == null) {
            throw new IllegalStateException("the secrets folder has not been resolved yet");
        }
        return readFile(dir.resolve(name));
    }

    /** Remembers a value created during the run so that {@link #redact} removes it. */
    public static String register(String value) {
        if (value != null && value.length() >= 8) {
            KNOWN.add(value);
        }
        return value;
    }

    /** Text with every known secret value replaced by {@code <redacted>}. */
    public static String redact(String text) {
        if (text == null) {
            return null;
        }
        String result = text;
        for (String value : KNOWN) {
            result = result.replace(value, "<redacted>");
        }
        return result;
    }

    /** Whether the text contains any known secret value (the value itself is not returned). */
    public static boolean containsAny(String text) {
        return KNOWN.stream().anyMatch(text::contains);
    }

    private static Optional<String> fromEnvFile(Path envFile) {
        if (!Files.isRegularFile(envFile)) {
            return Optional.empty();
        }
        try {
            List<String> lines = Files.readAllLines(envFile, StandardCharsets.UTF_8);
            return lines.stream()
                    .map(String::strip)
                    .filter(line -> line.startsWith("APIGW_SECRETS_DIR="))
                    .map(line -> line.substring("APIGW_SECRETS_DIR=".length()).strip())
                    .reduce((first, second) -> second);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String readFile(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read secret file " + file.getFileName(), e);
        }
    }
}
