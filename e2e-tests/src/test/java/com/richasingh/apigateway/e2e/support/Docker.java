package com.richasingh.apigateway.e2e.support;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Runs the {@code docker} CLI. Commands never contain a secret: secret values reach a container only through its
 * {@code /run/secrets} files or through standard input. Output is passed through {@link Secrets#redact} before it is
 * printed or put into an assertion message.
 */
public final class Docker {

    /** Exit code and combined standard output and error of one command. */
    public record Result(int exitCode, String output) {

        public boolean ok() {
            return exitCode == 0;
        }

        /** Output without surrounding white space. */
        public String text() {
            return output.strip();
        }

        /** Throws, with the redacted output, unless the command succeeded. */
        public Result orFail(String what) {
            if (!ok()) {
                throw new AssertionError(what + " failed (exit " + exitCode + "): " + Secrets.redact(tail(output)));
            }
            return this;
        }
    }

    private Docker() {
    }

    public static Result run(List<String> command) {
        return run(command, null, Duration.ofMinutes(2));
    }

    public static Result run(List<String> command, String stdin) {
        return run(command, stdin, Duration.ofMinutes(2));
    }

    /**
     * Runs a command and waits for it at most {@code timeout}.
     *
     * @param stdin written to the command's standard input and closed; {@code null} for none
     */
    public static Result run(List<String> command, String stdin, Duration timeout) {
        ProcessBuilder builder = new ProcessBuilder(command.stream().map(Docker::windowsSafe).toList())
                .redirectErrorStream(true);
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new UncheckedIOException("could not start " + command.getFirst(), e);
        }
        CompletableFuture<String> output = CompletableFuture.supplyAsync(() -> readAll(process.getInputStream()));
        try (OutputStream in = process.getOutputStream()) {
            if (stdin != null) {
                in.write(stdin.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            // The command may exit without reading its input; its exit code says what happened.
        }
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                throw new AssertionError("timed out after " + timeout + ": " + String.join(" ", command));
            }
            return new Result(process.exitValue(), output.get(30, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new AssertionError("interrupted: " + String.join(" ", command), e);
        } catch (Exception e) {
            throw new AssertionError("could not read the output of " + String.join(" ", command), e);
        }
    }

    private static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");

    /**
     * On Windows a process gets one command line, which the program splits again (docker uses the usual C runtime
     * rules). Java puts an argument containing spaces in quotes but does not escape quotes inside it, so they are
     * escaped here: backslashes before a quote are doubled and the quote is preceded by a backslash; trailing
     * backslashes are doubled when Java will add the closing quote. Elsewhere arguments are passed as they are.
     */
    static String windowsSafe(String argument) {
        if (!WINDOWS || (argument.indexOf('"') < 0 && !argument.endsWith("\\"))) {
            return argument;
        }
        StringBuilder out = new StringBuilder();
        int backslashes = 0;
        for (char c : argument.toCharArray()) {
            if (c == '\\') {
                backslashes++;
                continue;
            }
            if (c == '"') {
                out.append("\\".repeat(backslashes * 2 + 1)).append('"');
            } else {
                out.append("\\".repeat(backslashes)).append(c);
            }
            backslashes = 0;
        }
        boolean quotedByJava = argument.indexOf(' ') >= 0 || argument.indexOf('\t') >= 0;
        out.append("\\".repeat(quotedByJava ? backslashes * 2 : backslashes));
        return out.toString();
    }

    private static String readAll(InputStream stream) {
        try {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String tail(String text) {
        return text.length() <= 4000 ? text : "..." + text.substring(text.length() - 4000);
    }
}
