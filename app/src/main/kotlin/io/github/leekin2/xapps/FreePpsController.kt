package io.github.leekin2.xapps

import io.github.leekin2.xapps.common.RootShell

/**
 * Real-time root controller for XApps' bundled FreePPS daemon (`freepps-ctl.sh`).
 * Pure command building and output parsing helpers stay unit-testable without su/Android.
 */
internal object FreePpsController {
    internal const val MOD_DIR = "/data/adb/modules/xapps"
    internal const val CTL_PATH = "$MOD_DIR/freepps-ctl.sh"
    internal const val BIN_PATH = "$MOD_DIR/bin/xapps-freepps"
    internal const val DISABLE_MARKER = "$MOD_DIR/disable"
    internal const val REMOVE_MARKER = "$MOD_DIR/remove"
    internal const val TIMEOUT_SECONDS = 12

    private val KNOWN_STATUS_HEADS = setOf(
        "ACTIVE",
        "INACTIVE",
        "INACTIVE_STALE",
        "CONFLICT_STANDALONE",
        "UNSUPPORTED",
        "MODULE_MISSING",
        "ERROR",
    )

    enum class Status {
        LOADING,
        ACTIVE,
        INACTIVE,
        INACTIVE_STALE,
        CONFLICT_STANDALONE,
        UNSUPPORTED,
        MODULE_MISSING,
        NO_ROOT,
        ERROR,
    }

    data class Snapshot(
        val status: Status,
        val node: String = "none",
        val pdValue: String = "na",
        val standaloneActive: Boolean = false,
        val tookOverStandalone: Boolean = false,
        val replugHint: Boolean = false,
        val errorReason: String? = null,
    ) {
        val isActive: Boolean get() = status == Status.ACTIVE
        /** False when the real on/off state could not be read, so the UI must not claim "Off". */
        val stateKnown: Boolean
            get() = status != Status.LOADING && status != Status.ERROR && status != Status.NO_ROOT
        val pdUnverified: Boolean get() = status == Status.ACTIVE && pdValue == "0"
    }

    internal fun buildCommand(action: String): String {
        require(action == "status" || action == "enable" || action == "disable") {
            "Unsupported FreePPS action: $action"
        }
        if (action == "disable") {
            return "if [ ! -r $CTL_PATH ]; then echo MODULE_MISSING; exit 0; fi; " +
                "/system/bin/sh $CTL_PATH $action"
        }
        return "if [ -f $DISABLE_MARKER ] || [ -f $REMOVE_MARKER ] || [ ! -r $CTL_PATH ] || [ ! -x $BIN_PATH ]; then echo MODULE_MISSING; exit 0; fi; " +
            "/system/bin/sh $CTL_PATH $action"
    }

    fun readStatus(): Snapshot = execute("status")

    fun setEnabled(enabled: Boolean): Snapshot = execute(if (enabled) "enable" else "disable")

    /** After a failed toggle, the daemon may still be in either state: show what is really running. */
    internal fun resolveAfterToggle(result: Snapshot, readActual: () -> Snapshot): Snapshot =
        if (result.status == Status.ERROR) readActual() else result

    private fun execute(action: String): Snapshot {
        return try {
            val result = RootShell.runCapture(buildCommand(action), TIMEOUT_SECONDS)
            parseOutput(result.output, result.exitCode)
        } catch (failure: Throwable) {
            mapFailure(failure)
        }
    }

    internal fun mapFailure(failure: Throwable): Snapshot {
        if (failure is RootShell.Failure) {
            return when (failure.reason) {
                RootShell.Reason.AUTHORIZATION,
                RootShell.Reason.UNAVAILABLE -> Snapshot(Status.NO_ROOT)
                RootShell.Reason.TIMEOUT -> Snapshot(Status.ERROR, errorReason = "timeout")
                RootShell.Reason.EXECUTION -> {
                    if (failure.output.isNotBlank()) {
                        parseOutput(failure.output, failure.exitCode)
                    } else {
                        Snapshot(Status.ERROR, errorReason = "exit_${failure.exitCode}")
                    }
                }
                null -> Snapshot(Status.ERROR, errorReason = "unknown")
            }
        }
        return Snapshot(Status.ERROR, errorReason = failure.javaClass.simpleName)
    }

    internal fun parseOutput(raw: String?, exitCode: Int = 0): Snapshot {
        val nonEmptyLines = raw
            ?.lineSequence()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toList()
            .orEmpty()
        if (nonEmptyLines.isEmpty()) {
            return Snapshot(Status.ERROR, errorReason = "empty_$exitCode")
        }

        val whitespace = Regex("\\s+")
        val tokens = nonEmptyLines
            .asReversed()
            .map { it.split(whitespace) }
            .firstOrNull { parts -> parts.firstOrNull() in KNOWN_STATUS_HEADS }
            ?: return Snapshot(Status.ERROR, errorReason = "unparseable")

        val head = tokens[0]
        val fields = LinkedHashMap<String, String>()
        for (i in 1 until tokens.size) {
            val token = tokens[i]
            val eq = token.indexOf('=')
            if (eq > 0 && eq < token.length - 1) {
                fields[token.substring(0, eq)] = token.substring(eq + 1)
            }
        }

        val node = fields["node"] ?: "none"
        val pdValue = fields["pd"] ?: "na"
        val standalone = fields["standalone"] == "1"
        val tookOver = fields["took_over"] == "1"
        val replug = fields["replug"] == "1"

        return when (head) {
            "ACTIVE" -> Snapshot(
                status = Status.ACTIVE,
                node = node,
                pdValue = pdValue,
                standaloneActive = standalone,
                tookOverStandalone = tookOver,
                replugHint = replug,
            )
            "INACTIVE" -> Snapshot(
                status = Status.INACTIVE,
                node = node,
                pdValue = pdValue,
                standaloneActive = standalone,
            )
            "INACTIVE_STALE" -> Snapshot(
                status = Status.INACTIVE_STALE,
                node = node,
                pdValue = pdValue,
                standaloneActive = standalone,
            )
            "CONFLICT_STANDALONE" -> Snapshot(
                status = Status.CONFLICT_STANDALONE,
                node = node,
                pdValue = pdValue,
                standaloneActive = true,
            )
            "UNSUPPORTED" -> Snapshot(
                status = Status.UNSUPPORTED,
                node = node,
                pdValue = pdValue,
                standaloneActive = standalone,
            )
            "MODULE_MISSING" -> Snapshot(Status.MODULE_MISSING)
            "ERROR" -> {
                val reason = fields["reason"] ?: "exit_$exitCode"
                if (reason == "binary_missing") {
                    Snapshot(Status.MODULE_MISSING, errorReason = reason)
                } else {
                    Snapshot(Status.ERROR, errorReason = reason)
                }
            }
            else -> Snapshot(Status.ERROR, errorReason = "unparseable")
        }
    }
}
