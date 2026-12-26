package io.github.leekin2.xgoogle.migration

import android.content.Intent
import io.github.leekin2.xapps.common.PluginLoaders
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.migration.compat.ModernHookBridge as XposedBridge
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook as XC_MethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect as XposedHelpers
import io.github.leekin2.xgoogle.migration.AssistantRuntime.installedHooks
import io.github.leekin2.xgoogle.migration.AssistantRuntime.log

/**
 * HyperOS leaves Google's Quick Share tile out of the control center on the China ROM
 * (IS_INTERNATIONAL_BUILD): the control center plugin leaves it out of the edit list, and
 * SystemUI never creates a stored one. With the GMS restriction removed Quick Share works,
 * so offer its tile as the global ROM does.
 */
internal object QuickShareTileHooks {
    private const val SPEC = "custom(com.google.android.gms/.nearby.sharing.SharingTileService)"
    private const val PLUGIN = "miui.systemui.plugin"
    private const val TILE_QUERY_COMPANION = "miui.systemui.controlcenter.qs.customize.TileQueryHelper\$Companion"
    private const val PLUGIN_INJECTOR = "com.miui.systemui.plugin.PluginInstanceInjector"
    private val PLUGIN_FACTORY_DEOPT_CALLERS = setOf("createClassLoader", "createPlugin", "createPluginContext")

    fun install(loader: ClassLoader) {
        if (!installedHooks.add("quick-share-tile")) return
        val creationOk = runCatching { hookCreation(loader) }
            .onFailure { log("Quick Share tile not created on the China ROM", it) }.isSuccess
        val pluginOk = runCatching { hookPluginLoader(loader) }
            .onFailure { log("Control center plugin loader not found", it) }.isSuccess
        if (!creationOk && !pluginOk) installedHooks.remove("quick-share-tile")
    }

