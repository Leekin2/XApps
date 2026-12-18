package io.github.leekin2.xgoogle.migration

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.leekin2.xapps.common.DeviceCapabilities
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.WalletPowerPolicy
import io.github.leekin2.xgoogle.migration.compat.ModernHookBridge as XposedBridge
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook as XC_MethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect as XposedHelpers
import io.github.leekin2.xgoogle.migration.AssistantRuntime.log
import io.github.leekin2.xgoogle.migration.AssistantRuntime.installedHooks

/**
 * HyperOS lock screen shortcuts: XGoogle publishes its entries through the
 * "miui_keyguard_shortcuts" meta-data; this admits them past the picker's white list.
 * HyperOS stores the user's picks by package and tag, so these names must not change.
 * The shortcut code ships in com.miui.aod and is also loaded into SystemUI, which
 * clears any saved shortcut that is not white-listed.
 */
internal object KeyguardShortcutHooks {
    const val AOD_PACKAGE = "com.miui.aod"
    private const val XAPPS_PACKAGE = "io.github.leekin2.xapps"
    private const val DATA_UTILS = "com.miui.keyguard.shortcuts.utils.DataUtils"
    private const val WALLET_TAG = "xgoogle_wallet"
    private val TAGS = listOf("xgoogle_assistant", "xgoogle_lens", WALLET_TAG, "xgoogle_home")
    private val FULL_TAGS = TAGS.map { "$XAPPS_PACKAGE-$it" }
    internal val FULL_WALLET_TAG = "$XAPPS_PACKAGE-$WALLET_TAG"

    internal fun shouldIncludeWalletShortcut(context: Context?): Boolean {
        if (!DeviceCapabilities.isTablet()) return true
        return DeviceCapabilities.hasNfcHce(context) ||
            DeviceCapabilities.isPackageInstalled(context, WalletPowerPolicy.WALLET_PACKAGE)
    }

    internal fun allowedFullTags(includeWallet: Boolean): List<String> =
        if (includeWallet) FULL_TAGS else FULL_TAGS.filterNot { it == FULL_WALLET_TAG }

    internal fun allowedFullTags(context: Context?): List<String> =
        allowedFullTags(shouldIncludeWalletShortcut(context))

    /** com.miui.aod: the shortcut classes are in the app's own loader. */
    fun install(classLoader: ClassLoader) {
        hookWhiteList(classLoader)
    }

