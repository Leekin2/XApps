package io.github.leekin2.xapps.common;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Bounded root execution shared across XApps modules; distinguishes refused su from command failure. */
public final class RootShell {
    public static final String READY_TOKEN = "__XGOOGLE_ROOT_READY__";
    private static final int MAX_OUTPUT_BYTES = 65536;

    public enum Reason {
        AUTHORIZATION,
        UNAVAILABLE,
        TIMEOUT,
        EXECUTION
    }

    public static final class Failure extends IOException {
        public final Reason reason;
        public final int exitCode;
        public final String output;

        public Failure(Reason reason) {
            this(reason, -1, "");
        }

        public Failure(Reason reason, int exitCode, String output) {
            super("Root " + reason.name().toLowerCase(Locale.ROOT));
            this.reason = reason;
            this.exitCode = exitCode;
            this.output = output == null ? "" : output;
        }
    }

    public static final class Result {
        public final int exitCode;
        public final String output;
        public final String stderr;

        public Result(int exitCode, String output) {
            this(exitCode, output, "");
        }

        public Result(int exitCode, String output, String stderr) {
            this.exitCode = exitCode;
            this.output = output == null ? "" : output;
            this.stderr = stderr == null ? "" : stderr;
        }
    }

    /** Runs a root command and returns stdout after root authorization; throws on non-zero exit. */
    public static String run(String command, int timeoutSeconds) throws Exception {
        Result result = runCapture(command, timeoutSeconds);
        if (result.exitCode != 0) {
            throw new Failure(Reason.EXECUTION, result.exitCode, result.output);
        }
        return result.output;
    }

    /** Runs a root command and returns both exit code and clean stdout (with stderr on error) after verifying uid 0. */
    public static Result runCapture(String command, int timeoutSeconds) throws Exception {
        Process process;
        try {
            // The marker is printed only after su granted uid 0, so a missing marker means "denied".
            process = new ProcessBuilder(
                    "su",
                    "-c",
                    "[ \"$(id -u)\" = 0 ] || exit 1; printf '" + READY_TOKEN + "\\n'; "
                            + bounded(command, timeoutSeconds)
            ).redirectErrorStream(false).start();
        } catch (IOException unavailable) {
            throw new Failure(Reason.UNAVAILABLE);
        }
        // Close stdin immediately so su or any child command never hangs waiting for input.
        try {
            process.getOutputStream().close();
        } catch (IOException ignored) {
        }
        ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();
        Thread stdoutDrain = startDrainThread(process.getInputStream(), stdoutBuf, "XApps-root-stdout");
        Thread stderrDrain = startDrainThread(process.getErrorStream(), stderrBuf, "XApps-root-stderr");
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
                joinDrain(stdoutDrain, process.getInputStream());
                joinDrain(stderrDrain, process.getErrorStream());
                throw new Failure(Reason.TIMEOUT, -1, readUtf8(stderrBuf));
            }
            joinDrain(stdoutDrain, process.getInputStream());
            joinDrain(stderrDrain, process.getErrorStream());
            String stdoutRaw = readUtf8(stdoutBuf);
            String stderrRaw = readUtf8(stderrBuf);
            int exitCode = process.exitValue();
            String extracted = extractAfterReady(stdoutRaw);
            if (extracted == null) {
                throw new Failure(Reason.AUTHORIZATION, exitCode, stderrRaw);
            }
            String combined = combineOutputForExit(exitCode, extracted, stderrRaw);
            return new Result(exitCode, combined, stderrRaw);
        } catch (InterruptedException interrupted) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw interrupted;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            closeQuietly(process.getInputStream());
            closeQuietly(process.getErrorStream());
        }
    }

    /**
     * Bounds a root command on the root side. Destroying the su client does not stop what su
     * started, so a hung command would keep burning CPU as root; timeout(1) ends its whole process
     * group instead. A ROM without timeout(1) runs the command as it is.
     */
    public static String bounded(String command, int timeoutSeconds) {
        return "xapps_cmd=" + quote(command)
                + "; if command -v timeout > /dev/null 2>&1; then timeout -k 5 " + rootLimitSeconds(timeoutSeconds)
                + " sh -c \"$xapps_cmd\"; else eval \"$xapps_cmd\"; fi";
    }

    /** Longer than the app waits, so a slow module install still finishes after the app gave up. */
    static int rootLimitSeconds(int timeoutSeconds) {
        return Math.max(1, timeoutSeconds) * 2 + 30;
    }

    static String quote(String text) {
        return "'" + text.replace("'", "'\\''") + "'";
    }

    /**
     * Keeps stdout strictly clean on zero exit so stderr noise from su or shell helpers cannot break
     * structured output parsers. On non-zero exit, prepends stderr for diagnostics while keeping
     * stdout last so last-line status parsers (e.g. UNSUPPORTED / ERROR reason=...) still match.
     */
    static String combineOutputForExit(int exitCode, String stdout, String stderr) {
        String safeOut = stdout == null ? "" : stdout;
        if (exitCode == 0) {
            return safeOut;
        }
        String safeErr = stderr == null ? "" : stderr;
        if (safeErr.isEmpty()) {
            return safeOut;
        }
        if (safeOut.isEmpty()) {
            return safeErr;
        }
        return safeErr.endsWith("\n") ? safeErr + safeOut : safeErr + "\n" + safeOut;
    }

    private static Thread startDrainThread(InputStream stream, ByteArrayOutputStream buffer, String name) {
        Thread drain = new Thread(() -> {
            try (InputStream input = stream) {
                byte[] chunk = new byte[4096];
                int n;
                while ((n = input.read(chunk)) >= 0) {
                    synchronized (buffer) {
                        if (buffer.size() < MAX_OUTPUT_BYTES) {
                            buffer.write(chunk, 0, Math.min(n, MAX_OUTPUT_BYTES - buffer.size()));
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }, name);
        drain.setDaemon(true);
        drain.start();
        return drain;
    }

    private static void joinDrain(Thread drain, InputStream stream) throws InterruptedException {
        drain.join(1000);
        if (drain.isAlive()) {
            closeQuietly(stream);
            drain.interrupt();
            drain.join(250);
        }
    }

    private static String readUtf8(ByteArrayOutputStream buffer) {
        synchronized (buffer) {
            return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) return;
        try {
            stream.close();
        } catch (IOException ignored) {
        }
    }

    /** Extracts stdout after the root-ready marker, tolerating both LF and CRLF line endings. */
    public static String extractAfterReady(String raw) {
        if (raw == null) {
            return null;
        }
        int idx = raw.indexOf(READY_TOKEN);
        while (idx >= 0) {
            int after = idx + READY_TOKEN.length();
            if (after < raw.length() && raw.charAt(after) == '\n') {
                return raw.substring(after + 1);
            }
            if (after + 1 < raw.length() && raw.charAt(after) == '\r' && raw.charAt(after + 1) == '\n') {
                return raw.substring(after + 2);
            }
            idx = raw.indexOf(READY_TOKEN, after);
        }
        return null;
    }

    private RootShell() {
    }
}
