package io.github.leekin2.xgoogle.migration

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Binder
import android.os.Process
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.migration.AssistantRuntime.installedHooks
import io.github.leekin2.xgoogle.migration.AssistantRuntime.log
import io.github.leekin2.xgoogle.migration.compat.ModernHookBridge as XposedBridge
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook as XC_MethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect as XposedHelpers
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Keeps HyperOS CN from blocking Gemini/Google's DocumentsUI launches when background/idle
 * restrictions reset, and prevents HyperOS from redirecting Gemini's OPEN_DOCUMENT picker to
 * Xiaomi's File Manager.
 */
internal object DocumentsUiStartHooks {
    private const val ACTIVITY_STARTER_IMPL = "com.android.server.wm.ActivityStarterImpl"
    private const val ATMS_IMPL = "com.android.server.wm.ActivityTaskManagerServiceImpl"
    private const val BAL_CONTROLLER = "com.android.server.wm.BackgroundActivityStartController"
    private const val BAL_VERDICT = "com.android.server.wm.BackgroundActivityStartController\$BalVerdict"
    private const val AUROGON_IMMOBULUS = "com.miui.server.greeze.AurogonImmobulusMode"
    private const val AUROGON_APP_INFO = "com.miui.server.greeze.AurogonAppInfo"
    private const val GREEZE_POLICY_MAKER = "com.miui.server.greeze.power.PolicyMaker"
    private const val GREEZE_REASON = "com.miui.server.greeze.power.GreezeReason"
    private const val DEFAULT_WHITE_REASON = "white_app"
    private val GOOGLE_CALLERS = setOf(
        "com.google.android.googlequicksearchbox",
        "com.google.android.apps.bard",
    )
    private val DOCUMENTS_UI_PACKAGES = setOf(
        "com.google.android.documentsui",
        "com.android.documentsui",
    )
    private val ALLOWED_STARTER_CALLERS = GOOGLE_CALLERS + DOCUMENTS_UI_PACKAGES
    private val DOCUMENT_ACTIONS = setOf(
        Intent.ACTION_OPEN_DOCUMENT,
        Intent.ACTION_GET_CONTENT,
        Intent.ACTION_CREATE_DOCUMENT,
        Intent.ACTION_OPEN_DOCUMENT_TREE,
    )

    private fun isEnabled(): Boolean =
        LspConfig.isEnabled(FeaturePolicy.GMS) ||
            LspConfig.isEnabled(FeaturePolicy.NAVIGATION) ||
            LspConfig.isEnabled(FeaturePolicy.POWER_KEY) ||
            LspConfig.isEnabled(FeaturePolicy.HEY_GOOGLE) ||
            LspConfig.isEnabled(FeaturePolicy.LENS)

    fun install(loader: ClassLoader) {
        hookBackgroundActivityStart(loader)
        hookActivityStarter(loader)
        hookFileExploreRedirect(loader)
        hookGreezeFreezeGuards(loader)
    }