    private const val HOME_PANEL = "com.google.android.apps.chromecast.app/.systemcontrol.panel.GoogleHomePanelActivity"
    private val HOME_PANEL_COMPONENT by lazy { android.content.ComponentName.unflattenFromString(HOME_PANEL) }
    private val atmGetServiceMethod: java.lang.reflect.Method by lazy {
        Class.forName("android.app.ActivityTaskManager").getMethod("getService")
    }
    @Volatile
    private var atmRemoveTaskMethod: java.lang.reflect.Method? = null
    private val getStringForUserMethod: java.lang.reflect.Method? by lazy {
        runCatching {
            android.provider.Settings.Secure::class.java.getMethod(
                "getStringForUser",
                android.content.ContentResolver::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
    }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * The Home controls shortcut opens Google Home's panel over the lock screen, and HyperOS leaves
     * it open, so it is back over the lock screen the next time the phone wakes. Close it when the
     * screen goes off, as Pixel's controls do.
     */
    private fun closeHomePanelOnScreenOff() {
        val key = "keyguard-shortcuts:home-panel"
        if (!installedHooks.add(key)) return
        AssistantRuntime.runWithApplication(
            handler = mainHandler,
            action = { context ->
                val appContext = context.applicationContext ?: context
                appContext.registerReceiver(
                    object : android.content.BroadcastReceiver() {
                        override fun onReceive(c: android.content.Context, intent: android.content.Intent) {
                            if (intent.action != android.content.Intent.ACTION_SCREEN_OFF) return
                            if (!LspConfig.isEnabled(FeaturePolicy.QUICK_ENTRIES)) return
                            val targetContext = c.applicationContext ?: c
                            // Offload ActivityManager / ActivityTaskManager binder IPCs off SystemUI main thread.
                            AssistantRuntime.bgHandler.post {
                                runCatching {
                                    val panel = HOME_PANEL_COMPONENT ?: return@runCatching
                                    val am = targetContext.getSystemService(android.app.ActivityManager::class.java) ?: return@runCatching
                                    @Suppress("DEPRECATION")
                                    val tasks = am.getRunningTasks(10).orEmpty()
                                    if (tasks.none { it.topActivity == panel || it.baseActivity == panel }) return@runCatching
                                    val service = atmGetServiceMethod.invoke(null) ?: return@runCatching
                                    val cached = atmRemoveTaskMethod
                                    val remove = if (cached != null && cached.declaringClass.isInstance(service)) {
                                        cached
                                    } else {
                                        service.javaClass
                                            .getMethod("removeTask", Int::class.javaPrimitiveType)
                                            .also { atmRemoveTaskMethod = it }
                                    }
                                    for (task in tasks) {
                                        if (task.topActivity == panel || task.baseActivity == panel) {
                                            remove.invoke(service, task.taskId)
                                        }
                                    }
                                }.onFailure { log("Google Home panel not closed", it) }
                            }
                        }
                    },
                    android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF),
                    android.content.Context.RECEIVER_NOT_EXPORTED,
                )
            },
            onFailure = {
                installedHooks.remove(key)
                log("Failed to watch the screen for the Home panel", it)
            },
        )
    }

    /**
     * At boot SystemUI can check the saved shortcuts against its white list before XGoogle has
     * added its entries to it, and then resets them to none. Keep a saved XGoogle shortcut when
     * SystemUI tries to blank it; changes made in the shortcut picker (another process) still apply.
     */
    private fun keepShortcutsAtBoot() {
        val key = "keyguard-shortcuts:keep-at-boot"
        if (!installedHooks.add(key)) return
        runCatching {
            val put = android.provider.Settings.Secure::class.java.getMethod("putStringForUser",
                android.content.ContentResolver::class.java, String::class.java, String::class.java, Int::class.javaPrimitiveType)
            XposedBridge.hookMethod(put, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val name = param.args.getOrNull(1) as? String ?: return
                    if (name != "keyguard_shortcut_left" && name != "keyguard_shortcut_right") return
                    if (!LspConfig.isEnabled(FeaturePolicy.QUICK_ENTRIES)) return
                    val value = param.args.getOrNull(2) as? String
                    if (value != null && value.contains("packageName")) return
                    val resolver = param.args.getOrNull(0) as? android.content.ContentResolver ?: return
                    val userId = param.args.getOrNull(3) as? Int
                    val saved = (if (userId != null) {
                        runCatching { getStringForUserMethod?.invoke(null, resolver, name, userId) as? String }.getOrNull()
                    } else null) ?: runCatching {
                        android.provider.Settings.Secure.getString(resolver, name)
                    }.getOrNull() ?: return
                    if (!saved.contains(XAPPS_PACKAGE)) return
                    val app = AssistantRuntime.currentApplication()
                    if (saved.contains(WALLET_TAG) && app != null && !shouldIncludeWalletShortcut(app)) return
                    log("Kept the XGoogle lock screen shortcut ($name) that SystemUI tried to reset")
                    param.result = true
                }
            })
        }.onFailure { installedHooks.remove(key); log("Failed to keep lock screen shortcuts at boot", it) }
    }

    /** SystemUI: catch the loader created for MIUIAod.apk (both system and updated /data/app paths). */
    fun installInSystemUi(systemUiLoader: ClassLoader? = null) {
        closeHomePanelOnScreenOff()
        keepShortcutsAtBoot()
        if (systemUiLoader != null) {
            for (cached in QuickShareTileHooks.collectCachedPluginLoaders(systemUiLoader)) {
                if (XposedHelpers.findClassIfExists(DATA_UTILS, cached) != null) {
                    hookWhiteList(cached)
                }
            }
        }
        val key = "keyguard-shortcuts:aod-loader"
        if (!installedHooks.add(key)) return
        runCatching {
            XposedBridge.hookAllConstructors(
                dalvik.system.BaseDexClassLoader::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null) return
                        val dexPath = param.args.firstOrNull() as? String ?: return
                        if (!dexPath.contains("MIUIAod", ignoreCase = true) &&
                            !dexPath.contains(AOD_PACKAGE, ignoreCase = true)
                        ) return
                        val loader = param.thisObject as? ClassLoader ?: return
                        hookWhiteList(loader)
                    }
                },
            )
        }.onFailure {
            installedHooks.remove(key)
            log("Failed to watch for the HyperOS lock screen shortcut loader", it)
        }
    }

    private fun hookWhiteList(classLoader: ClassLoader) {
        val cls = XposedHelpers.findClassIfExists(DATA_UTILS, classLoader) ?: return
        val key = "keyguard-shortcuts:white-list@${System.identityHashCode(cls.classLoader)}"
        if (!installedHooks.add(key)) return
        runCatching {
            val handles = XposedBridge.hookAllMethods(
                cls,
                "loadWhiteItems",
                object : XC_MethodHook() {
                    @Suppress("UNCHECKED_CAST")
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null) return
                        if (!LspConfig.isEnabled(FeaturePolicy.QUICK_ENTRIES)) return
                        val items = param.result as? List<*> ?: return
                        val context = param.args.firstOrNull { it is Context } as? Context
                            ?: AssistantRuntime.currentApplication()
                        val allowedTags = allowedFullTags(context)
                        if (allowedTags.all(items::contains)) return
                        if (items is MutableList<*>) {
                            val mutable = items as MutableList<Any?>
                            val mutated = runCatching {
                                allowedTags.filterNot(mutable::contains).forEach(mutable::add)
                            }.isSuccess
                            if (mutated) return
                        }
                        val copy = ArrayList<Any?>(items.size + allowedTags.size)
                        copy.addAll(items)
                        allowedTags.filterNot(copy::contains).forEach(copy::add)
                        param.result = copy
                    }
                },
            )
            check(handles.isNotEmpty()) { "${cls.name}.loadWhiteItems was not found" }
            log("Admitted XGoogle entries to the HyperOS lock screen shortcut list")
        }.onFailure {
            installedHooks.remove(key)
            log("Failed to admit XGoogle lock screen shortcuts", it)
        }
    }
}