    /** The stored tile: create it where HyperOS returns null for it. */
    private fun hookCreation(loader: ClassLoader) {
        val impl = XposedHelpers.findClass("com.android.systemui.qs.pipeline.domain.interactor.CurrentTilesInteractorImpl", loader)
        val tileSpec = XposedHelpers.findClass("com.android.systemui.qs.pipeline.shared.TileSpec", loader)
        val getSpec = tileSpec.getMethod("getSpec")
        val ext = XposedHelpers.findField(impl, "interactorExt")
        val factoryField = XposedHelpers.findField(ext.type, "tileFactory")
        val createTile = factoryField.type.getMethod("createTile", String::class.java)
        val createTileSync = XposedHelpers.findMethodExact(impl, "createTileSync", arrayOf(tileSpec))
        XposedBridge.hookMethod(createTileSync, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.result != null || param.throwable != null) return
                val specObj = param.args.firstOrNull() ?: return
                if (getSpec.invoke(specObj) != SPEC || !LspConfig.isEnabled(FeaturePolicy.GMS)) return
                val target = param.thisObject ?: return
                val extObj = ext.get(target) ?: return
                val factory = factoryField.get(extObj) ?: return
                param.result = createTile.invoke(factory, SPEC)
            }
        })
        log("Quick Share tile can be created in the control center")
    }

    /** SystemUI loads the control center plugin with a class loader of its own, unseen by LSPosed. */
    private fun hookPluginLoader(loader: ClassLoader) {
        val factory = XposedHelpers.findClass(PluginLoaders.FACTORY, loader)
        val appInfo = runCatching { XposedHelpers.findField(factory, "pluginAppInfo") }.getOrNull()
            ?: runCatching { XposedHelpers.findField(factory, "mAppInfo") }.getOrNull()
        fun maybeInstall(plugin: ClassLoader?, target: Any?) {
            if (plugin == null || target == null) return
            val pkg = if (appInfo != null) {
                (appInfo.get(target) as? android.content.pm.ApplicationInfo)?.packageName
            } else {
                null
            }
            if (pkg == PLUGIN || (pkg == null && XposedHelpers.findClassIfExists(TILE_QUERY_COMPANION, plugin) != null)) {
                installPlugin(plugin)
            }
        }
        val createLoader = PluginLoaders.createClassLoader(factory)
        if (createLoader != null) {
            XposedBridge.hookMethod(createLoader, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    maybeInstall(param.result as? ClassLoader, param.thisObject)
                }
            })
            // Android 16/17 ART can inline final createClassLoader() into createPlugin / createPluginContext.
            deoptimizePluginFactoryTargets(factory).forEach { XposedBridge.deoptimize(it) }
        } else {
            val users = PluginLoaders.users(factory)
            check(users.isNotEmpty()) { "PluginFactory createClassLoader/createPlugin not found" }
            users.forEach { user ->
                XposedBridge.hookMethod(user, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        maybeInstall(PluginLoaders.ofFactory(param.thisObject), param.thisObject)
                    }
                })
            }
        }
        // Catch plugins MiuiSystemUI already loaded into sClassLoaders before this hook attached.
        for (cached in collectCachedPluginLoaders(loader)) {
            if (XposedHelpers.findClassIfExists(TILE_QUERY_COMPANION, cached) != null) {
                installPlugin(cached)
            }
        }
    }

    internal fun deoptimizePluginFactoryTargets(factoryClass: Class<*>): List<java.lang.reflect.Method> =
        factoryClass.declaredMethods.filter { it.name in PLUGIN_FACTORY_DEOPT_CALLERS }

    internal fun collectCachedPluginLoaders(systemUi: ClassLoader): List<ClassLoader> {
        val found = LinkedHashSet<ClassLoader>()
        for (name in arrayOf(PLUGIN_INJECTOR, PluginLoaders.INSTANCE)) {
            val holder = XposedHelpers.findClassIfExists(name, systemUi) ?: continue
            found.addAll(extractCachedPluginLoaders(holder, systemUi))
        }
        return found.toList()
    }

    internal fun extractCachedPluginLoaders(injectorClass: Class<*>, systemUi: ClassLoader?): List<ClassLoader> {
        val mapObj = runCatching {
            val field = injectorClass.getDeclaredField("sClassLoaders")
            field.isAccessible = true
            field.get(null)
        }.getOrNull() as? Map<*, *> ?: return emptyList()
        val found = LinkedHashSet<ClassLoader>()
        val direct = runCatching { mapObj[PLUGIN] }.getOrNull() as? ClassLoader
        if (direct != null && direct !== systemUi) found.add(direct)
        val snapshot = runCatching { ArrayList(mapObj.values) }.getOrNull() ?: return found.toList()
        for (value in snapshot) {
            if (value is ClassLoader && value !== systemUi) found.add(value)
        }
        return found.toList()
    }

    /** miui.systemui.plugin, loaded into SystemUI: its edit list leaves the tile out (filterNearby). */
    fun installPlugin(loader: ClassLoader) {
        runCatching {
            val companion = XposedHelpers.findClass(TILE_QUERY_COMPANION, loader)
            val key = "quick-share-tile-plugin@${System.identityHashCode(companion.classLoader)}"
            if (!installedHooks.add(key)) return
            runCatching {
                val filterNearby = XposedHelpers.findMethodExact(companion, "filterNearby", arrayOf(String::class.java))
                XposedBridge.hookMethod(filterNearby, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.args.firstOrNull() == SPEC && LspConfig.isEnabled(FeaturePolicy.GMS)) param.result = false
                    }
                })
                log("Quick Share tile offered in the control center edit list")
            }.onFailure { installedHooks.remove(key); throw it }
        }.onFailure { log("Quick Share tile not offered in the control center edit list", it) }
    }

    /**
     * system_server: Quick Share's "View downloads" (VIEW_DOWNLOADS) is pinned by HyperOS to its
     * download manager screen, which does not show the received files. Unpin it and offer a chooser,
     * so the File Manager (or any app the user picks) opens the Downloads folder. After HyperCeiler's
     * BypassForceDownloadui, written anew; limited to this action, as other start hooks share the path.
     */
    fun hookSystem(loader: ClassLoader) {
        if (!installedHooks.add("quick-share-downloads")) return
        runCatching {
            val controller = XposedHelpers.findClass("com.android.server.wm.ActivityStartController", loader)
            val targets = controller.declaredMethods.filter { method ->
                method.name == "startActivityInPackage" &&
                    !java.lang.reflect.Modifier.isAbstract(method.modifiers) &&
                    Intent::class.java in method.parameterTypes
            }
            check(targets.isNotEmpty()) { "ActivityStartController.startActivityInPackage was not found" }
            XposedBridge.atomic {
                targets.forEach { method ->
                    val intentIndex = method.parameterTypes.indexOf(Intent::class.java)
                    val resolvedTypeIndex = if (
                        intentIndex + 1 < method.parameterTypes.size &&
                        method.parameterTypes[intentIndex + 1] == String::class.java
                    ) intentIndex + 1 else -1
                    XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val intent = param.args.getOrNull(intentIndex) as? Intent ?: return
                            if (intent.action != VIEW_DOWNLOADS || !LspConfig.isEnabled(FeaturePolicy.GMS)) return
                            val explicitComponent = intent.component
                            if (explicitComponent != null && explicitComponent.packageName !in XIAOMI_DOWNLOAD_PACKAGES) return
                            val explicitPackage = intent.`package`
                            if (explicitPackage != null && explicitPackage !in XIAOMI_DOWNLOAD_PACKAGES) return
                            val unpinned = Intent(intent).setComponent(null).setPackage(null)
                            param.args[intentIndex] = Intent.createChooser(unpinned, null).addFlags(intent.flags)
                            if (resolvedTypeIndex >= 0 && resolvedTypeIndex < param.args.size) {
                                param.args[resolvedTypeIndex] = null
                            }
                        }
                    })
                }
            }
            log("Quick Share \"View downloads\" opens a chooser instead of the download manager")
        }.onFailure { installedHooks.remove("quick-share-downloads"); log("Quick Share downloads redirect not fixed", it) }
    }

    private const val VIEW_DOWNLOADS = "android.intent.action.VIEW_DOWNLOADS"
    private val XIAOMI_DOWNLOAD_PACKAGES = setOf(
        "com.android.providers.downloads.ui",
        "com.android.providers.downloads",
        "com.miui.downloads",
        "com.xiaomi.downloads",
    )
}
