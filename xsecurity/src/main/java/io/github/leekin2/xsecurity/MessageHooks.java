package io.github.leekin2.xsecurity;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.SystemClock;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

/**
 * HyperCeiler MMS rules (DisableAd, DisableRiskTip, ImOldDevice, AutoCopyVerificationCode;
 * AGPL-3.0) adapted to libxposed; see NOTICE.
 */
final class MessageHooks {
    static final String SMART_CONTACT_CLASS = "com.miui.smsextra.sdk.SmartContact";
    static final String YELLOWPAGE_PHONE_CLASS = "com.miui.smsextra.internal.sdk.xiaomi.YellowPagePhone";
    static final String YELLOWPAGE_FETCHER_CLASS = "com.miui.smsextra.internal.sdk.xiaomi.YellowpageContactFetcher";
    static final String YELLOWPAGE_FETCHER_METHOD = "fillYellowPageContact";
    static final String SMART_CONTACT_ANCHOR = "fillSmartContactByB2c: old smart contact is not null";
    static final String YELLOWPAGE_LEGACY_TAG = "ContactFetcher";
    private static final long DEDUPE_WINDOW_MS = 5_000L;
    private static volatile Handler mainHandler;

    private static Handler mainHandler() {
        Handler h = mainHandler;
        if (h == null) {
            h = new Handler(Looper.getMainLooper());
            mainHandler = h;
        }
        return h;
    }
    private static final Pattern OTP_KEYWORD = Pattern.compile(
            "(?iu)(?:verification(?:\\s+code)?|verify\\s+code|passcode|one[- ]?time(?:\\s+(?:code|passcode|password|pin))?|(?:security|login|sign[- ]?in|auth(?:entication)?|confirm(?:ation)?|access|validation)\\s+code|\\botp\\b|\\b2fa\\b|\\bmfa\\b|doğrulama(?:\\s+kodu)?|onay\\s+kodu|güvenlik\\s+kodu|giriş\\s+(?:kodu|şifresi)|tek\\s+kullanımlık(?:\\s+(?:şifre|kod|kodu))?|şifreniz|验证码|校验码|动态码|确认码|安全码|驗證碼|校驗碼|код\\s+(?:подтверждения|доступа|входа|проверки)|c[oó]digo\\s+de\\s+(?:verificaci[oó]n|seguridad|acceso|confirmaci[oó]n))");
    private static final Pattern OTP_TOKEN = Pattern.compile(
            "(?<![A-Za-z0-9])(?:[A-Z]-[0-9]{4,8}|[0-9]{3}-[0-9]{3,4}|[0-9]{4,8})(?![A-Za-z0-9])");

    private final Hooks hooks;
    private final ClassLoader loader;
    private String lastCode;
    private long lastCopyAtMs;
    private volatile Field nmContextField;
    private final ThreadLocal<Boolean> inNotifHook = ThreadLocal.withInitial(() -> Boolean.FALSE);

    MessageHooks(Hooks hooks, ClassLoader loader) { this.hooks = hooks; this.loader = loader; }

    void install(String apk, String data) {
        if (!Features.allowMms(Features.currentApplication())) return;
        if (Features.enabled(Features.MMS_COPY_CODE)) step("verification-code clipboard", this::copyCode);
        if (Features.enabled(Features.MMS_FRAUD) || Features.enabled(Features.MMS_OVERSEAS)) riskGetters();
        if (!Features.enabled(Features.MMS_ADS) && !Features.enabled(Features.MMS_FRAUD)
                && !Features.enabled(Features.MMS_OVERSEAS) && !Features.enabled(Features.MMS_OLD_DEVICE)) return;
        try (DexTargets targets = new DexTargets(loader, apk, data)) {
            if (Features.enabled(Features.MMS_ADS)) step("message ads", () -> ads(targets));
            if (Features.enabled(Features.MMS_FRAUD) || Features.enabled(Features.MMS_OVERSEAS))
                step("message risk labels", () -> riskContacts(targets));
            if (Features.enabled(Features.MMS_OLD_DEVICE)) step("message device check", () -> {
                Method method;
                try {
                    method = loader.loadClass("com.android.mms.storage.DevicesUtil").getDeclaredMethod("isOldDevice");
                    if (method.getReturnType() != boolean.class || !Modifier.isStatic(method.getModifiers()))
                        throw new NoSuchMethodException("Unexpected Messages device gate");
                } catch (ClassNotFoundException | NoSuchMethodException missing) {
                    var methods = targets.usingStrings("mms_old_device_bool_v2", "boolean", "isOld", "deviceInfo");
                    if (methods.size() != 1 || methods.get(0).getParameterCount() != 0
                            || !Modifier.isStatic(methods.get(0).getModifiers()))
                        throw new NoSuchMethodException("Unique typed Messages device check unavailable");
                    method = methods.get(0);
                }
                hooks.install(method, chain -> Features.enabled(Features.MMS_OLD_DEVICE) ? false : chain.proceed());
                hooks.deoptimizeReported(method);
                hooks.info("Messages device-generation gate ready");
            });
        } catch (Throwable failure) { hooks.error("Messages scan unavailable; unsupported targets keep stock behaviour", failure); }
    }

