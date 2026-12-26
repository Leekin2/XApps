package io.github.leekin2.xapps

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import io.github.leekin2.xapps.common.DeviceCapabilities
import io.github.leekin2.xgoogle.CompanionInstaller
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.SystemCompatibility
import io.github.leekin2.xsecurity.Features
import io.github.libxposed.service.XposedService
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * Exports and restores every XApps remote preference group (hub switches, XGoogle, XSecurity + XAod,
 * and XNotify) as one lossless, human-readable JSON file.
 */
internal object ConfigBackup {
    private const val TAG = "XApps"
    private const val FORMAT = "xapps-backup"
    private const val VERSION = 1
    private const val MAX_BACKUP_BYTES = 4 * 1024 * 1024
    private const val MAX_ENTRIES_PER_GROUP = 512
    private const val MAX_TOTAL_ENTRIES = 1024
    private const val MAX_STRING_LENGTH = 4096
    private const val MAX_SET_SIZE = 512
    private const val MAX_SET_ITEM_LENGTH = 256
    private const val WALLET_PACKAGE = "com.google.android.apps.walletnfcrel"
    private val GROUPS = listOf(Parts.GROUP, "xgoogle", "xsecurity", "settings")
    /**
     * Device-local state keys that must not be exported or overwritten from another device's backup.
     * Live Caption works only with the app copies its switch stages in this device's module.
     */
    private val DEVICE_LOCAL_XGOOGLE_KEYS = setOf("companion_ready", FeaturePolicy.LIVE_CAPTION)

    private enum class ExpectedType { BOOL, INT, STRING, STRING_SET }

    private val XAPPS_SCHEMA: Map<String, ExpectedType> = mapOf(
        Parts.GOOGLE to ExpectedType.BOOL,
        Parts.SECURITY to ExpectedType.BOOL,
        Parts.NOTIFY to ExpectedType.BOOL,
        Parts.AOD to ExpectedType.BOOL,
    )

    private val XGOOGLE_SCHEMA: Map<String, ExpectedType> = setOf(
        FeaturePolicy.NAVIGATION,
        FeaturePolicy.GMS,
        FeaturePolicy.GOOGLE_ENTRY,
        FeaturePolicy.SEARCH_BAR,
        FeaturePolicy.HEY_GOOGLE,
        FeaturePolicy.HEY_GOOGLE_DSP,
        FeaturePolicy.LENS,
        FeaturePolicy.WALLET,
        FeaturePolicy.QUICK_ENTRIES,
        FeaturePolicy.LIVE_TRANSLATE,
        FeaturePolicy.CIRCLE_VIBRATE,
        FeaturePolicy.CAMERA_LENS,
        FeaturePolicy.CIRCLE_LONG_PRESS,
        FeaturePolicy.CIRCLE_SIDE_HOLD,
        FeaturePolicy.CIRCLE_DOUBLE_TAP,
        FeaturePolicy.TIMELINE,
        FeaturePolicy.PASSKEY,
        FeaturePolicy.PHOTOS_UNLIMITED,
        FeaturePolicy.PHOTOS_DCIM,
        FeaturePolicy.POWER_KEY,
        FeaturePolicy.LOCATION,
        FeaturePolicy.GOOGLE_TTS,
    ).associateWith { ExpectedType.BOOL }