    private fun hookBackgroundActivityStart(loader: ClassLoader) {
        val controllerClass = XposedHelpers.findClassIfExists(BAL_CONTROLLER, loader) ?: return
        val verdictClass = XposedHelpers.findClassIfExists(BAL_VERDICT, loader) ?: return
        val key = "documentsui:bal@${System.identityHashCode(controllerClass.classLoader)}"
        if (!installedHooks.add(key)) return
        runCatching {
            val allowVerdict = runCatching {
                XposedHelpers.findField(verdictClass, "ALLOW_PRIVILEGED").get(null)
            }.getOrNull() ?: runCatching {
                XposedHelpers.findField(verdictClass, "ALLOW_BY_DEFAULT").get(null)
            }.getOrNull()
            checkNotNull(allowVerdict) { "$BAL_VERDICT.ALLOW_PRIVILEGED/ALLOW_BY_DEFAULT was not found" }
            val targets = controllerClass.declaredMethods.filter { method ->
                method.name == "checkBackgroundActivityStart" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    verdictClass.isAssignableFrom(method.returnType) &&
                    String::class.java in method.parameterTypes &&
                    Intent::class.java in method.parameterTypes
            }
            if (targets.isEmpty()) {
                installedHooks.remove(key)
                return
            }
            XposedBridge.atomic {
                targets.forEach { method ->
                    val callingPackageIndex = method.parameterTypes.indexOfFirst { it == String::class.java }
                    val intentIndex = method.parameterTypes.indexOfFirst { it == Intent::class.java }
                    XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!isEnabled()) return
                            val callingPackage = param.args.getOrNull(callingPackageIndex) as? String ?: return
                            if (callingPackage !in ALLOWED_STARTER_CALLERS) return
                            val intent = param.args.getOrNull(intentIndex) as? Intent ?: return
                            val targetPackage = intent.component?.packageName ?: intent.`package`
                            val allowedTarget = if (targetPackage != null) {
                                targetPackage in DOCUMENTS_UI_PACKAGES
                            } else {
                                intent.action in DOCUMENT_ACTIONS
                            }
                            if (!allowedTarget) return
                            param.result = allowVerdict
                        }
                    })
                }
            }
            log("Allowed Gemini/Google DocumentsUI activity starts past AOSP BAL checks")
        }.onFailure {
            installedHooks.remove(key)
            log("DocumentsUI AOSP BAL guard unavailable", it)
        }
    }

    private fun hookActivityStarter(loader: ClassLoader) {
        val cls = XposedHelpers.findClassIfExists(ACTIVITY_STARTER_IMPL, loader) ?: return
        val key = "documentsui:starter@${System.identityHashCode(cls.classLoader)}"
        if (!installedHooks.add(key)) return
        runCatching {
            val targets = cls.declaredMethods.filter { method ->
                method.name == "isAllowedStartActivity" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.returnType == Boolean::class.javaPrimitiveType &&
                    String::class.java in method.parameterTypes &&
                    ActivityInfo::class.java in method.parameterTypes
            }
            check(targets.isNotEmpty()) { "$ACTIVITY_STARTER_IMPL.isAllowedStartActivity was not found" }
            XposedBridge.atomic {
                targets.forEach { method ->
                    val callingPackageIndex = method.parameterTypes.indexOfFirst { it == String::class.java }
                    val activityInfoIndex = method.parameterTypes.indexOfFirst { it == ActivityInfo::class.java }
                    XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!isEnabled()) return
                            val callingPackage = param.args.getOrNull(callingPackageIndex) as? String ?: return
                            if (callingPackage !in ALLOWED_STARTER_CALLERS) return
                            val targetInfo = param.args.getOrNull(activityInfoIndex) as? ActivityInfo ?: return
                            if (targetInfo.packageName !in DOCUMENTS_UI_PACKAGES) return
                            param.result = true
                        }
                    })
                }
            }
            log("Allowed Gemini/Google DocumentsUI activity starts past HyperOS background checks")
        }.onFailure {
            installedHooks.remove(key)
            log("DocumentsUI background-start guard unavailable", it)
        }
    }

    private fun hookFileExploreRedirect(loader: ClassLoader) {
        val cls = XposedHelpers.findClassIfExists(ATMS_IMPL, loader) ?: return
        val key = "documentsui:file-explore@${System.identityHashCode(cls.classLoader)}"
        if (!installedHooks.add(key)) return
        runCatching {
            val targets = cls.declaredMethods.filter { method ->
                method.name == "mayReferToFileExplore" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.returnType == Intent::class.java &&
                    Intent::class.java in method.parameterTypes &&
                    String::class.java in method.parameterTypes
            }
            if (targets.isEmpty()) {
                installedHooks.remove(key)
                return
            }
            XposedBridge.atomic {
                targets.forEach { method ->
                    val intentIndex = method.parameterTypes.indexOfFirst { it == Intent::class.java }
                    val callingPackageIndex = method.parameterTypes.indexOfFirst { it == String::class.java }
                    XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!isEnabled()) return
                            val callingPackage = param.args.getOrNull(callingPackageIndex) as? String ?: return
                            if (callingPackage !in GOOGLE_CALLERS) return
                            val intent = param.args.getOrNull(intentIndex) as? Intent ?: return
                            param.result = intent
                        }
                    })
                }
            }
            log("Preserved DocumentsUI OPEN_DOCUMENT intent for Gemini/Google")
        }.onFailure {
            installedHooks.remove(key)
            log("DocumentsUI OPEN_DOCUMENT guard unavailable", it)
        }
    }

    private fun hookGreezeFreezeGuards(loader: ClassLoader) {
        hookAurogonCondition(loader)
        hookPolicyMaker(loader)
    }

    private fun hookAurogonCondition(loader: ClassLoader) {
        val immobulusClass = XposedHelpers.findClassIfExists(AUROGON_IMMOBULUS, loader) ?: return
        val appInfoClass = XposedHelpers.findClassIfExists(AUROGON_APP_INFO, loader) ?: return
        val key = "documentsui:greeze_aurogon@${System.identityHashCode(immobulusClass.classLoader)}"
        if (!installedHooks.add(key)) return
        runCatching {
            val pkgNameField = XposedHelpers.findField(appInfoClass, "mPackageName")
            val targets = immobulusClass.declaredMethods.filter { method ->
                method.name == "checkCondition" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.returnType == Boolean::class.javaPrimitiveType &&
                    method.parameterTypes.isNotEmpty() &&
                    appInfoClass.isAssignableFrom(method.parameterTypes[0])
            }
            if (targets.isEmpty()) {
                installedHooks.remove(key)
                return
            }
            XposedBridge.atomic {
                targets.forEach { method ->
                    XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!isEnabled()) return
                            val app = param.args.firstOrNull() ?: return
                            val pkg = runCatching { pkgNameField.get(app) as? String }.getOrNull() ?: return
                            if (pkg in ALLOWED_STARTER_CALLERS) {
                                // Skip Launch Mode, Immobulus, and Quick Freeze (including isolated UIDs).
                                param.result = false
                            }
                        }
                    })
                }
            }
            log("Exempted Google/Gemini/DocumentsUI from Greeze Aurogon freeze checks")
        }.onFailure {
            installedHooks.remove(key)
            log("DocumentsUI Greeze Aurogon guard unavailable", it)
        }
    }

    private fun hookPolicyMaker(loader: ClassLoader) {
        val policyClass = XposedHelpers.findClassIfExists(GREEZE_POLICY_MAKER, loader) ?: return
        val key = "documentsui:greeze_policy@${System.identityHashCode(policyClass.classLoader)}"
        if (!installedHooks.add(key)) return
        runCatching {
            val isAllowFreezeMethods = policyClass.declaredMethods.filter { method ->
                method.name == "isAllowFreeze" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.returnType == Int::class.javaPrimitiveType &&
                    method.parameterTypes.size == 1 &&
                    method.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            val preCheckMethods = policyClass.declaredMethods.filter { method ->
                method.name == "preCheckSystemApp" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.returnType == String::class.java &&
                    method.parameterTypes.size == 1 &&
                    method.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            if (isAllowFreezeMethods.isEmpty() && preCheckMethods.isEmpty()) {
                installedHooks.remove(key)
                return
            }
            val cannotFreeze = runCatching {
                XposedHelpers.findField(policyClass, "CANNOT_FREEZE").getInt(null)
            }.getOrNull()
            val whiteReason = runCatching {
                XposedHelpers.findClassIfExists(GREEZE_REASON, loader)
                    ?.let { XposedHelpers.findField(it, "WHITE_APP").get(null) as? String }
            }.getOrNull() ?: DEFAULT_WHITE_REASON
            val modeField = runCatching {
                XposedHelpers.findField(policyClass, "mMode")
            }.getOrNull()
            val ctxField = runCatching {
                XposedHelpers.findField(policyClass, "mCtx")
            }.getOrNull()
            XposedBridge.atomic {
                if (cannotFreeze != null) {
                    hookPolicyMakerMethod(isAllowFreezeMethods, modeField, ctxField, cannotFreeze)
                }
                hookPolicyMakerMethod(preCheckMethods, modeField, ctxField, whiteReason)
            }
            log("Exempted Google/Gemini/DocumentsUI from Greeze PolicyMaker freezing")
        }.onFailure {
            installedHooks.remove(key)
            log("DocumentsUI Greeze PolicyMaker guard unavailable", it)
        }
    }

    private fun hookPolicyMakerMethod(
        methods: List<Method>,
        modeField: Field?,
        ctxField: Field?,
        exemptResult: Any,
    ) {
        if (methods.isEmpty()) return
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!isEnabled()) return
                val uid = param.args.firstOrNull() as? Int ?: return
                if (isExemptGreezeUid(param.thisObject, uid, modeField, ctxField)) {
                    if (!isSsruCpuExhaustedUnplugged(param.thisObject, uid, modeField)) {
                        param.result = exemptResult
                    }
                }
            }
        }
        methods.forEach { method ->
            XposedBridge.hookMethod(method, hook)
        }
    }

    internal fun shouldYieldToStockFreeze(cpuExhausted: Boolean?, plugged: Boolean?): Boolean =
        cpuExhausted == true && plugged == false

    internal fun isSsruCpuExhaustedUnplugged(
        policyMaker: Any?,
        uid: Int,
        modeField: Field?,
    ): Boolean {
        if (policyMaker == null || uid <= 0 || modeField == null) return false
        return runCatching {
            val mode = modeField.get(policyMaker) ?: return@runCatching false
            val service = XposedHelpers.callMethod(mode, "getService") ?: return@runCatching false
            val bigdataPolicy = XposedHelpers.callMethod(service, "getBigdataPolicy") ?: return@runCatching false
            val cpuExhausted = XposedHelpers.callMethod(bigdataPolicy, "isSsruCpuExhausted", uid) as? Boolean
            if (cpuExhausted != true) return@runCatching false
            val eventReceiver = XposedHelpers.callMethod(mode, "getEventReceiver") ?: return@runCatching false
            val plugged = XposedHelpers.callMethod(eventReceiver, "getPluging") as? Boolean
            shouldYieldToStockFreeze(cpuExhausted, plugged)
        }.getOrDefault(false)
    }

    private fun isExemptGreezeUid(
        policyMaker: Any?,
        uid: Int,
        modeField: Field?,
        ctxField: Field?,
    ): Boolean {
        if (policyMaker == null || uid <= 0) return false
        val appId = uid % 100_000
        if (appId < Process.FIRST_APPLICATION_UID || appId > Process.LAST_APPLICATION_UID) return false
        val pkgName = runCatching {
            val mode = modeField?.get(policyMaker) ?: return@runCatching null
            val service = XposedHelpers.callMethod(mode, "getService") ?: return@runCatching null
            XposedHelpers.callMethod(service, "getPackageNameFromUid", uid) as? String
        }.getOrNull()
        if (pkgName != null) {
            return pkgName in ALLOWED_STARTER_CALLERS
        }
        val context = runCatching { ctxField?.get(policyMaker) as? Context }.getOrNull() ?: return false
        val token = Binder.clearCallingIdentity()
        val packages = try {
            runCatching { context.packageManager?.getPackagesForUid(uid) }.getOrNull()
        } finally {
            Binder.restoreCallingIdentity(token)
        } ?: return false
        return packages.any { it in ALLOWED_STARTER_CALLERS }
    }
}