    private void ads(DexTargets targets) throws Throwable {
        int count = 0;
        try {
            Method menu = loader.loadClass("com.miui.smsextra.ui.BottomMenu").getDeclaredMethod("allowMenuMode", Context.class);
            if (menu.getReturnType() == boolean.class) {
                hooks.install(menu, chain -> Features.enabled(Features.MMS_ADS) ? false : chain.proceed());
                count++;
            }
        } catch (ReflectiveOperationException missing) { /* The SDK varies by build. */ }
        for (Method method : targets.named("mms_hide_promo_v1", "setHideButton")) {
            String owner = method.getDeclaringClass().getName();
            if (!owner.startsWith("com.miui.smsextra.") && !owner.startsWith("com.android.mms.")) continue;
            if (method.getParameterCount() != 1 || method.getParameterTypes()[0] != boolean.class
                    || method.getReturnType() != void.class || Modifier.isAbstract(method.getModifiers())) continue;
            hooks.install(method, chain -> Features.enabled(Features.MMS_ADS) ? chain.proceed(new Object[]{true}) : chain.proceed());
            count++;
        }
        if (count == 0) throw new NoSuchMethodException("Messages promotional controls unavailable");
        hooks.info("Messages promotional controls ready: " + count);
    }

    private void riskGetters() {
        for (String name : new String[]{SMART_CONTACT_CLASS, YELLOWPAGE_PHONE_CLASS}) {
            step("message risk model " + name, () -> {
                Class<?> type = loader.loadClass(name);
                for (String getter : new String[]{"isRiskyNumber", "isDefraudNumber"}) {
                    Method method;
                    try { method = type.getDeclaredMethod(getter); } catch (NoSuchMethodException absent) { continue; }
                    if (method.getReturnType() != boolean.class || Modifier.isStatic(method.getModifiers())) continue;
                    hooks.install(method, chain -> {
                        // On the inspected SDK, isRiskyNumber means overseas type 11;
                        // fraud has its own getter (type 12), including YellowPagePhone's integer model.
                        String key = getter.equals("isDefraudNumber") ? Features.MMS_FRAUD : Features.MMS_OVERSEAS;
                        if (Features.enabled(key)) return false;
                        return chain.proceed();
                    });
                    hooks.deoptimizeReported(method);
                }
            });
        }
    }

    static MethodMatcher smartContactMatcher() {
        return MethodMatcher.create().usingStrings(SMART_CONTACT_ANCHOR);
    }

    static MethodMatcher yellowPageStructuralMatcher() {
        return MethodMatcher.create()
                .declaredClass(YELLOWPAGE_FETCHER_CLASS)
                .name(YELLOWPAGE_FETCHER_METHOD)
                .paramTypes(SMART_CONTACT_CLASS, YELLOWPAGE_PHONE_CLASS)
                .returnType("void");
    }

    static MethodMatcher yellowPageLegacyMatcher() {
        return MethodMatcher.create()
                .usingStrings(YELLOWPAGE_FETCHER_METHOD, YELLOWPAGE_LEGACY_TAG)
                .returnType("void")
                .paramCount(2);
    }

    static List<Method> selectYellowPageMethods(List<Method> structural, List<Method> legacy) {
        List<Method> primary = nonNullMethods(structural);
        if (!primary.isEmpty()) return primary;
        return nonNullMethods(legacy);
    }