    private val XSECURITY_SCHEMA: Map<String, ExpectedType> = buildMap {
        for (key in Features.ALL) put(key, ExpectedType.BOOL)
        put(Features.AOD_KITS_ON_AOD, ExpectedType.BOOL)
        put(Features.AOD_KITS_HIDE_NOTIF, ExpectedType.BOOL)
        put(Features.AOD_KITS_SQUARE, ExpectedType.BOOL)
        put("enhanced_keyboard_compact", ExpectedType.BOOL)
        put("defaults_materialized", ExpectedType.BOOL)
        put(Features.CHARGE_LIMIT_PERCENT, ExpectedType.INT)
        put(Features.VIDEO_HEADSUP_MODE, ExpectedType.INT)
        put(Features.AOD_TIMEOUT_SECONDS, ExpectedType.INT)
        put(Features.AOD_BATTERY_CUTOFF_PERCENT, ExpectedType.INT)
        put(Features.AOD_GLOW_COLOR, ExpectedType.INT)
        put(Features.AOD_CHARGING_POS, ExpectedType.INT)
        put(Features.AOD_PERF_LEVEL, ExpectedType.INT)
        put(Features.AOD_SCREEN_STATE_VALUE, ExpectedType.INT)
        put(Features.AOD_NOW_PLAYING_STYLE, ExpectedType.INT)
        put(Features.AOD_BURNIN_SECONDS, ExpectedType.INT)
        put(Features.AOD_KITS_Y, ExpectedType.INT)
        put(Features.AOD_KITS_GRID, ExpectedType.STRING)
        put(Features.AOD_KITS_CELLS, ExpectedType.STRING)
        put(Features.AOD_KITS_STYLES, ExpectedType.STRING)
        put(Features.CLIPBOARD_APPS, ExpectedType.STRING_SET)
        put(Features.AOD_KIT_LIST, ExpectedType.STRING_SET)
    }

    private val XNOTIFY_SCHEMA: Map<String, ExpectedType> = mapOf(
        "forward" to ExpectedType.BOOL,
        "reply" to ExpectedType.BOOL,
        "music_spectrum" to ExpectedType.BOOL,
        "charge_island" to ExpectedType.BOOL,
        "clear_particles" to ExpectedType.BOOL,
        "round_clear" to ExpectedType.BOOL,
        "custom_carrier" to ExpectedType.BOOL,
        "carrier_text" to ExpectedType.STRING,
    )

    internal fun schemaKeys(group: String): Set<String> = when (group) {
        Parts.GROUP -> XAPPS_SCHEMA.keys
        "xgoogle" -> XGOOGLE_SCHEMA.keys
        "xsecurity" -> XSECURITY_SCHEMA.keys
        "settings" -> XNOTIFY_SCHEMA.keys
        else -> emptySet()
    }

    private fun expectedType(group: String, key: String): ExpectedType? = when (group) {
        Parts.GROUP -> XAPPS_SCHEMA[key]
        "xgoogle" -> XGOOGLE_SCHEMA[key]
        "xsecurity" -> XSECURITY_SCHEMA[key]
        "settings" -> XNOTIFY_SCHEMA[key]
        else -> null
    }

    private fun isValidIntRange(group: String, key: String, value: Int): Boolean {
        if (group != "xsecurity") return true
        return when (key) {
            Features.CHARGE_LIMIT_PERCENT -> value in 50..100
            Features.VIDEO_HEADSUP_MODE -> value in 0..2
            Features.AOD_TIMEOUT_SECONDS -> value in 1..86_400
            Features.AOD_BATTERY_CUTOFF_PERCENT -> value in 0..100
            Features.AOD_GLOW_COLOR -> value in 0..9
            Features.AOD_CHARGING_POS -> value in 0..1000
            Features.AOD_PERF_LEVEL -> value in 1..3
            Features.AOD_SCREEN_STATE_VALUE -> value in 1..4
            Features.AOD_NOW_PLAYING_STYLE -> value in 0..2
            Features.AOD_BURNIN_SECONDS -> value in 1..3600
            Features.AOD_KITS_Y -> value in 0..900
            else -> true
        }
    }

    private fun matchesExpected(group: String, key: String, value: TypedValue, expected: ExpectedType): Boolean = when (expected) {
        ExpectedType.BOOL -> value is TypedValue.BoolVal
        ExpectedType.INT -> value is TypedValue.IntVal && isValidIntRange(group, key, value.value)
        ExpectedType.STRING -> value is TypedValue.StringVal && value.value.length <= MAX_STRING_LENGTH
        ExpectedType.STRING_SET -> value is TypedValue.StringSetVal
            && value.value.size <= MAX_SET_SIZE
            && value.value.all { it.length <= MAX_SET_ITEM_LENGTH }
    }

    data class Result(val groups: Int, val entries: Int, val skippedUnsupportedCount: Int = 0)

    private sealed interface TypedValue {
        data class BoolVal(val value: Boolean) : TypedValue
        data class IntVal(val value: Int) : TypedValue
        data class LongVal(val value: Long) : TypedValue
        data class FloatVal(val value: Float) : TypedValue
        data class StringVal(val value: String) : TypedValue
        data class StringSetVal(val value: Set<String>) : TypedValue
    }

