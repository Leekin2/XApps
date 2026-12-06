package io.github.leekin2.xapps

import android.content.SharedPreferences
import io.github.leekin2.xgoogle.CompanionInstaller
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.SystemCompatibility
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
    private const val FORMAT = "xapps-backup"
    private const val VERSION = 1
    private const val MAX_BACKUP_BYTES = 4 * 1024 * 1024
    private val GROUPS = listOf(Parts.GROUP, "xgoogle", "xsecurity", "settings")
    /** Device-local state keys that must not be exported or overwritten from another device's backup. */
    private val DEVICE_LOCAL_XGOOGLE_KEYS = setOf("companion_ready")

    data class Result(val groups: Int, val entries: Int)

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
        return out.toString(Charsets.UTF_8.name())
    }

    fun exportJson(service: XposedService): Pair<String, Result> {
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
            val prefs: SharedPreferences? = service.getRemotePreferences(name)
            if (prefs == null) throw IOException("Remote preferences unavailable for $name")
            val all = prefs.all.orEmpty()
            val groupJson = JSONObject()
            for (key in all.keys.sorted()) {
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

    fun importJson(service: XposedService, raw: String): Result {
        // Phase 1: Parse and strictly validate every entry before mutating any preferences.
        val root = JSONObject(raw)
        require(root.optString("format") == FORMAT) { "Invalid backup file" }
        val version = root.opt("version")
        require(version is Int && version == VERSION) { "Unsupported backup version: $version" }
        val groupsObj = root.optJSONObject("groups") ?: throw IllegalArgumentException("Missing groups")

        val parsed = LinkedHashMap<String, List<Pair<String, TypedValue>>>()
        var totalEntries = 0
        for (name in GROUPS) {
            if (!groupsObj.has(name)) continue
            val groupJson = groupsObj.opt(name) as? JSONObject
                ?: throw IllegalArgumentException("Invalid group object: $name")
            val entries = ArrayList<Pair<String, TypedValue>>(groupJson.length())
            val keys = groupJson.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val item = groupJson.opt(key) as? JSONObject
                    ?: throw IllegalArgumentException("Invalid entry object for $name.$key")
                entries.add(key to parseValue(name, key, item))
                totalEntries++
            }
            parsed[name] = entries
        }
        require(parsed.isNotEmpty()) { "Backup contains no recognized preference groups" }

        // Phase 2: Acquire all remote SharedPreferences handles and snapshot current state for rollback.
        val targets = LinkedHashMap<String, SharedPreferences>(parsed.size)
        val snapshots = LinkedHashMap<String, Map<String, Any?>>(parsed.size)
        for (name in parsed.keys) {
            val prefs: SharedPreferences? = service.getRemotePreferences(name)
            if (prefs == null) throw IOException("Remote preferences unavailable for $name")
            targets[name] = prefs
            snapshots[name] = HashMap(prefs.all.orEmpty())
        }

        // Phase 3: Commit each group, rolling back earlier groups on failure.
        val committed = ArrayList<String>(parsed.size)
        try {
            for ((name, entries) in parsed) {
                val prefs = targets.getValue(name)
                val prev = snapshots.getValue(name)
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
                committed.add(name)
            }
            if (parsed.containsKey("xgoogle") && SystemCompatibility.isHyperOs()) {
                val xg = targets.getValue("xgoogle")
                val powerOn = xg.getBoolean(FeaturePolicy.POWER_KEY, FeaturePolicy.defaultValue(FeaturePolicy.POWER_KEY))
                val navOn = xg.getBoolean(FeaturePolicy.NAVIGATION, FeaturePolicy.defaultValue(FeaturePolicy.NAVIGATION))
                val walletOn = xg.getBoolean(FeaturePolicy.WALLET, FeaturePolicy.defaultValue(FeaturePolicy.WALLET))
                runCatching { CompanionInstaller.applyHyperOsPowerKey(powerOn) }
                runCatching { CompanionInstaller.applyHyperOsNavigationKey(navOn) }
                runCatching { CompanionInstaller.applyHyperOsWalletPower(walletOn) }
            }
        } catch (failure: Throwable) {
            for (name in committed) {
                runCatching {
                    val prefs = targets.getValue(name)
                    val editor = prefs.edit().clear()
                    writeRawMap(editor, snapshots.getValue(name))
                    editor.commit()
                }
            }
            throw failure
        }
        return Result(parsed.size, totalEntries)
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