    private static List<Method> nonNullMethods(List<Method> source) {
        if (source == null || source.isEmpty()) return List.of();
        List<Method> out = new ArrayList<>(source.size());
        for (Method m : source) {
            if (m != null) out.add(m);
        }
        return out;
    }

    private void riskContacts(DexTargets targets) {
        Set<Method> methods = new LinkedHashSet<>();
        try {
            methods.addAll(nonNullMethods(targets.matching("mms_smart_contact_v1", MessageHooks::smartContactMatcher)));
        } catch (Throwable failure) {
            hooks.error("Messages smart contact lookup unavailable", failure);
        }
        List<Method> structuralYellow = List.of();
        try {
            structuralYellow = targets.matching("mms_yellow_contact_v3", MessageHooks::yellowPageStructuralMatcher);
        } catch (Throwable failure) {
            hooks.error("Messages yellow-page structural lookup unavailable", failure);
        }
        List<Method> legacyYellow = List.of();
        if (nonNullMethods(structuralYellow).isEmpty()) {
            try {
                legacyYellow = targets.matching("mms_yellow_contact_v2", MessageHooks::yellowPageLegacyMatcher);
            } catch (Throwable failure) {
                hooks.error("Messages yellow-page legacy lookup unavailable", failure);
            }
        }
        methods.addAll(selectYellowPageMethods(structuralYellow, legacyYellow));

        int count = 0;
        for (Method method : methods) {
            if (method == null || method.getParameterCount() < 1) continue;
            try {
                Field risk = riskField(method.getParameterTypes()[0]);
                if (risk == null) continue;
                hooks.install(method, chain -> {
                    Object result = chain.proceed();
                    Object contact = chain.getArg(0);
                    if (contact != null && suppressRisk(risk.get(contact))) risk.set(contact, "");
                    return result;
                });
                count++;
            } catch (Throwable failure) {
                hooks.error("Messages risk label hook failed for " + method.getName(), failure);
            }
        }
        if (count == 0) {
            hooks.info("Messages selected risk labels unavailable on this build; getter hooks retained");
            return;
        }
        hooks.info("Messages selected risk labels ready: " + count);
    }

    static boolean suppressRisk(Object type) {
        return ("11".equals(type) && Features.enabled(Features.MMS_OVERSEAS))
                || ("12".equals(type) && Features.enabled(Features.MMS_FRAUD));
    }

    private static Field riskField(Class<?> type) {
        for (Class<?> owner = type; owner != null; owner = owner.getSuperclass()) {
            try {
                Field field = owner.getDeclaredField("mRiskType");
                if (field.getType() != String.class || Modifier.isStatic(field.getModifiers()) || Modifier.isFinal(field.getModifiers())) return null;
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException absent) { /* May be declared on the base model. */ }
        }
        return null;
    }

