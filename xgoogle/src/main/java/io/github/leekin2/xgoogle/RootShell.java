package io.github.leekin2.xgoogle;

import java.io.IOException;
import java.util.Locale;

/** Package-local adapter over the shared {@link io.github.leekin2.xapps.common.RootShell}. */
final class RootShell {
    enum Reason { AUTHORIZATION, UNAVAILABLE, TIMEOUT, EXECUTION }

    static final class Failure extends IOException {
        final Reason reason;

        Failure(Reason reason) {
            super("Root " + reason.name().toLowerCase(Locale.ROOT));
            this.reason = reason;
        }
    }

    static String run(String command, int timeout) throws Exception {
        try {
            return io.github.leekin2.xapps.common.RootShell.run(command, timeout);
        } catch (io.github.leekin2.xapps.common.RootShell.Failure failure) {
            throw new Failure(mapReason(failure.reason));
        }
    }

    /** Extracts stdout after the root-ready marker, tolerating both LF and CRLF line endings. */
    static String extractAfterReady(String raw) {
        return io.github.leekin2.xapps.common.RootShell.extractAfterReady(raw);
    }

    private static Reason mapReason(io.github.leekin2.xapps.common.RootShell.Reason reason) {
        return switch (reason) {
            case AUTHORIZATION -> Reason.AUTHORIZATION;
            case UNAVAILABLE -> Reason.UNAVAILABLE;
            case TIMEOUT -> Reason.TIMEOUT;
            case EXECUTION -> Reason.EXECUTION;
        };
    }

    private RootShell() { }
}