    fun defaultFileName(): String {
        val stamp = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
        return "xapps-backup-$stamp.json"
    }

    fun readBoundedUtf8(input: InputStream, maxBytes: Int = MAX_BACKUP_BYTES): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw IllegalArgumentException("Backup file exceeds maximum size")
            }
            out.write(buf, 0, read)
        }
        return out.toString(Charsets.UTF_8.name()).removePrefix("\uFEFF")
    }

    fun exportJson(service: XposedService): Pair<String, Result> =
        exportJson { name -> service.getRemotePreferences(name) }

    internal fun exportJson(prefsProvider: (String) -> SharedPreferences?): Pair<String, Result> {
        val root = JSONObject()
        root.put("format", FORMAT)
        root.put("version", VERSION)
        root.put("appVersion", BuildConfig.VERSION_NAME)
        root.put("exportedAt", LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS)
            .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME))

        val groupsObj = JSONObject()
        var groupCount = 0
        var entryCount = 0
        for (name in GROUPS) {
            val prefs: SharedPreferences? = prefsProvider(name)
            if (prefs == null) throw IOException("Remote preferences unavailable for $name")
            val all = prefs.all.orEmpty()
            val groupJson = JSONObject()
            for (key in all.keys.filterNotNull().sorted()) {
                if (name == "xgoogle" && key in DEVICE_LOCAL_XGOOGLE_KEYS) continue
                val encoded = encodeValue(all[key]) ?: continue
                groupJson.put(key, encoded)
                entryCount++
            }
            groupsObj.put(name, groupJson)
            groupCount++
        }
        if (groupCount == 0) throw IOException("No preference groups exported")
        root.put("groups", groupsObj)
        return root.toString(2) to Result(groupCount, entryCount)
    }

    fun importJson(service: XposedService, raw: String, context: Context? = null): Result =
        importJson(
            prefsProvider = { name -> service.getRemotePreferences(name) },
            raw = raw,
            context = context,
            postRestore = { targets -> applyPostRestoreEffects(service, targets) },
        )

    internal fun importJson(
        prefsProvider: (String) -> SharedPreferences?,
        raw: String,
        context: Context? = null,
        postRestore: ((Map<String, SharedPreferences>) -> Unit)? = null,
    ): Result {
        // Phase 1: Parse and validate every entry against known schemas and entry limits.
        val normalizedRaw = raw.removePrefix("\uFEFF")
        val root = try {
            JSONObject(normalizedRaw)
        } catch (e: Throwable) {
            throw IllegalArgumentException("Malformed backup JSON", e)
        }
        require(root.optString("format") == FORMAT) { "Invalid backup file" }
        val version = root.opt("version")
        val versionOk = (version is Int && version == VERSION) || (version is Long && version == VERSION.toLong())
        require(versionOk) { "Unsupported backup version: $version" }
        val groupsObj = root.optJSONObject("groups") ?: throw IllegalArgumentException("Missing groups")

        val parsed = LinkedHashMap<String, List<Pair<String, TypedValue>>>()
        var totalEntries = 0
        var skippedUnsupportedCount = 0
        var inspectedEntries = 0
        for (name in GROUPS) {
            if (!groupsObj.has(name)) continue
            val groupJson = groupsObj.opt(name) as? JSONObject
                ?: throw IllegalArgumentException("Invalid group object: $name")
            require(groupJson.length() <= MAX_ENTRIES_PER_GROUP) {
                "Backup group '$name' exceeds maximum entry count"
            }
            val entries = ArrayList<Pair<String, TypedValue>>(groupJson.length())
            var malformedInGroup = 0
            var unknownInGroup = 0
            val keys = groupJson.keys()
            while (keys.hasNext()) {
                inspectedEntries++
                require(inspectedEntries <= MAX_TOTAL_ENTRIES) {
                    "Backup exceeds maximum entry count"
                }
                val key = keys.next()
                if (name == "xgoogle" && key in DEVICE_LOCAL_XGOOGLE_KEYS) continue
                val expected = expectedType(name, key)
                if (expected == null) {
                    unknownInGroup++
                    Log.w(TAG, "Skipping unknown backup entry: $name.$key")
                    continue
                }
                val item = groupJson.opt(key) as? JSONObject
                if (item == null) {
                    malformedInGroup++
                    Log.w(TAG, "Skipping malformed backup entry: $name.$key")
                    continue
                }
                val value = runCatching { parseValue(name, key, item) }.getOrNull()
                if (value == null || !matchesExpected(name, key, value, expected)) {
                    malformedInGroup++
                    Log.w(TAG, "Skipping wrongly typed backup entry: $name.$key")
                    continue
                }
                if (value is TypedValue.BoolVal && value.value && !isSupportedEntry(context, name, key)) {
                    Log.i(TAG, "Disabling unsupported backup entry for this device: $name.$key")
                    entries.add(key to TypedValue.BoolVal(false))
                    skippedUnsupportedCount++
                    continue
                }
                entries.add(key to value)
                totalEntries++
            }
            // Never clear and wipe a preference group when its backup section had entries but every
            // entry was corrupted/malformed or unrecognized.
            require(!(groupJson.length() > 0 && entries.isEmpty() && (malformedInGroup > 0 || unknownInGroup > 0))) {
                "Backup group '$name' contains only malformed or unrecognized entries"
            }
            parsed[name] = entries
        }
        require(parsed.isNotEmpty()) { "Backup contains no recognized preference groups" }

        // Phase 2: Acquire all remote SharedPreferences handles and snapshot current state for rollback.
        val targets = LinkedHashMap<String, SharedPreferences>(parsed.size)
        val snapshots = LinkedHashMap<String, Map<String, Any?>>(parsed.size)
        for (name in parsed.keys) {
            val prefs: SharedPreferences? = prefsProvider(name)
            if (prefs == null) throw IOException("Remote preferences unavailable for $name")
            targets[name] = prefs
            snapshots[name] = HashMap(prefs.all.orEmpty())
        }

        // Phase 3: Commit each group, rolling back earlier (and any partially mutated) groups on failure.
        val attempted = ArrayList<String>(parsed.size)
        try {
            for ((name, entries) in parsed) {
                val prefs = targets.getValue(name)
                val prev = snapshots.getValue(name)
                attempted.add(name)
                val editor = prefs.edit().clear()
                for ((key, value) in entries) {
                    if (name == "xgoogle" && key in DEVICE_LOCAL_XGOOGLE_KEYS) continue
                    applyTypedValue(editor, key, value)
                }
                if (name == "xgoogle") {
                    for (localKey in DEVICE_LOCAL_XGOOGLE_KEYS) {
                        val existing = prev[localKey]
                        if (existing is Boolean) editor.putBoolean(localKey, existing)
                    }
                }
                if (!editor.commit()) {
                    throw IOException("Failed to commit preference group: $name")
                }
            }
        } catch (failure: Throwable) {
            for (name in attempted) {
                try {
                    val prefs = targets.getValue(name)
                    val editor = prefs.edit().clear()
                    writeRawMap(editor, snapshots.getValue(name))
                    editor.commit()
                } catch (_: Throwable) {}
            }
            throw failure
        }

        // Phase 4: Best-effort post-restore sync (never rolls back an already-committed restore).
        if (postRestore != null) {
            try {
                postRestore(targets)
            } catch (_: Throwable) {}
        }
        return Result(parsed.size, totalEntries, skippedUnsupportedCount)
    }

    private fun isSupportedEntry(context: Context?, group: String, key: String): Boolean {
        if (!DeviceCapabilities.isTablet()) return true
        return when (group) {
            // XAod also hosts lock screen editor & lock kits on LCD tablets; OLED-only keys are
            // filtered individually under "xsecurity".
            Parts.GROUP -> true
            "xsecurity" -> DeviceCapabilities.isFeatureSupported(context, DeviceCapabilities.MODULE_XSECURITY, key)
            "xgoogle" -> DeviceCapabilities.isFeatureSupported(context, DeviceCapabilities.MODULE_XGOOGLE, key)
            "settings" -> DeviceCapabilities.isFeatureSupported(context, DeviceCapabilities.MODULE_XNOTIFY, key)
            else -> true
        }
    }

    internal data class HyperOsRestoreActions(
        val removeWalletScope: Boolean,
        val applyHyperOs: Boolean,
        val powerOn: Boolean,
        val navOn: Boolean,
        val walletOn: Boolean,
        val dspOn: Boolean,
    )

    internal fun resolvePostRestoreActions(
        googleEnabled: Boolean,
        xgooglePrefs: SharedPreferences?,
        isHyperOs: Boolean,
    ): HyperOsRestoreActions {
        if (!googleEnabled) {
            return HyperOsRestoreActions(
                removeWalletScope = true,
                applyHyperOs = isHyperOs,
                powerOn = false,
                navOn = false,
                walletOn = false,
                dspOn = false,
            )
        }
        if (xgooglePrefs == null) {
            return HyperOsRestoreActions(
                removeWalletScope = false,
                applyHyperOs = false,
                powerOn = false,
                navOn = false,
                walletOn = false,
                dspOn = false,
            )
        }
        val walletOn = runCatching {
            xgooglePrefs.getBoolean(FeaturePolicy.WALLET, FeaturePolicy.defaultValue(FeaturePolicy.WALLET))
        }.getOrDefault(FeaturePolicy.defaultValue(FeaturePolicy.WALLET))
        val powerOn = runCatching {
            xgooglePrefs.getBoolean(FeaturePolicy.POWER_KEY, FeaturePolicy.defaultValue(FeaturePolicy.POWER_KEY))
        }.getOrDefault(FeaturePolicy.defaultValue(FeaturePolicy.POWER_KEY))
        val navOn = runCatching {
            xgooglePrefs.getBoolean(FeaturePolicy.NAVIGATION, FeaturePolicy.defaultValue(FeaturePolicy.NAVIGATION))
        }.getOrDefault(FeaturePolicy.defaultValue(FeaturePolicy.NAVIGATION))
        val dspOn = runCatching {
            xgooglePrefs.getBoolean(FeaturePolicy.HEY_GOOGLE_DSP, FeaturePolicy.defaultValue(FeaturePolicy.HEY_GOOGLE_DSP))
        }.getOrDefault(FeaturePolicy.defaultValue(FeaturePolicy.HEY_GOOGLE_DSP))
        return HyperOsRestoreActions(
            removeWalletScope = !walletOn,
            applyHyperOs = isHyperOs,
            powerOn = powerOn,
            navOn = navOn,
            walletOn = walletOn,
            dspOn = dspOn,
        )
    }

    private fun applyPostRestoreEffects(service: XposedService, targets: Map<String, SharedPreferences>) {
        val xappsPrefs = targets[Parts.GROUP]
            ?: runCatching { service.getRemotePreferences(Parts.GROUP) }.getOrNull()
        val googleEnabled = runCatching {
            xappsPrefs?.getBoolean(Parts.GOOGLE, true) ?: true
        }.getOrDefault(true)
        val actions = resolvePostRestoreActions(googleEnabled, targets["xgoogle"], SystemCompatibility.isHyperOs())
        if (actions.removeWalletScope) {
            try {
                if (service.scope.contains(WALLET_PACKAGE)) {
                    service.removeScope(listOf(WALLET_PACKAGE))
                }
            } catch (_: Throwable) {}
        }
        applyHyperOsChoices(actions)
    }

    /**
     * The companion module routes the power key, the nav handle, the wallet double press and hardware
     * "Hey Google" by itself at every boot, so the Google part's own switch has to reach it as well.
     * Needs root and blocks; never call it on the main thread.
     */
    fun applyGooglePart(context: Context, service: XposedService, enabled: Boolean) {
        if (!SystemCompatibility.isHyperOs()) return
        // Without the companion these keys are the user's own HyperOS choices.
        val companion = runCatching { CompanionInstaller.check(context) }.getOrNull()
        if (companion == null || companion == "MISSING") return
        val xgoogle = if (enabled) runCatching { service.getRemotePreferences("xgoogle") }.getOrNull() else null
        applyHyperOsChoices(resolvePostRestoreActions(enabled, xgoogle, isHyperOs = true))
    }

    private fun applyHyperOsChoices(actions: HyperOsRestoreActions) {
        if (!actions.applyHyperOs) return
        try { CompanionInstaller.applyHyperOsPowerKey(actions.powerOn) } catch (_: Throwable) {}
        try { CompanionInstaller.applyHyperOsNavigationKey(actions.navOn) } catch (_: Throwable) {}
        try { CompanionInstaller.applyHyperOsWalletPower(actions.walletOn) } catch (_: Throwable) {}
        try { CompanionInstaller.applyHyperOsHotwordDsp(actions.dspOn) } catch (_: Throwable) {}
    }

    private fun encodeValue(value: Any?): JSONObject? {
        val obj = JSONObject()
        when (value) {
            is Boolean -> { obj.put("t", "b"); obj.put("v", value) }
            is Int -> { obj.put("t", "i"); obj.put("v", value) }
            is Long -> { obj.put("t", "l"); obj.put("v", value) }
            is Float -> {
                if (!value.isFinite()) return null
                obj.put("t", "f")
                obj.put("v", value.toDouble())
            }
            is String -> { obj.put("t", "s"); obj.put("v", value) }
            is Set<*> -> {
                val arr = JSONArray()
                value.filterIsInstance<String>().sorted().forEach(arr::put)
                obj.put("t", "ss")
                obj.put("v", arr)
            }
            else -> return null
        }
        return obj
    }

    private fun parseValue(group: String, key: String, item: JSONObject): TypedValue {
        val type = item.opt("t") as? String
            ?: throw IllegalArgumentException("Missing type for $group.$key")
        if (!item.has("v")) throw IllegalArgumentException("Missing value for $group.$key")
        val raw = item.get("v")
        return when (type) {
            "b" -> TypedValue.BoolVal(raw as? Boolean
                ?: throw IllegalArgumentException("Expected boolean for $group.$key"))
            "i" -> when (raw) {
                is Int -> TypedValue.IntVal(raw)
                is Long -> {
                    require(raw in Int.MIN_VALUE..Int.MAX_VALUE) { "Int out of range for $group.$key" }
                    TypedValue.IntVal(raw.toInt())
                }
                else -> throw IllegalArgumentException("Expected int for $group.$key")
            }
            "l" -> when (raw) {
                is Int -> TypedValue.LongVal(raw.toLong())
                is Long -> TypedValue.LongVal(raw)
                else -> throw IllegalArgumentException("Expected long for $group.$key")
            }
            "f" -> {
                val num = raw as? Number
                    ?: throw IllegalArgumentException("Expected float for $group.$key")
                val d = num.toDouble()
                require(d.isFinite()) { "Non-finite float for $group.$key" }
                val f = d.toFloat()
                require(f.isFinite()) { "Float overflow for $group.$key" }
                TypedValue.FloatVal(f)
            }
            "s" -> TypedValue.StringVal(raw as? String
                ?: throw IllegalArgumentException("Expected string for $group.$key"))
            "ss" -> {
                val arr = raw as? JSONArray
                    ?: throw IllegalArgumentException("Expected string array for $group.$key")
                val set = LinkedHashSet<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val elem = arr.get(i) as? String
                        ?: throw IllegalArgumentException("Non-string element in set $group.$key")
                    set.add(elem)
                }
                TypedValue.StringSetVal(set)
            }
            else -> throw IllegalArgumentException("Unknown type '$type' for $group.$key")
        }
    }

    private fun applyTypedValue(editor: SharedPreferences.Editor, key: String, value: TypedValue) {
        when (value) {
            is TypedValue.BoolVal -> editor.putBoolean(key, value.value)
            is TypedValue.IntVal -> editor.putInt(key, value.value)
            is TypedValue.LongVal -> editor.putLong(key, value.value)
            is TypedValue.FloatVal -> editor.putFloat(key, value.value)
            is TypedValue.StringVal -> editor.putString(key, value.value)
            is TypedValue.StringSetVal -> editor.putStringSet(key, LinkedHashSet(value.value))
        }
    }

    private fun writeRawMap(editor: SharedPreferences.Editor, values: Map<String, Any?>) {
        for ((key, value) in values) {
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toCollection(LinkedHashSet()))
            }
        }
    }
}
