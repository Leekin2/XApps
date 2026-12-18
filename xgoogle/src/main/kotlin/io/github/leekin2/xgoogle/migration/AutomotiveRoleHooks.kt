package io.github.leekin2.xgoogle.migration

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Binder
import io.github.leekin2.xapps.common.DeviceCapabilities
import io.github.leekin2.xgoogle.migration.compat.ModernHookBridge as XposedBridge
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook as XC_MethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect as XposedHelpers
import io.github.leekin2.xgoogle.migration.AssistantRuntime.log
import io.github.leekin2.xgoogle.migration.AssistantRuntime.installedHooks

/**
 * The car projection role is static: only the package named by the framework's
 * config_systemAutomotiveProjection may hold it, and the HyperOS CN ROM leaves that empty.
 * Without the role Android Auto lacks the projection permissions and cannot start in the car.
 * Name Android Auto as the default holder when the ROM names none, so the role controller
 * (part of service-permission.jar in system_server) grants the role itself on boot.
 */
internal object AutomotiveRoleHooks {
    private const val ROLE = "android.app.role.SYSTEM_AUTOMOTIVE_PROJECTION"
    private const val ANDROID_AUTO = "com.google.android.projection.gearhead"

    /** Rejects XApps' bundled AndroidAutoStub APK so tablets never claim the car projection role via stub. */
    internal fun isRealAndroidAutoPackage(versionName: String?, sourceDir: String?, appFlags: Int): Boolean {
        if (versionName != null && versionName.contains("stub", ignoreCase = true)) return false
        if (sourceDir != null &&
            sourceDir.contains("AndroidAutoStub", ignoreCase = true) &&
            (appFlags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
        ) {
            return false
        }
        return true
    }

    internal fun shouldInstall(isTablet: Boolean, realAndroidAutoInstalled: Boolean): Boolean =
        !isTablet || realAndroidAutoInstalled

    internal fun shouldInstall(context: Context? = AssistantRuntime.findSystemContext()): Boolean {
        if (!DeviceCapabilities.isTablet()) return true
        return isRealAndroidAutoInstalled(context)
    }

    internal fun isRealAndroidAutoInstalled(context: Context?): Boolean {
        if (context == null) return false
        val token = Binder.clearCallingIdentity()
        return try {
            val info = runCatching { context.packageManager.getPackageInfo(ANDROID_AUTO, 0) }.getOrNull()
                ?: return false
            val appInfo = info.applicationInfo
            isRealAndroidAutoPackage(info.versionName, appInfo?.sourceDir, appInfo?.flags ?: 0)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    fun install(classLoader: ClassLoader) {
        val systemCtx = AssistantRuntime.findSystemContext()
        if (WalletPowerHooks.isPackageManagerReady(systemCtx) && !shouldInstall(systemCtx)) return
        val cls = XposedHelpers.findClassIfExists("com.android.role.controller.model.Role", classLoader) ?: return
        val key = "automotive-role:${cls.name}"
        if (!installedHooks.add(key)) return
        runCatching {
            val handles = XposedBridge.hookAllMethods(
                cls,
                "getDefaultHoldersAsUser",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null) return
                        val current = param.result as? List<*> ?: return
                        if (current.isNotEmpty()) return
                        val name = runCatching { XposedHelpers.callMethod(param.thisObject, "getName") as? String }
                            .getOrNull()
                        if (name != ROLE) return
                        val context = param.args.firstOrNull { it is Context } as? Context ?: return
                        val eligible = if (DeviceCapabilities.isTablet()) {
                            isRealAndroidAutoInstalled(context)
                        } else {
                            val token = Binder.clearCallingIdentity()
                            try {
                                runCatching { context.packageManager.getPackageInfo(ANDROID_AUTO, 0) }.isSuccess
                            } finally {
                                Binder.restoreCallingIdentity(token)
                            }
                        }
                        if (eligible) param.result = arrayListOf(ANDROID_AUTO)
                    }
                },
            )
            check(handles.isNotEmpty()) { "${cls.name}.getDefaultHoldersAsUser was not found" }
            log("Android Auto named as the car projection role holder")
        }.onFailure {
            installedHooks.remove(key)
            log("Failed to name Android Auto as the car projection role holder", it)
        }
    }
}