    private void copyCode() throws Throwable {
        int count = 0;
        // Messages 18 creates a broadcast, not an activity PendingIntent. Its own factory
        // marks the extracted OTP explicitly, before building the notification action.
        try {
            Class<?> receiver = loader.loadClass("com.android.mms.transaction.VerificationCodeCopyReceiver");
            for (Method factory : receiver.getDeclaredMethods()) {
                Class<?>[] args = factory.getParameterTypes();
                if (!Modifier.isStatic(factory.getModifiers()) || factory.getReturnType() != Intent.class
                        || args.length != 5 || args[0] != int.class || args[1] != Context.class
                        || args[2] != android.net.Uri.class || args[3] != String.class || args[4] != String.class) continue;
                hooks.install(factory, chain -> {
                    Object result = chain.proceed();
                    if (result instanceof Intent intent) copyVerificationIntent((Context) chain.getArg(1), intent);
                    return result;
                });
                hooks.deoptimizeReported(factory);
                count++;
            }
        } catch (ClassNotFoundException missing) { /* Earlier versions use only the PendingIntent path. */ }
        for (Method method : android.app.PendingIntent.class.getDeclaredMethods()) {
            Class<?>[] args = method.getParameterTypes();
            String name = method.getName();
            if (!(name.equals("getActivity") || name.equals("getBroadcast") || name.equals("getService"))
                    || !Modifier.isStatic(method.getModifiers()) || (args.length != 4 && args.length != 5)
                    || args[0] != Context.class || args[1] != int.class || args[2] != Intent.class || args[3] != int.class
                    || (args.length == 5 && (!name.equals("getActivity") || args[4] != android.os.Bundle.class))) continue;
            hooks.install(method, chain -> {
                Object result = chain.proceed();
                if (result != null) copyVerificationIntent((Context) chain.getArg(0), (Intent) chain.getArg(2));
                return result;
            });
            hooks.deoptimizeReported(method);
            count++;
        }
        // Fallback for international/English OTP SMS notifications where CN SmartSMS does not
        // build VerificationCodeCopyReceiver, plus vc_copy_text extras on HyperOS Messages
        // (covers both notify(...) and notifyAsUser(...)).
        for (Method method : NotificationManager.class.getDeclaredMethods()) {
            String mn = method.getName();
            if ((!"notify".equals(mn) && !"notifyAsUser".equals(mn))
                    || Modifier.isStatic(method.getModifiers())
                    || Modifier.isAbstract(method.getModifiers())) continue;
            Class<?>[] args = method.getParameterTypes();
            int notifIdx = -1;
            if ("notify".equals(mn) && args.length == 2 && args[0] == int.class && args[1] == Notification.class) {
                notifIdx = 1;
            } else if ("notify".equals(mn) && args.length == 3 && args[0] == String.class && args[1] == int.class
                    && args[2] == Notification.class) {
                notifIdx = 2;
            } else if ("notifyAsUser".equals(mn) && args.length == 4 && args[0] == String.class
                    && args[1] == int.class && args[2] == Notification.class) {
                notifIdx = 2;
            }
            if (notifIdx < 0) continue;
            final int idx = notifIdx;
            hooks.install(method, chain -> {
                boolean entered = !Boolean.TRUE.equals(inNotifHook.get());
                if (entered) inNotifHook.set(Boolean.TRUE);
                try {
                    Object result = chain.proceed();
                    if (entered) {
                        Object notif = chain.getArg(idx);
                        if (notif instanceof Notification n) {
                            copyFromNotification(resolveNotificationManagerContext(chain.getThisObject()), n);
                        }
                    }
                    return result;
                } finally {
                    if (entered) inNotifHook.set(Boolean.FALSE);
                }
            });
            hooks.deoptimizeReported(method);
            count++;
        }
        if (count == 0) throw new NoSuchMethodException("Messages verification-code notification targets unavailable");
        hooks.info("Messages verified-code notification factory and PendingIntent paths ready: " + count);
    }

    private void copyVerificationIntent(Context context, Intent intent) {
        if (!Features.enabled(Features.MMS_COPY_CODE) || context == null || intent == null
                || !"com.android.mms".equals(context.getPackageName())) return;
        try {
            if (!intent.getBooleanExtra("is_verification_code", false)
                    || !"function_copy".equals(intent.getStringExtra("function_type"))) return;
            String code = verificationCode(intent.getStringExtra("extra_text"));
            if (code != null) copyToClipboard(context, code);
        } catch (Throwable failure) { hooks.error("Messages verified-code copy unavailable", failure); }
        // Never log or persist a code, sender, message body or notification text.
    }

    private void copyFromNotification(Context context, Notification notification) {
        if (!Features.enabled(Features.MMS_COPY_CODE) || context == null || notification == null
                || !"com.android.mms".equals(context.getPackageName())) return;
        try {
            Bundle extras = notification.extras;
            if (extras == null) return;
            String direct = verificationCode(extras.getString("vc_copy_text"));
            if (direct != null) {
                copyToClipboard(context, direct);
                return;
            }
            CharSequence title = extras.getCharSequence(Notification.EXTRA_TITLE);
            CharSequence text = extras.getCharSequence(Notification.EXTRA_TEXT);
            CharSequence big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
            CharSequence[] lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
            StringBuilder body = new StringBuilder();
            if (big != null) body.append(big).append('\n');
            else if (text != null) body.append(text).append('\n');
            if (lines != null) {
                for (CharSequence line : lines) {
                    if (line != null) body.append(line).append('\n');
                }
            }
            // Never append notification.tickerText when body already has content: tickerText is
            // typically "<SenderShortcode>: <Message>", which leaks shortcodes (e.g. 4440, 10086)
            // into OTP extraction. Only fall back to tickerText after stripping any sender prefix.
            if (body.length() == 0 && notification.tickerText != null) {
                String ticker = notification.tickerText.toString();
                int sep = ticker.indexOf(": ");
                if (sep >= 0 && sep + 2 < ticker.length()) {
                    body.append(ticker.substring(sep + 2));
                }
            }
            // Never prepend notification title (usually the sender's phone number or shortcode)
            // into the token-extraction text, or a 4-8 digit shortcode would be copied instead of the OTP.
            String extracted = extractOtpFromMessage(body.toString(), title == null ? null : title.toString());
            if (extracted != null) copyToClipboard(context, extracted);
        } catch (Throwable failure) { hooks.error("Messages notification verified-code copy unavailable", failure); }
        // Never log or persist a code, sender, message body or notification text.
    }

    private void copyToClipboard(Context context, String code) {
        long now = SystemClock.elapsedRealtime();
        synchronized (this) {
            if (code.equals(lastCode) && now - lastCopyAtMs < DEDUPE_WINDOW_MS) return;
            lastCode = code;
            lastCopyAtMs = now;
        }
        Context app = context.getApplicationContext();
        Context target = app != null ? app : context;
        Runnable task = () -> {
            try {
                ClipboardManager clipboard = (ClipboardManager) target.getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard == null) return;
                ClipData clip = ClipData.newPlainText(null, code);
                PersistableBundle extras = new PersistableBundle();
                extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
                extras.putBoolean("mms_is_ververification_code", true);
                clip.getDescription().setExtras(extras);
                clipboard.setPrimaryClip(clip);
            } catch (Throwable failure) {
                hooks.error("Messages verified-code clipboard write failed", failure);
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) task.run();
        else mainHandler().post(task);
    }

    private Context resolveNotificationManagerContext(Object nm) {
        if (nm != null) {
            try {
                Field f = nmContextField;
                if (f == null) {
                    f = NotificationManager.class.getDeclaredField("mContext");
                    f.setAccessible(true);
                    nmContextField = f;
                }
                Object v = f.get(nm);
                if (v instanceof Context c) return c;
            } catch (Throwable ignored) { }
        }
        try {
            Object app = Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
            return app instanceof Context c ? c : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String verificationCode(String text) {
        if (text == null) return null;
        String code = text.trim();
        if (code.length() < 3 || code.length() > 16 || code.contains("  ")) return null;
        if (!code.matches("[0-9A-Za-z][0-9A-Za-z\\- ]{1,14}[0-9A-Za-z]")) return null;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c >= '0' && c <= '9') return code;
        }
        return null;
    }

    static String extractOtpFromMessage(String text) {
        return extractOtpFromMessage(text, null);
    }

    static String extractOtpFromMessage(String body, String titleHint) {
        if (body == null || body.isEmpty()) return null;
        Matcher kw = OTP_KEYWORD.matcher(body);
        int keywordPos = -1;
        if (kw.find()) {
            keywordPos = kw.start();
        } else if (titleHint == null || !OTP_KEYWORD.matcher(titleHint).find()) {
            return null;
        }
        Matcher m = OTP_TOKEN.matcher(body);
        String afterKeyword = null;
        String firstNonYear = null;
        String yearFallback = null;
        while (m.find()) {
            String token = m.group();
            if (token == null) continue;
            if (!isLikelyYear(token)) {
                if (firstNonYear == null) firstNonYear = token;
                if (keywordPos >= 0 && m.start() >= keywordPos && afterKeyword == null) {
                    afterKeyword = token;
                }
            } else if (yearFallback == null) {
                yearFallback = token;
            }
        }
        if (afterKeyword != null) return afterKeyword;
        if (firstNonYear != null) return firstNonYear;
        return yearFallback;
    }

    private static boolean isLikelyYear(String token) {
        if (token.length() != 4) return false;
        return token.startsWith("19") || token.startsWith("20");
    }

    private interface Step { void run() throws Throwable; }
    private void step(String name, Step step) {
        try { step.run(); } catch (Throwable failure) { hooks.error(name + " unavailable; stock behaviour retained", failure); }
    }
}
