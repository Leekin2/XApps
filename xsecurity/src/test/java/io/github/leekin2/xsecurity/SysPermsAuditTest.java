package io.github.leekin2.xsecurity;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Intent;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.Test;

public final class SysPermsAuditTest {

    // --- MessageHooks OTP parser & verification code validation ---

    @Test
    public void messageVerificationCodeValidation() {
        assertEquals("482910", MessageHooks.verificationCode("  482910  "));
        assertEquals("G-123456", MessageHooks.verificationCode("G-123456"));
        assertEquals("123-456", MessageHooks.verificationCode("123-456"));
        assertNull(MessageHooks.verificationCode(null));
        assertNull(MessageHooks.verificationCode("12"));
        assertNull(MessageHooks.verificationCode("abcdef"));
        assertNull(MessageHooks.verificationCode("123  456"));
        assertNull(MessageHooks.verificationCode("12345678901234567"));
    }

    @Test
    public void messageExtractOtpIgnoresSenderShortcodeTitle() {
        // Sender shortcode in title (e.g. 4440 or 10086) must never shadow the OTP in the body.
        assertEquals("742918", MessageHooks.extractOtpFromMessage(
                "Your verification code is 742918.", "10086"));
        assertEquals("654321", MessageHooks.extractOtpFromMessage(
                "Giriş doğrulama kodunuz: 654321", "4440"));
        // Even if keyword is only in title, token must still come from body (not sender number).
        assertEquals("908172", MessageHooks.extractOtpFromMessage(
                "Tek kullanımlık: 908172", "Doğrulama Kodu"));
        assertNull(MessageHooks.extractOtpFromMessage("Hello, see you at 1830", "3567"));
    }

    @Test
    public void messageExtractOtpPrefersTokenAfterKeywordAndSkipsYears() {
        assertEquals("839214", MessageHooks.extractOtpFromMessage(
                "2026 yılı işleminde kart sonu 1234 doğrulama kodu: 839214"));
        assertEquals("G-987654", MessageHooks.extractOtpFromMessage(
                "Google security code: G-987654"));
        assertEquals("123-456", MessageHooks.extractOtpFromMessage(
                "您的验证码是 123-456，5分钟内有效"));
        assertEquals("2025", MessageHooks.extractOtpFromMessage(
                "Your login code is 2025"));
    }

    // --- StepPermissionHooks ---

    @Test
    public void stepPermissionSystemUiNameAndAppOpsMatching() {
        assertTrue(StepPermissionHooks.isSystemUiName("com.android.systemui"));
        assertTrue(StepPermissionHooks.isSystemUiName("com.android.systemui:keyguard"));
        assertTrue(StepPermissionHooks.isSystemUiName("com.miui.aod"));
        assertTrue(StepPermissionHooks.isSystemUiName("com.miui.aod:plugin"));
        assertFalse(StepPermissionHooks.isSystemUiName("com.android.systemui.evil"));
        assertFalse(StepPermissionHooks.isSystemUiName("com.miui.aod.evil"));
        assertFalse(StepPermissionHooks.isSystemUiName("evil.com.android.systemui"));
        assertFalse(StepPermissionHooks.isSystemUiName(null));
        assertFalse(StepPermissionHooks.isSystemUiName(""));

        assertTrue(StepPermissionHooks.isActivityRecognitionOp(79));
        assertFalse(StepPermissionHooks.isActivityRecognitionOp(0));
        assertFalse(StepPermissionHooks.isActivityRecognitionOp(null));
        assertFalse(StepPermissionHooks.isActivityRecognitionOp("79"));

        assertTrue(StepPermissionHooks.isTargetPermissionPair(
                "com.android.systemui", "android.permission.ACTIVITY_RECOGNITION"));
        assertTrue(StepPermissionHooks.isTargetPermissionPair(
                "android.permission.ACTIVITY_RECOGNITION", "com.miui.aod"));
        assertFalse(StepPermissionHooks.isTargetPermissionPair(
                "com.android.systemui", "android.permission.CAMERA"));
        assertFalse(StepPermissionHooks.isTargetPermissionPair(
                "com.example.app", "android.permission.ACTIVITY_RECOGNITION"));

        // Passive lock-free UID learning (supports multi-user UIDs and ignores unrelated packages)
        StepPermissionHooks sph = new StepPermissionHooks(null, null);
        assertFalse(sph.matchesCachedUid(10123));
        sph.learnUidFromPackage("com.example.evil", 10999);
        assertFalse(sph.matchesCachedUid(10999));
        sph.learnUidFromPackage("com.android.systemui:keyguard", 10123);
        assertTrue(sph.matchesCachedUid(10123));
        assertTrue(sph.matchesCachedUid(1010123)); // secondary user (userId=10)
        assertFalse(sph.matchesCachedUid(10124));
        sph.learnUidFromPackage("com.miui.aod", 10250);
        assertTrue(sph.matchesCachedUid(10250));
        assertTrue(sph.matchesCachedUid(99910250)); // dual-app / XSpace user
        assertFalse(sph.matchesCachedUid(0));
        assertFalse(sph.matchesCachedUid(-1));
    }

    // --- NetworkAccelerationHooks ---

    private static final class FakeLinkTurboAppItem {
        public final String mLabel;
        public boolean mIsChecked;
        private final String pkg;

        FakeLinkTurboAppItem(String label, String pkg, boolean checked) {
            this.mLabel = label;
            this.pkg = pkg;
            this.mIsChecked = checked;
        }

        public String getPkg() {
            return pkg;
        }
    }

    @Test
    public void networkAccelerationHeightAndScrollHandoff() {
        // Portrait 2400px @ 3.0x: 72% = 1728px
        assertEquals(1728, NetworkAccelerationHooks.computeInnerListHeight(2400, 3.0f));
        // Landscape 1080px @ 3.0x: must never exceed screen height (capped at 72% = 778px)
        int land = NetworkAccelerationHooks.computeInnerListHeight(1080, 3.0f);
        assertTrue("Landscape height must stay below screen height: " + land, land > 500 && land < 1080);
        // Split-screen 700px @ 3.0x: capped below 700px
        int split = NetworkAccelerationHooks.computeInnerListHeight(700, 3.0f);
        assertTrue("Split-screen height must stay below screen height: " + split, split > 300 && split < 700);
        // Degenerate zero height falls back safely
        assertTrue(NetworkAccelerationHooks.computeInnerListHeight(0, 3.0f) > 0);

        // ACTION_DOWN (0): disallow only if scrollable in at least one direction
        assertTrue(NetworkAccelerationHooks.shouldDisallowParentIntercept(0, 0f, false, true));
        assertTrue(NetworkAccelerationHooks.shouldDisallowParentIntercept(0, 0f, true, false));
        assertFalse(NetworkAccelerationHooks.shouldDisallowParentIntercept(0, 0f, false, false));

        // ACTION_MOVE (2): at very top (canScrollUp=false, canScrollDown=true), dragging DOWN (dy>0) must hand back to parent!
        assertFalse(NetworkAccelerationHooks.shouldDisallowParentIntercept(2, 12f, false, true));
        // At very top, dragging UP (dy<0) scrolls list down -> disallow parent
        assertTrue(NetworkAccelerationHooks.shouldDisallowParentIntercept(2, -12f, false, true));

        // At very bottom (canScrollUp=true, canScrollDown=false), dragging UP (dy<0) must hand back to parent!
        assertFalse(NetworkAccelerationHooks.shouldDisallowParentIntercept(2, -12f, true, false));
        // At very bottom, dragging DOWN (dy>0) scrolls list up -> disallow parent
        assertTrue(NetworkAccelerationHooks.shouldDisallowParentIntercept(2, 12f, true, false));

        // Mid-list: disallow parent in both directions
        assertTrue(NetworkAccelerationHooks.shouldDisallowParentIntercept(2, 10f, true, true));
        assertTrue(NetworkAccelerationHooks.shouldDisallowParentIntercept(2, -10f, true, true));

        // ACTION_UP (1) / ACTION_CANCEL (3): always release parent
        assertFalse(NetworkAccelerationHooks.shouldDisallowParentIntercept(1, 0f, true, true));
        assertFalse(NetworkAccelerationHooks.shouldDisallowParentIntercept(3, 0f, true, true));
    }

    @Test
    public void networkAccelerationWhitelistCsvAndCacheInvalidation() {
        // Exact token match avoids stock Xiaomi indexOf() substring collisions (e.g. 1012 vs 10123)
        java.util.Set<Integer> parsed = NetworkAccelerationHooks.parseUidWhitelistCsv(
                "10123,10456, 10789;abc,-5,999999999999,");
        assertEquals(3, parsed.size());
        assertTrue(parsed.contains(10123));
        assertTrue(parsed.contains(10456));
        assertTrue(parsed.contains(10789));
        assertFalse(parsed.contains(1012));
        assertFalse(parsed.contains(123));
        assertTrue(NetworkAccelerationHooks.parseUidWhitelistCsv(null).isEmpty());
        assertTrue(NetworkAccelerationHooks.parseUidWhitelistCsv("").isEmpty());

        NetworkAccelerationHooks nah = new NetworkAccelerationHooks(null, null);
        assertNull(nah.getCachedWhitelistUids(1_000L));

        // Caching a populated whitelist hits within TTL and expires at TTL boundary
        long gen1 = nah.currentWhitelistGeneration();
        nah.storeWhitelistCacheIfGenerationMatches("10123,10456,", 1_000L, gen1);
        java.util.Set<Integer> hit = nah.getCachedWhitelistUids(1_000L + NetworkAccelerationHooks.WHITELIST_CACHE_TTL_MS - 1L);
        assertTrue(hit != null && hit.contains(10123) && !hit.contains(1012));
        assertNull(nah.getCachedWhitelistUids(1_000L + NetworkAccelerationHooks.WHITELIST_CACHE_TTL_MS));

        // Caching an empty/null whitelist still hits cache (avoids 600 Binder IPCs when 0 apps enabled)
        long gen2 = nah.currentWhitelistGeneration();
        nah.storeWhitelistCacheIfGenerationMatches(null, 20_000L, gen2);
        java.util.Set<Integer> emptyHit = nah.getCachedWhitelistUids(21_000L);
        assertTrue(emptyHit != null && emptyHit.isEmpty());

        // Invalidation immediately drops cache and blocks stale in-flight writes from older generation
        long staleGen = nah.currentWhitelistGeneration();
        nah.invalidateWhitelistCache();
        assertNull(nah.getCachedWhitelistUids(21_500L));
        nah.storeWhitelistCacheIfGenerationMatches("10123,", 21_600L, staleGen);
        assertNull(nah.getCachedWhitelistUids(21_600L));
    }

    @Test
    public void networkAccelerationExpandedCacheAndResumeReloadGuards() {
        // Never cache unexpanded/empty package queries
        assertTrue(NetworkAccelerationHooks.shouldCacheExpandedList(true, 250));
        assertFalse(NetworkAccelerationHooks.shouldCacheExpandedList(true, 0));
        assertFalse(NetworkAccelerationHooks.shouldCacheExpandedList(false, 250));
        assertFalse(NetworkAccelerationHooks.shouldCacheExpandedList(false, 0));

        // Skip resume reload ONLY if previous load was expanded, fresh, same activity/flag, and non-empty
        assertTrue(NetworkAccelerationHooks.shouldSkipResumeReloadState(true, 5_000L, true, 250, true));
        assertFalse(NetworkAccelerationHooks.shouldSkipResumeReloadState(true, 5_000L, true, 7, false));
        assertFalse(NetworkAccelerationHooks.shouldSkipResumeReloadState(true, 5_000L, true, 0, true));
        assertFalse(NetworkAccelerationHooks.shouldSkipResumeReloadState(false, 5_000L, true, 250, true));
        assertFalse(NetworkAccelerationHooks.shouldSkipResumeReloadState(true, 5_000L, false, 250, true));
        assertFalse(NetworkAccelerationHooks.shouldSkipResumeReloadState(
                true, NetworkAccelerationHooks.RESUME_SKIP_TTL_MS, true, 250, true));
        assertFalse(NetworkAccelerationHooks.shouldSkipResumeReloadState(true, -1L, true, 250, true));
    }

    @Test
    public void networkAccelerationSearchFilteringPreservesMasterAndToggles() {
        NetworkAccelerationHooks nah = new NetworkAccelerationHooks(null, null);
        FakeLinkTurboAppItem yt = new FakeLinkTurboAppItem("YouTube", "com.google.android.youtube", false);
        FakeLinkTurboAppItem wa = new FakeLinkTurboAppItem("WhatsApp", "com.whatsapp", true);
        FakeLinkTurboAppItem ist = new FakeLinkTurboAppItem("İstanbul Kart", "com.belbim.istanbulkart", false);
        List<Object> master = List.of(yt, wa, ist);

        // Filter by label
        List<Object> byLabel = nah.filterAppItems(master, "you");
        assertEquals(1, byLabel.size());
        assertTrue(byLabel.get(0) == yt);

        // Toggle on filtered item mutates the exact same instance in master
        ((FakeLinkTurboAppItem) byLabel.get(0)).mIsChecked = true;
        assertTrue(yt.mIsChecked);

        // Filter by package name & Turkish diacritics
        List<Object> byPkg = nah.filterAppItems(master, "com.whatsapp");
        assertEquals(1, byPkg.size());
        assertTrue(byPkg.get(0) == wa);

        List<Object> byTurkish = nah.filterAppItems(master, "istanbul");
        assertEquals(1, byTurkish.size());
        assertTrue(byTurkish.get(0) == ist);

        // Clearing search returns full master list with toggle preserved
        List<Object> restored = nah.filterAppItems(master, "   ");
        assertEquals(3, restored.size());
        assertTrue(((FakeLinkTurboAppItem) restored.get(0)).mIsChecked);

        // Localized search labels for TR/EN/RU/ES/ZH
        assertEquals("Uygulama ara", NetworkAccelerationHooks.searchLabelsForLanguage("tr")[0]);
        assertEquals("Temizle", NetworkAccelerationHooks.searchLabelsForLanguage("tr")[1]);
        assertEquals("Search apps", NetworkAccelerationHooks.searchLabelsForLanguage("en")[0]);
        assertEquals("Clear", NetworkAccelerationHooks.searchLabelsForLanguage(null)[1]);
        assertEquals("Поиск приложений", NetworkAccelerationHooks.searchLabelsForLanguage("ru")[0]);
        assertEquals("Buscar aplicaciones", NetworkAccelerationHooks.searchLabelsForLanguage("es")[0]);
        assertEquals("搜索应用", NetworkAccelerationHooks.searchLabelsForLanguage("zh")[0]);
    }

    // --- AppStoreHooks ---

    @Test
    public void appStoreMarketUriFilter() {
        assertTrue(AppStoreHooks.isRewritableMarketParts("market", "details", "", "com.example.app"));
        assertTrue(AppStoreHooks.isRewritableMarketParts("mimarket", "details", "/", "com.example.app"));
        assertTrue(AppStoreHooks.isRewritableMarketParts("market", "details", "/detailmini", "com.example.app"));
        assertFalse(AppStoreHooks.isRewritableMarketParts("https", "details", "", "com.example.app"));
        assertFalse(AppStoreHooks.isRewritableMarketParts("market", "search", "", "com.example.app"));
        assertFalse(AppStoreHooks.isRewritableMarketParts("market", "details", "/other", "com.example.app"));
        assertFalse(AppStoreHooks.isRewritableMarketParts("market", "details", "", null));
        assertFalse(AppStoreHooks.isRewritableMarketParts("market", "details", "", ""));
    }

    @Test
    public void pickedStoreIsNotAskedAgain() {
        assertTrue(AppStoreHooks.isAppStart("startActivity"));
        assertTrue(AppStoreHooks.isAppStart("startActivityAsUser"));
        // The system chooser opens the store the user picked through this one.
        assertFalse(AppStoreHooks.isAppStart("startActivityAsCaller"));
        // GetApps hands the link it got to its own detail page, other stores may do the same.
        assertTrue(AppStoreHooks.isStoreChosen("com.xiaomi.market", "com.xiaomi.market"));
        assertTrue(AppStoreHooks.isStoreChosen("com.xiaomi.mipicks", null));
        assertTrue(AppStoreHooks.isStoreChosen("com.apkpure.aegon", "com.apkpure.aegon"));
        assertTrue(AppStoreHooks.isStoreChosen("com.android.settings", "com.android.vending"));
        // Everyone else is still asked, also when the link names GetApps.
        assertFalse(AppStoreHooks.isStoreChosen("com.miui.home", "com.xiaomi.market"));
        assertFalse(AppStoreHooks.isStoreChosen("com.example.app", null));
        assertFalse(AppStoreHooks.isStoreChosen(null, null));
    }

    @Test
    public void xiaomiPartsStayInGetApps() {
        // Security Center opens these itself when a part is missing.
        assertTrue(AppStoreHooks.isXiaomiPart("mimarket", "com.miui.securitymanager"));
        assertTrue(AppStoreHooks.isXiaomiPart("mimarket", "com.xiaomi.migameservice"));
        assertTrue(AppStoreHooks.isXiaomiPart("mimarket", "com.android.calendar"));
        // Other apps, and links any store can open, still get the chooser.
        assertFalse(AppStoreHooks.isXiaomiPart("mimarket", "com.whatsapp"));
        assertFalse(AppStoreHooks.isXiaomiPart("mimarket", "com.android.chrome"));
        assertFalse(AppStoreHooks.isXiaomiPart("mimarket", "com.miuix.example"));
        assertFalse(AppStoreHooks.isXiaomiPart("market", "com.miui.securitymanager"));
        assertFalse(AppStoreHooks.isXiaomiPart("mimarket", null));
        // One start goes through several hooked methods; a part must still be one after the first of them.
        assertTrue(AppStoreHooks.isXiaomiPart(AppStoreHooks.storeScheme("mimarket", "com.miui.securitymanager"), "com.miui.securitymanager"));
        assertEquals("market", AppStoreHooks.storeScheme("mimarket", "com.whatsapp"));
        assertEquals("market", AppStoreHooks.storeScheme("market", "com.miui.securitymanager"));
    }

    // --- BubblesHooks ---

    @Test
    public void chatBubblesForAppsOffXiaomisList() throws Exception {
        Method packageName = FakeBubble.class.getMethod("getPackageName");
        Method userId = FakeBubble.class.getMethod("getUserId");
        java.util.Map<?, ?> listed = (java.util.Map<?, ?>) BubblesHooks.staticField(FakeBubbleSettings.class, java.util.Map.class).get(null);
        java.util.Collection<?> pinned = (java.util.Collection<?>) BubblesHooks.staticField(FakeBubbleSettings.class, java.util.Set.class).get(null);
        // Pinned and off the list: bubble, but only for that user's copy of the app.
        assertTrue(BubblesHooks.pinnedOffList(listed, pinned, packageName, userId, "org.telegram.messenger", 0));
        assertFalse(BubblesHooks.pinnedOffList(listed, pinned, packageName, userId, "org.telegram.messenger", 999));
        // Not pinned: the ordinary pop-up stays, or the message would show nowhere.
        assertFalse(BubblesHooks.pinnedOffList(listed, pinned, packageName, userId, "com.whatsapp", 0));
        // On the list and turned off there: that choice stays.
        assertFalse(BubblesHooks.pinnedOffList(listed, pinned, packageName, userId, "com.tencent.mm", 0));
        assertFalse(BubblesHooks.pinnedOffList(listed, pinned, packageName, userId, null, 0));
        try {
            BubblesHooks.staticField(FakeBubbleSettings.class, java.util.List.class);
            org.junit.Assert.fail("no such field");
        } catch (NoSuchFieldException expected) { }
    }

    public static final class FakeBubble {
        private final String packageName;
        private final int userId;
        FakeBubble(String packageName, int userId) { this.packageName = packageName; this.userId = userId; }
        public String getPackageName() { return packageName; }
        public int getUserId() { return userId; }
    }

    /** The fields of System UI's MiuiBubbleSettings. */
    private static final class FakeBubbleSettings {
        private static int mCurrentUserId = 0;
        private static final java.util.HashSet<Object> mActiveBubbles = new java.util.HashSet<>(
                List.of(new FakeBubble("org.telegram.messenger", 0), new FakeBubble("com.tencent.mm", 0)));
        private static final java.util.HashMap<String, Object> mBubbleAppMaps = new java.util.HashMap<>(
                java.util.Map.of("com.tencent.mm", new Object()));
    }

    // --- CorePatchHooks stack guards ---

    @Test
    public void corePatchInstallAndSignatureVerifyStackGuards() {
        assertTrue(CorePatchHooks.isInstallFrame("com.android.server.pm.InstallPackageHelper"));
        assertTrue(CorePatchHooks.isInstallFrame("android.util.apk.ApkSignatureVerifier"));
        assertFalse(CorePatchHooks.isInstallFrame("com.android.org.conscrypt.OpenSSLSocketImpl"));
        assertFalse(CorePatchHooks.isInstallFrame(null));

        // Normal install signature verification allowed
        assertTrue(CorePatchHooks.isSignatureVerifyAllowed(List.of(
                new String[]{"android.content.pm.SigningDetails", "hasCommonAncestor"},
                new String[]{"com.android.server.pm.PackageManagerServiceUtils", "verifySignatures"}
        ), false));

        // Legacy pm.permission and Android 15/16/17 permission subsystem must ALWAYS be rejected
        assertFalse(CorePatchHooks.isSignatureVerifyAllowed(List.of(
                new String[]{"com.android.server.pm.permission.PermissionManagerServiceImpl", "grantSignature"},
                new String[]{"com.android.server.pm.InstallPackageHelper", "preparePackage"}
        ), true));
        assertFalse(CorePatchHooks.isSignatureVerifyAllowed(List.of(
                new String[]{"com.android.server.permission.access.permission.AppIdPermissionPolicy", "evaluate"},
                new String[]{"com.android.server.pm.InstallPackageHelper", "preparePackage"}
        ), true));

        // SharedUserSetting blocked unless allowSharedUid=true
        List<String[]> sharedStack = List.of(
                new String[]{"com.android.server.pm.SharedUserSetting", "addPackage"},
                new String[]{"com.android.server.pm.ReconcilePackageUtils", "reconcilePackages"}
        );
        assertFalse(CorePatchHooks.isSignatureVerifyAllowed(sharedStack, false));
        assertTrue(CorePatchHooks.isSignatureVerifyAllowed(sharedStack, true));
    }

    // --- ChainStartHooks ---

    @Test
    public void chainStartAcceptsOnlySafeActions() {
        assertTrue(ChainStartHooks.accepts("android.app.action.CHECK_ALLOW_START_ACTIVITY", 0, false, false));
        assertTrue(ChainStartHooks.accepts("android.app.action.CHECK_ALLOW_START_ACTIVITY_PAD", 1, false, false));
        assertFalse(ChainStartHooks.accepts("android.app.action.CHECK_ALLOW_START_ACTIVITY", 10034, false, false));
        assertFalse(ChainStartHooks.accepts("android.app.action.CHECK_ALLOW_START_ACTIVITY", 0, true, false));
        assertFalse(ChainStartHooks.accepts("android.app.action.CHECK_ALLOW_START_ACTIVITY", 0, false, true));
        assertFalse(ChainStartHooks.accepts("android.intent.action.VIEW", 0, false, false));
    }

    // --- AppSearch ---

    @Test
    public void appSearchHandlesDiacriticsAndTurkish() {
        assertTrue(AppSearch.matches("İstanbul Kart", "com.belbim.istanbulkart", "istanbul"));
        assertTrue(AppSearch.matches("Işık Bankası", "com.isik.app", "isik"));
        assertTrue(AppSearch.matches("Café Racer", "com.game.cafe", "cafe game"));
        assertFalse(AppSearch.matches("Notes", "com.miui.notes", "calculator"));
        assertTrue(AppSearch.matches("Notes", "com.miui.notes", "   "));
        assertTrue(AppSearch.matches(null, "com.example.demo", "demo"));
    }

    // --- ClockSecondsHooks ---

    @Test
    public void clockSecondsFormatting() {
        assertEquals("14:05:09", ClockSecondsHooks.appendSeconds("14:05", 9_000L));
        assertEquals("2:05:45 PM", ClockSecondsHooks.appendSeconds("2:05 PM", 45_000L));
        assertEquals("06.11 14:05:30", ClockSecondsHooks.appendSeconds("06.11 14:05", 30_000L));
        assertEquals("14.05:12", ClockSecondsHooks.appendSeconds("14.05", 12_000L));
        assertNull(ClockSecondsHooks.appendSeconds("14:05:30", 45_000L));
        assertNull(ClockSecondsHooks.appendSeconds("", 10_000L));
        assertNull(ClockSecondsHooks.appendSeconds(null, 10_000L));
    }

    // --- CrashLogs ---

    @Test
    public void crashLogsParsesHeaderAndHandlesCrlf() {
        assertEquals("com.example.app", CrashLogs.who("Process: com.example.app\r\nFlags: 0x0\r\n", "data_app_crash"));
        assertEquals("com.foo.bar", CrashLogs.who("Package: com.foo.bar v123 (1.2.3)\n", "data_app_anr"));
        assertEquals("system_server_watchdog", CrashLogs.who("No matching header line", "system_server_watchdog"));
        assertEquals("SYSTEM_RESTART", CrashLogs.who(null, "SYSTEM_RESTART"));
    }

    // --- SidebarHooks ---

    @Test
    public void sidebarSecretFilterAndModeParser() {
        assertTrue(SidebarHooks.secret("482910"));
        assertTrue(SidebarHooks.secret("4532 1234 5678 9012"));
        assertTrue(SidebarHooks.secret("TR330006100519786457841326"));
        assertFalse(SidebarHooks.secret("Meeting notes for tomorrow"));
        assertFalse(SidebarHooks.secret(null));

        assertEquals(Boolean.FALSE, SidebarHooks.parsePlainFromMode("DockWindowType{dockType=1, foo=bar}"));
        assertEquals(Boolean.FALSE, SidebarHooks.parsePlainFromMode("DockWindowType{dockType=3}"));
        assertEquals(Boolean.TRUE, SidebarHooks.parsePlainFromMode("DockWindowType{dockType=4}"));
        assertEquals(Boolean.FALSE, SidebarHooks.parsePlainFromMode("DockWindowType{dockType=5}"));
        assertNull(SidebarHooks.parsePlainFromMode("unrelated"));
        assertNull(SidebarHooks.parsePlainFromMode(null));
    }

    // --- EnhancedKeyboardHooks & PrivacyHooks ---

    @Test
    public void keyboardAndPrivacyPackageFilters() {
        assertTrue(EnhancedKeyboardHooks.isCandidateIme("com.google.android.inputmethod.latin"));
        assertTrue(EnhancedKeyboardHooks.isCandidateIme("com.touchtype.swiftkey"));
        assertFalse(EnhancedKeyboardHooks.isCandidateIme("com.iflytek.inputmethod.miui"));
        assertFalse(EnhancedKeyboardHooks.isCandidateIme("com.miui.aod"));
        assertFalse(EnhancedKeyboardHooks.isCandidateIme(null));

        assertTrue(PrivacyHooks.handles("com.mobiletools.systemhelper"));
        assertTrue(PrivacyHooks.handles("com.xiaomi.registration"));
        assertTrue(PrivacyHooks.handles("com.miui.misightservice"));
        assertTrue(PrivacyHooks.handles("com.miui.systemAdSolution"));
        assertFalse(PrivacyHooks.handles("com.android.settings"));
    }

    // --- FindDeviceHooks ---

    @Test
    public void findDeviceMainlandPolygon() {
        assertTrue(FindDeviceHooks.inMainland(39.9042, 116.4074)); // Beijing
        assertTrue(FindDeviceHooks.inMainland(31.2304, 121.4737)); // Shanghai
        assertFalse(FindDeviceHooks.inMainland(41.0082, 28.9784)); // Istanbul
        assertFalse(FindDeviceHooks.inMainland(51.5074, -0.1278)); // London
        assertFalse(FindDeviceHooks.inMainland(40.7128, -74.0060)); // New York
        assertFalse(FindDeviceHooks.inMainland(25.0330, 121.5654)); // Taipei
    }

    // --- KashiFlags & SecurityHooks helpers ---

    @Test
    public void kashiFlagsTypeCheckingAndSecurityHelpers() {
        assertTrue(KashiFlags.fits(boolean.class, "true"));
        assertTrue(KashiFlags.fits(boolean.class, "false"));
        assertTrue(KashiFlags.fits(Intent.class, "null"));
        assertTrue(KashiFlags.fits(int.class, "0"));
        assertTrue(KashiFlags.fits(long.class, "42"));
        assertFalse(KashiFlags.fits(String.class, "true"));
        assertEquals(Boolean.TRUE, KashiFlags.answer(boolean.class, "true"));
        assertNull(KashiFlags.answer(Intent.class, "null"));
        assertEquals(0, KashiFlags.answer(int.class, "0"));
        assertEquals(42L, KashiFlags.answer(long.class, "42"));

        assertEquals(1, SecurityHooks.processFlag("com.miui.securitycenter"));
        assertEquals(2, SecurityHooks.processFlag("com.miui.securitycenter.remote"));
        assertEquals(4, SecurityHooks.processFlag("com.miui.securitycenter:ui"));
        assertEquals(8, SecurityHooks.processFlag("com.miui.securitycenter.power"));
        assertEquals(16, SecurityHooks.processFlag("com.miui.securitycenter.bootaware"));
        assertEquals(0, SecurityHooks.processFlag("com.miui.securitycenter:cache"));

        assertEquals(100.015947, SecurityHooks.scalePowerValue(100_015_947d), 1e-4);
        assertEquals(420.5, SecurityHooks.scalePowerValue(420.5), 1e-6);
        assertTrue(Double.isNaN(SecurityHooks.scalePowerValue(Double.NaN)));

        assertEquals(5500L, SecurityHooks.normalizeCapacityMah(5_500_000L));
        assertEquals(5500L, SecurityHooks.normalizeCapacityMah(5500L));
        assertEquals(-1L, SecurityHooks.normalizeCapacityMah(0L));
        assertEquals(-1L, SecurityHooks.normalizeCapacityMah(-5L));
    }

    // --- EnhancedKeyboardHooks dark incognito / transient white pill guard (#228 Item 1) ---

    @Test
    public void enhancedKeyboardDarkBarRejectsTransientWhiteFlip() {
        int gboardDark = 0xFF202329; // Gboard dark incognito RGB(32,35,41)
        int pureWhite = 0xFFFFFFFF;
        int offWhitePill = 0xFFF8F9FA;
        int gboardLight = 0xFFEEF1F6;

        assertTrue(EnhancedKeyboardHooks.isDarkColor(gboardDark));
        assertFalse(EnhancedKeyboardHooks.isDarkColor(pureWhite));
        assertFalse(EnhancedKeyboardHooks.isDarkColor(0x00000000));
        assertTrue(EnhancedKeyboardHooks.isNearWhite(pureWhite));
        assertTrue(EnhancedKeyboardHooks.isNearWhite(offWhitePill));
        assertFalse(EnhancedKeyboardHooks.isNearWhite(gboardDark));
        assertFalse(EnhancedKeyboardHooks.isNearWhite(gboardLight));

        // High-contrast icon tints match com.miui.phrase light/dark palettes
        int[] darkIcons = EnhancedKeyboardHooks.iconColorsForBackground(gboardDark);
        assertEquals(0xCCFFFFFF, darkIcons[0]);
        assertEquals(0x38FFFFFF, darkIcons[1]);
        int[] lightIcons = EnhancedKeyboardHooks.iconColorsForBackground(gboardLight);
        assertEquals(0x99000000, lightIcons[0]);
        assertEquals(0x1E000000, lightIcons[1]);

        // While visible in dark incognito without a new input/theme transition, reject white spike
        assertTrue(EnhancedKeyboardHooks.shouldRejectWhiteNavBarFlip(gboardDark, pureWhite, true, false));
        assertTrue(EnhancedKeyboardHooks.shouldRejectWhiteNavBarFlip(gboardDark, offWhitePill, true, false));
        assertEquals(gboardDark, EnhancedKeyboardHooks.resolveEffectiveBarColor(gboardDark, pureWhite, true, false));
        // Transparent (alpha==0) keeps existing bar color
        assertEquals(gboardDark, EnhancedKeyboardHooks.resolveEffectiveBarColor(gboardDark, 0x00FFFFFF, true, false));

        // After onStartInputView or onWindowHidden (allowLight=true), legitimate light theme is accepted
        assertFalse(EnhancedKeyboardHooks.shouldRejectWhiteNavBarFlip(gboardDark, pureWhite, true, true));
        assertEquals(pureWhite, EnhancedKeyboardHooks.resolveEffectiveBarColor(gboardDark, pureWhite, true, true));
        assertEquals(gboardLight, EnhancedKeyboardHooks.resolveEffectiveBarColor(gboardDark, gboardLight, true, false));
        assertFalse(EnhancedKeyboardHooks.shouldRejectWhiteNavBarFlip(gboardDark, pureWhite, false, false));
    }

    // --- HomeHooks HyperOS 4 Search pill -> Google Search (#228 Item 2) ---

    @Test
    public void homeSearchGoogleIntentMatchingAndUidCache() {
        // Feature flag defaults off
        assertFalse(Features.defaultValue(Features.HOME_SEARCH_GOOGLE));
        assertFalse(Features.legacyDefault(Features.HOME_SEARCH_GOOGLE));

        // Matches Mi Search explicit package/component, GLOBAL_SEARCH, corpus, and qsb:// schemes
        assertTrue(HomeHooks.isMiSearchIntentParts(
                HomeHooks.ACTION_GLOBAL_SEARCH, HomeHooks.MI_SEARCH_PKG, null, null, null));
        assertTrue(HomeHooks.isMiSearchIntentParts(
                HomeHooks.ACTION_GLOBAL_SEARCH, null, null, null, null));
        assertTrue(HomeHooks.isMiSearchIntentParts(
                Intent.ACTION_MAIN, null, HomeHooks.MI_SEARCH_PKG,
                "com.android.quicksearchbox.SearchActivityTransparent", null));
        assertTrue(HomeHooks.isMiSearchIntentParts(
                "com.android.quicksearchbox.action.QSB_AND_SELECT_CORPUS", null, null, null, "qsb.corpus"));
        assertTrue(HomeHooks.isMiSearchIntentParts(
                Intent.ACTION_VIEW, null, null, null, "qsb"));

        // Never hijacks Google Search, Mi Search settings, or unrelated launcher apps
        assertFalse(HomeHooks.isMiSearchIntentParts(
                HomeHooks.ACTION_GLOBAL_SEARCH, HomeHooks.GOOGLE_SEARCH_PKG, null, null, null));
        assertFalse(HomeHooks.isMiSearchIntentParts(
                "miui.intent.action.APP_SETTINGS", HomeHooks.MI_SEARCH_PKG, null, null, null));
        assertFalse(HomeHooks.isMiSearchIntentParts(
                Intent.ACTION_MAIN, null, HomeHooks.MI_SEARCH_PKG,
                "com.android.quicksearchbox.preferences.SearchSettingsPreferenceActivity", null));
        assertFalse(HomeHooks.isMiSearchIntentParts(
                Intent.ACTION_MAIN, "com.android.settings", null, null, null));

        // StartActivity result fallback helper
        assertTrue(HomeHooks.shouldKeepRewrittenStartResult(0));
        assertFalse(HomeHooks.shouldKeepRewrittenStartResult(-1));
        assertFalse(HomeHooks.shouldKeepRewrittenStartResult(-2));

        // Lock-free passive UID learning supports multi-user UIDs and null/empty callingPackage fallback
        HomeHooks.resetHomeUidCacheForTest();
        assertFalse(HomeHooks.matchesCachedHomeUid(10152));
        assertTrue(HomeHooks.isHomeCaller(HomeHooks.HOME_PKG, 10152));
        assertFalse(HomeHooks.isHomeCaller(null, 10152));
        assertFalse(HomeHooks.isHomeCaller("com.android.settings", 10152));
        HomeHooks.learnHomeUid(10152);
        assertTrue(HomeHooks.matchesCachedHomeUid(10152));
        assertTrue(HomeHooks.matchesCachedHomeUid(1010152)); // user 10
        assertTrue(HomeHooks.isHomeCaller(null, 10152));
        assertTrue(HomeHooks.isHomeCaller("", 1010152));
        assertFalse(HomeHooks.isHomeCaller("com.android.settings", 10152));
        assertFalse(HomeHooks.isHomeCaller(null, 10153));
        assertFalse(HomeHooks.matchesCachedHomeUid(10153));
        assertFalse(HomeHooks.matchesCachedHomeUid(-1));
        HomeHooks.resetHomeUidCacheForTest();
    }

    // --- UpdaterHooks OTA validation & ZIP preservation (#228 Item 3) ---

    @Test
    public void updaterOtaValidateAndZipPreservationGuards() {
        assertTrue(UpdaterHooks.isOtaValidateFeature("support_ota_validate"));
        assertFalse(UpdaterHooks.isOtaValidateFeature("is_pad"));
        assertFalse(UpdaterHooks.isOtaValidateFeature(null));

        // Preserve ZIP only on install failure; keep stock cleanup after successful installs
        assertTrue(UpdaterHooks.shouldPreserveZipOnDelete("onInstallFailed"));
        assertFalse(UpdaterHooks.shouldPreserveZipOnDelete("onInstallSuccess"));
        assertFalse(UpdaterHooks.shouldPreserveZipOnDelete("dealOTAUpdateComplete"));
        assertFalse(UpdaterHooks.shouldPreserveZipOnDelete("dealLocalUpdateComplete"));
        assertFalse(UpdaterHooks.shouldPreserveZipOnDelete(null));
    }

    // --- BackupSearchHooks (com.miui.backup search bar & view-layer ExpandableList filter) ---

    @Test
    public void backupSearchExpandableIndexMappingPreservesRealChildIndices() {
        List<String> thirdLabels = List.of("YouTube", "WhatsApp", "İstanbul Kart", "Telegram", "Spotify");
        List<String> thirdPkgs = List.of(
                "com.google.android.youtube",
                "com.whatsapp",
                "com.belbim.istanbulkart",
                "org.telegram.messenger",
                "com.spotify.music");

        // Turkish diacritics, display label, and package name all return REAL child indices
        int[] istMatches = BackupSearchHooks.computeMatchingChildIndices(thirdLabels, thirdPkgs, "istanbul");
        assertEquals(1, istMatches.length);
        assertEquals(2, istMatches[0]);

        int[] pkgMatches = BackupSearchHooks.computeMatchingChildIndices(thirdLabels, thirdPkgs, "com.whatsapp");
        assertEquals(1, pkgMatches.length);
        assertEquals(1, pkgMatches[0]);

        int[] multiMatches = BackupSearchHooks.computeMatchingChildIndices(thirdLabels, thirdPkgs, "t");
        // Matches YouTube (0), WhatsApp (1), Istanbul Kart (2), Telegram (3), Spotify (4)
        assertEquals(5, multiMatches.length);

        // Groups: 0=Images (non-filterable, 10 items, collapsed), 1=System (filterable, 3 items, 0 matches),
        //         2=Third-party (filterable, 5 items, matches at real indices [1, 4])
        boolean[] expanded = {false, false, true};
        int[] rawCounts = {10, 3, 5};
        int[][] filtered = {null, new int[0], new int[]{1, 4}};

        // Total visible = 1 (Images header) + 1 (System header) + 1 (Third-party header) + 2 filtered children = 5
        assertEquals(5, BackupSearchHooks.computeVisibleTotal(expanded, rawCounts, filtered));
        assertEquals(0, BackupSearchHooks.computeFlatGroupIndex(0, expanded, rawCounts, filtered));
        assertEquals(1, BackupSearchHooks.computeFlatGroupIndex(1, expanded, rawCounts, filtered));
        assertEquals(2, BackupSearchHooks.computeFlatGroupIndex(2, expanded, rawCounts, filtered));

        // Flat pos 0,1,2 are group headers; flat pos 3,4 map to REAL child indices 1 and 4 (NOT 0 and 1!)
        int[] p0 = BackupSearchHooks.resolveFlatPosition(0, expanded, rawCounts, filtered);
        assertEquals(BackupSearchHooks.POS_TYPE_GROUP, p0[0]);
        assertEquals(0, p0[1]);
        assertEquals(-1, p0[2]);

        int[] p3 = BackupSearchHooks.resolveFlatPosition(3, expanded, rawCounts, filtered);
        assertEquals(BackupSearchHooks.POS_TYPE_CHILD, p3[0]);
        assertEquals(2, p3[1]);
        assertEquals(1, p3[2]); // WhatsApp real index

        int[] p4 = BackupSearchHooks.resolveFlatPosition(4, expanded, rawCounts, filtered);
        assertEquals(BackupSearchHooks.POS_TYPE_CHILD, p4[0]);
        assertEquals(2, p4[1]);
        assertEquals(4, p4[2]); // Spotify real index

        assertNull(BackupSearchHooks.resolveFlatPosition(5, expanded, rawCounts, filtered));
        assertNull(BackupSearchHooks.resolveFlatPosition(-1, expanded, rawCounts, filtered));
    }

    @Test
    public void backupSearchStaleIndexBoundsGuardAndNotifyRefreshPredicate() {
        // If a group's raw child list shrinks externally (e.g. from 5 to 3) before notifyDataSetChanged(),
        // stale filtered indices >= rawChildCount (index 4) are safely excluded instead of throwing IOBE.
        int[] staleIndices = new int[]{1, 4};
        assertEquals(1, BackupSearchHooks.countValidFilteredIndices(staleIndices, 3));
        assertEquals(1, BackupSearchHooks.resolveValidFilteredIndex(staleIndices, 3, 0));
        assertEquals(-1, BackupSearchHooks.resolveValidFilteredIndex(staleIndices, 3, 1));
        assertEquals(0, BackupSearchHooks.countValidFilteredIndices(staleIndices, 0));
        assertEquals(2, BackupSearchHooks.countValidFilteredIndices(staleIndices, 5));

        boolean[] expanded = {false, true};
        int[] shrunkRawCounts = {10, 3};
        int[][] staleFiltered = {null, staleIndices};
        // Visible = 1 (group 0 header) + 1 (group 1 header) + 1 (only valid index 1, index 4 skipped) = 3
        assertEquals(3, BackupSearchHooks.computeVisibleTotal(expanded, shrunkRawCounts, staleFiltered));
        int[] onlyChild = BackupSearchHooks.resolveFlatPosition(2, expanded, shrunkRawCounts, staleFiltered);
        assertEquals(BackupSearchHooks.POS_TYPE_CHILD, onlyChild[0]);
        assertEquals(1, onlyChild[1]);
        assertEquals(1, onlyChild[2]);
        assertNull(BackupSearchHooks.resolveFlatPosition(3, expanded, shrunkRawCounts, staleFiltered));

        // Dataset-boundary notifyDataSetChanged snapshot refresh predicate
        assertTrue(BackupSearchHooks.shouldRefreshSnapshot(false, 0L, 0L));
        assertTrue(BackupSearchHooks.shouldRefreshSnapshot(true, 100L, 200L));
        assertFalse(BackupSearchHooks.shouldRefreshSnapshot(true, 200L, 200L));
    }

    @Test
    public void backupSearchAutoExpandRestoreAndTopInsetTracker() {
        // Expandable app categories are filtered; non-expandable media/files categories are not
        assertTrue(BackupSearchHooks.shouldFilterGroupCategory(6));  // Third party apps & app data
        assertTrue(BackupSearchHooks.shouldFilterGroupCategory(4));  // Third party apps
        assertTrue(BackupSearchHooks.shouldFilterGroupCategory(5));  // Third party app data
        assertTrue(BackupSearchHooks.shouldFilterGroupCategory(2));  // QQ & WeChat
        assertTrue(BackupSearchHooks.shouldFilterGroupCategory(1));  // System app data
        assertTrue(BackupSearchHooks.shouldFilterGroupCategory(13)); // SMS, contacts, call history
        assertFalse(BackupSearchHooks.shouldFilterGroupCategory(0)); // Images
        assertFalse(BackupSearchHooks.shouldFilterGroupCategory(3)); // Audio, videos, files

        // Entering filter auto-expands matching groups; clearing restores exact pre-search expand state
        boolean[] initial = {false, true, false};
        boolean[] saved = initial.clone();
        int[][] filtered = {null, new int[0], new int[]{2}};
        boolean[] duringSearch = BackupSearchHooks.computeExpandedForFilter(initial, saved, true, filtered);
        assertFalse(duringSearch[0]);
        assertFalse(duringSearch[1]);
        assertTrue(duringSearch[2]);

        boolean[] afterClear = BackupSearchHooks.computeExpandedForFilter(duringSearch, saved, false, null);
        assertFalse(afterClear[0]);
        assertTrue(afterClear[1]);
        assertFalse(afterClear[2]);

        // TopInsetTracker places overlay strictly BELOW ActionBarContainer + tabs (including rv.getTop()
        // from MIUIX ActionBarImpl.t0() offsetTopAndBottom) and never double-adds paddingTop.
        BackupSearchHooks.TopInsetTracker tracker = new BackupSearchHooks.TopInsetTracker();
        // 1. LocalHomeActivity Backup tabbed screen BEFORE ActionBarImpl.t0() offsets rv (rvTop=0, abcBottom=720)
        int[] r1 = tracker.update(40, 0, 720, 160);
        assertEquals(720, r1[0]); // overlay sits cleanly below < Phone + Phone + Back up|Restore
        assertEquals(880, r1[1]); // rv paddingTop pushes first item (Images) to 0 + 880 = 880 (right below bar)
        // 2. Repeated steady frame -> NO double-add
        int[] r2 = tracker.update(880, 0, 720, 160);
        assertEquals(720, r2[0]);
        assertEquals(880, r2[1]);
        // 3. ActionBarImpl.t0() offsets rv down to rvTop=580 while abcBottom stays 720
        int[] r3 = tracker.update(880, 580, 720, 160);
        assertEquals(720, r3[0]);
        assertEquals(300, r3[1]); // first item = 580 + 300 = 880 (zero jump, zero gap)
        // 4. Stock UsbBackupSelectFragment.x0() sets base paddingTop = 140 (FilterSortView sticky height)
        int[] r4 = tracker.update(140, 580, 720, 160);
        assertEquals(720, r4[0]);
        assertEquals(300, r4[1]);
        // 5. User scrolls down -> ActionBarContainer collapses by 140px (abcBottom=580, rvTop=440)
        int[] r5 = tracker.update(300, 440, 580, 160);
        assertEquals(580, r5[0]); // search bar glides up cleanly below collapsed ActionBar
        assertEquals(300, r5[1]); // rv paddingTop stays 300 -> zero relayouts during 120fps scroll!
        // 6. Measured search bar height refines from 160 to 148
        int[] r6 = tracker.update(300, 440, 580, 148);
        assertEquals(580, r6[0]);
        assertEquals(288, r6[1]);

        // 7. LocalRestoreSelectActivity non-tabbed screen (rvTop=540, abcBottom=540, basePad=40)
        BackupSearchHooks.TopInsetTracker restoreTracker = new BackupSearchHooks.TopInsetTracker();
        int[] rr1 = restoreTracker.update(40, 540, 540, 160);
        assertEquals(580, rr1[0]); // below ActionBar + 13dp stock gap
        assertEquals(200, rr1[1]); // first item = 540 + 200 = 740 = 580 + 160
        // LocalRestoreSelectFragment.s0() preserves paddingTop=200 -> NO double-add
        int[] rr2 = restoreTracker.update(200, 540, 540, 160);
        assertEquals(580, rr2[0]);
        assertEquals(200, rr2[1]);
    }

    @Test
    public void backupSearchFeatureFlagLabelsAndScopeWiring() throws Exception {
        assertEquals("backup_search", Features.BACKUP_SEARCH);
        assertFalse(Features.defaultValue(Features.BACKUP_SEARCH));
        assertFalse(Features.legacyDefault(Features.BACKUP_SEARCH));
        boolean inAll = false;
        for (String key : Features.ALL) {
            if (Features.BACKUP_SEARCH.equals(key)) {
                inAll = true;
                break;
            }
        }
        assertTrue("Features.BACKUP_SEARCH must be registered in Features.ALL", inAll);

        assertEquals("Uygulama ara", BackupSearchHooks.searchLabelsForLanguage("tr")[0]);
        assertEquals("Temizle", BackupSearchHooks.searchLabelsForLanguage("tr")[1]);
        assertEquals("Search apps", BackupSearchHooks.searchLabelsForLanguage("en")[0]);
        assertEquals("Clear", BackupSearchHooks.searchLabelsForLanguage(null)[1]);
        assertEquals("Поиск приложений", BackupSearchHooks.searchLabelsForLanguage("ru")[0]);
        assertEquals("Buscar aplicaciones", BackupSearchHooks.searchLabelsForLanguage("es")[0]);
        assertEquals("搜索应用", BackupSearchHooks.searchLabelsForLanguage("zh")[0]);

        // Verify com.miui.backup is declared in META-INF/xposed/scope.list
        java.io.File scopeFile = new java.io.File("../app/src/main/resources/META-INF/xposed/scope.list");
        if (!scopeFile.isFile()) {
            scopeFile = new java.io.File("app/src/main/resources/META-INF/xposed/scope.list");
        }
        assertTrue("scope.list must exist for scope verification", scopeFile.isFile());
        String scopeText = java.nio.file.Files.readString(scopeFile.toPath());
        assertTrue("scope.list must include com.miui.backup",
                java.util.Arrays.asList(scopeText.split("\\R")).contains("com.miui.backup"));
    }

    // --- ToolboxHooks (HyperOS 4.1 bare #Intent; vs intent: URI flags) ---

    @Test
    public void toolboxHooksIntentUriFlagsAndFallbacks() {
        // Bare #Intent;...;end URIs MUST use flag 0 so Intent.parseUri parses action/component properly.
        assertEquals(0, ToolboxHooks.parseUriFlags("#Intent;action=miui.intent.action.NETWORKASSISTANT_ENTRANCE;end"));
        assertEquals(0, ToolboxHooks.parseUriFlags(
                "#Intent;component=com.miui.securitycenter/com.miui.permcenter.permissions.AppPermissionsTabActivity;end"));
        assertEquals(0, ToolboxHooks.parseUriFlags(""));
        assertEquals(0, ToolboxHooks.parseUriFlags(null));

        // Explicit intent: scheme URIs MUST use Intent.URI_INTENT_SCHEME.
        assertEquals(Intent.URI_INTENT_SCHEME,
                ToolboxHooks.parseUriFlags("intent:#Intent;action=miui.intent.action.NETWORKASSISTANT_ENTRANCE;end"));

        // Category labels & fallback titles
        assertEquals(0, ToolboxHooks.cachedCategoryLabel("Tools"));
        assertEquals(0, ToolboxHooks.cachedCategoryLabel("Araçlar"));
        assertEquals(1, ToolboxHooks.cachedCategoryLabel("Cleaner"));
        assertEquals(2, ToolboxHooks.cachedCategoryLabel("Apps"));
        assertEquals(3, ToolboxHooks.cachedCategoryLabel("Battery"));
        assertEquals(-1, ToolboxHooks.cachedCategoryLabel("Recent"));
        assertFalse(ToolboxHooks.fallbackTitle("activity_title_networkassistants").isEmpty());
        assertFalse(ToolboxHooks.fallbackTitle("car_sickness_title").isEmpty());
    }

    // --- FlagshipAppHooks (HyperOS 4.1 ro.ai.is_hyper_ai + AICR support flags) ---

    @Test
    public void flagshipAppHooksHyperAiPropAndSupportFlags() {
        // ro.ai.is_hyper_ai must return "true" regardless of watermark preservation
        assertEquals("true", FlagshipAppHooks.propOverride("ro.ai.is_hyper_ai", "madrid", "Xiaomi 18 Pro Max", true));
        assertEquals("true", FlagshipAppHooks.propOverride("ro.ai.is_hyper_ai", "xuanyuan", "Xiaomi 15 Ultra", false));
        assertEquals("madrid", FlagshipAppHooks.propOverride("ro.product.device", "madrid", "Xiaomi 18 Pro Max", false));
        assertNull(FlagshipAppHooks.propOverride("ro.product.marketname", "madrid", "Xiaomi 18 Pro Max", true));
        assertEquals("Xiaomi 18 Pro Max",
                FlagshipAppHooks.propOverride("ro.product.marketname", "madrid", "Xiaomi 18 Pro Max", false));
        assertEquals("3", FlagshipAppHooks.propOverride("ro.product.camera.livephoto.support", "madrid", "Xiaomi 18 Pro Max", true));

        // Positive HyperAI / Notes / AICR flags
        assertTrue(FlagshipAppHooks.isSafeSupportFlag("support_ai_capability"));
        assertTrue(FlagshipAppHooks.isSafeSupportFlag("support_ai_key"));
        assertTrue(FlagshipAppHooks.isSafeSupportFlag("support_ai_subtitles"));
        assertTrue(FlagshipAppHooks.isSafeSupportFlag("support_voice_translation"));
        assertTrue(FlagshipAppHooks.isSafeSupportFlag("support_gallery_notes_access"));
        assertTrue(FlagshipAppHooks.isSafeSupportFlag("support_global_ai_writing"));
        assertTrue(FlagshipAppHooks.isSafeSupportFlag("support_service_search_aiSearch"));

        // Hardware-gated and negative flags must stay false
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("support_stylus_gesture"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("support_tablet_editing"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("support_in_phone_model"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("support_global_ai_disable"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("support_ai_low_ram"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("support_ai_pad"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag(null));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag(""));
    }

    // --- SidebarHooks (R8-independent All-Apps drawer layout resolver & clamp) ---

    private static final class FakeAllAppsLayout {
        static final int UNUSED_STATIC = 9999;
        int columns;
        int widthPx;

        FakeAllAppsLayout(int columns, int widthPx) {
            this.columns = columns;
            this.widthPx = widthPx;
        }
    }

    private static final class FakeNonLayoutResult {
        boolean flag;
        Object first;
        Object second;
    }

    @SuppressWarnings("unused")
    private static final class FakeAllAppsHelper {
        FakeAllAppsLayout calcLayout(android.content.Context ctx, Object mode) { return new FakeAllAppsLayout(3, 960); }
        FakeAllAppsLayout calcLayoutDup(android.content.Context ctx, Object mode) { return new FakeAllAppsLayout(5, 1100); }
        FakeNonLayoutResult wrongReturn(android.content.Context ctx, Object mode) { return new FakeNonLayoutResult(); }
        FakeAllAppsLayout wrongPrimitive(android.content.Context ctx, int mode) { return new FakeAllAppsLayout(3, 960); }
        FakeAllAppsLayout wrongArity(android.content.Context ctx) { return new FakeAllAppsLayout(3, 960); }
    }

    @Test
    public void sidebarHooksAllAppsLayoutStructuralResolverAndClamp() throws Exception {
        java.lang.reflect.Method good = FakeAllAppsHelper.class.getDeclaredMethod("calcLayout", android.content.Context.class, Object.class);
        java.lang.reflect.Method dup = FakeAllAppsHelper.class.getDeclaredMethod("calcLayoutDup", android.content.Context.class, Object.class);
        java.lang.reflect.Method badRet = FakeAllAppsHelper.class.getDeclaredMethod("wrongReturn", android.content.Context.class, Object.class);
        java.lang.reflect.Method badPrim = FakeAllAppsHelper.class.getDeclaredMethod("wrongPrimitive", android.content.Context.class, int.class);
        java.lang.reflect.Method badArity = FakeAllAppsHelper.class.getDeclaredMethod("wrongArity", android.content.Context.class);

        assertTrue(SidebarHooks.isAllAppsLayoutMethod(good));
        assertFalse(SidebarHooks.isAllAppsLayoutMethod(badRet));
        assertFalse(SidebarHooks.isAllAppsLayoutMethod(badPrim));
        assertFalse(SidebarHooks.isAllAppsLayoutMethod(badArity));
        assertFalse(SidebarHooks.isAllAppsLayoutMethod(null));

        // Unique selection succeeds; ambiguous pair safely returns null
        assertEquals(good, SidebarHooks.selectAllAppsLayoutMethod(List.of(badRet, badPrim, good, badArity)));
        assertNull(SidebarHooks.selectAllAppsLayoutMethod(List.of(good, dup)));
        assertNull(SidebarHooks.selectAllAppsLayoutMethod(List.of(badRet, badPrim)));

        // Width clamping shrinks widthPx while preserving small column count
        FakeAllAppsLayout holder = new FakeAllAppsLayout(3, 960);
        SidebarHooks.clampAllAppsWidth(holder, 620);
        assertEquals(3, holder.columns);
        assertEquals(620, holder.widthPx);
    }

    // --- GoogleMapLayer (R8-independent Baidu SDK type-graph resolvers) ---

    @SuppressWarnings("unused")
    private static final class FakeTileOverlayOptions {
        FakeTileOverlayOptions renamedZoomRange(int maxZoom, int minZoom) { return this; }
        FakeTileOverlayOptions setMaxTileTmp(int bytes) { return this; }
        Object buildBundle() { return null; }
    }

    private static final class FakeBaseMap { }

    private static abstract class FakeBaiduLayerBase {
        long nativeLayerId;
        String layerTag;

        FakeBaiduLayerBase(long id, String tag) {
            this.nativeLayerId = id;
            this.layerTag = tag;
        }
    }

    private static final class FakeTileOverlayLayer extends FakeBaiduLayerBase {
        FakeTileOverlayLayer(long id) { super(id, "sdktile"); }
    }

    private static final class FakeOtherBaiduLayer extends FakeBaiduLayerBase {
        FakeOtherBaiduLayer(long id, String tag) { super(id, tag); }
    }

    @SuppressWarnings("unused")
    private static final class FakeBaiduEngine {
        final FakeBaseMap baseMap = new FakeBaseMap();
        final FakeOtherBaiduLayer baseTile = new FakeOtherBaiduLayer(11L, "tile");
        final FakeOtherBaiduLayer hexLayer = new FakeOtherBaiduLayer(22L, "hexagon");
        final FakeTileOverlayLayer sdkTile = new FakeTileOverlayLayer(777L);
        final FakeOtherBaiduLayer sdkOverlay = new FakeOtherBaiduLayer(33L, "android_sdk");
    }

    @SuppressWarnings("unused")
    private static final class FakeBaiduMapHost {
        final String unrelated = "map";
        final Object otherView = new Object();
        final FakeBaiduEngine renamedEngineField = new FakeBaiduEngine();
    }

    @Test
    public void googleMapLayerResolvesBaiduTypesWithoutHardcodedR8Names() throws Exception {
        java.lang.reflect.Method range = GoogleMapLayer.findZoomRangeMethod(FakeTileOverlayOptions.class);
        assertEquals("renamedZoomRange", range.getName());

        FakeBaiduMapHost host = new FakeBaiduMapHost();
        java.lang.reflect.Field engineField = GoogleMapLayer.findEngineField(FakeBaiduMapHost.class, FakeBaseMap.class);
        assertEquals("renamedEngineField", engineField.getName());
        Object engine = engineField.get(host);
        assertTrue(engine instanceof FakeBaiduEngine);

        java.lang.reflect.Field baseField = GoogleMapLayer.findDeclaredFieldOfType(engine.getClass(), FakeBaseMap.class);
        assertEquals("baseMap", baseField.getName());

        java.lang.reflect.Field tileLayerField = GoogleMapLayer.findTileLayerField(engine);
        assertEquals("sdkTile", tileLayerField.getName());
        Object sdkLayer = tileLayerField.get(engine);
        assertTrue(sdkLayer instanceof FakeTileOverlayLayer);
    }

    // --- GuardHooks (#411 split upload anchors + CollectPackagesAction blocker) ---

    private static final class FakeActionResult {
        final String message;
        private FakeActionResult(String message) { this.message = message; }
        @SuppressWarnings("unused")
        static FakeActionResult error(String msg) { return new FakeActionResult(msg); }
    }

    @SuppressWarnings("unused")
    private static final class FakeCollectAction {
        FakeActionResult execute(android.content.Context ctx, Object params) { return new FakeActionResult("ok"); }
        static String hash(String alg, byte[] data, int len) { return ""; }
        long versionCode() { return 1L; }
    }

    @Test
    public void guardHooksSplitAnchorsAndCollectActionResolvers() throws Exception {
        assertEquals("https://flash.sec.miui.com/detect/app", GuardHooks.UPLOAD_HTTP_ANCHOR);
        assertEquals("AntiDefraudAppManager", GuardHooks.UPLOAD_MGR_TAG);
        assertEquals("getAllUnSystemAppsStatus error, ", GuardHooks.UPLOAD_MGR_ERR);

        java.lang.reflect.Method exec = GuardHooks.resolveCollectActionMethod(FakeCollectAction.class);
        assertEquals("execute", exec.getName());
        java.lang.reflect.Method factory = GuardHooks.findActionErrorFactory(exec.getReturnType());
        assertEquals("error", factory.getName());
        Object blocked = factory.invoke(null, "blocked");
        assertTrue(blocked instanceof FakeActionResult);
        assertEquals("blocked", ((FakeActionResult) blocked).message);

        assertEquals(Boolean.FALSE, GuardHooks.defaultValue(boolean.class));
        assertEquals(0, GuardHooks.defaultValue(int.class));
        assertNull(GuardHooks.defaultValue(String.class));
    }

    // --- AntiPeepHooks (#411 V2 pixel privacy shield exclusion) ---

    @SuppressWarnings("unused")
    private static final class FakePeepingUtils {
        static boolean supportAntiPeepingV1() { return true; }
        static boolean supportAntiPeepingV2PixelPrivacy() { return false; }
        static boolean isEnrolledFaceV1() { return false; }
        static boolean isWithArg(android.content.Context ctx) { return false; }
        boolean nonStaticCheck() { return false; }
    }

    @Test
    public void antiPeepHooksExcludesV2PixelPrivacyGates() throws Exception {
        java.lang.reflect.Method v1Support = FakePeepingUtils.class.getDeclaredMethod("supportAntiPeepingV1");
        java.lang.reflect.Method v2Pixel = FakePeepingUtils.class.getDeclaredMethod("supportAntiPeepingV2PixelPrivacy");
        java.lang.reflect.Method v1Face = FakePeepingUtils.class.getDeclaredMethod("isEnrolledFaceV1");
        java.lang.reflect.Method withArg = FakePeepingUtils.class.getDeclaredMethod("isWithArg", android.content.Context.class);
        java.lang.reflect.Method nonStatic = FakePeepingUtils.class.getDeclaredMethod("nonStaticCheck");

        List<java.lang.reflect.Method> skip = List.of(v1Support, v2Pixel);
        assertTrue(AntiPeepHooks.isPeepingFaceCheckCandidate(v1Face, skip));
        assertFalse(AntiPeepHooks.isPeepingFaceCheckCandidate(v1Support, skip));
        assertFalse(AntiPeepHooks.isPeepingFaceCheckCandidate(v2Pixel, skip));
        assertFalse(AntiPeepHooks.isPeepingFaceCheckCandidate(withArg, skip));
        assertFalse(AntiPeepHooks.isPeepingFaceCheckCandidate(nonStatic, skip));
        assertFalse(AntiPeepHooks.isPeepingFaceCheckCandidate(null, skip));
    }

    // --- HomeCubeHooks (#411 MainFragment.onInflateView + legacy onViewCreated) ---

    @SuppressWarnings("unused")
    private static final class FakeMainFragmentHyperOs4 {
        android.view.View onInflateView(android.view.LayoutInflater i, android.view.ViewGroup g, android.os.Bundle b) {
            return null;
        }
    }

    @SuppressWarnings("unused")
    private static final class FakeMainFragmentLegacy {
        void onViewCreated(android.view.View v, android.os.Bundle b) { }
    }

    @Test
    public void homeCubeHooksResolvesOnInflateViewAndOnViewCreated() {
        List<java.lang.reflect.Method> hos4 = HomeCubeHooks.resolveMainFragmentViewHooks(FakeMainFragmentHyperOs4.class);
        assertEquals(1, hos4.size());
        assertEquals("onInflateView", hos4.get(0).getName());

        List<java.lang.reflect.Method> legacy = HomeCubeHooks.resolveMainFragmentViewHooks(FakeMainFragmentLegacy.class);
        assertEquals(1, legacy.size());
        assertEquals("onViewCreated", legacy.get(0).getName());

        assertTrue(HomeCubeHooks.resolveMainFragmentViewHooks(null).isEmpty());
    }

    // --- ToolboxHooks & SidebarHooks (#411 PERM_OPTIMIZE, package=, prepareNewDockLayout) ---

    @Test
    public void toolboxPermOptimizePackageAndSidebarPrepareMode() {
        assertEquals("phone_manage_perm_optimize",
                ToolboxHooks.statKeyFor("prem_optimization_title", "ic_privacy_protect_n"));
        assertEquals("xsecurity_ic_net_safe_n",
                ToolboxHooks.statKeyFor("activity_title_networkassistants", "ic_net_safe_n"));
        assertFalse(ToolboxHooks.fallbackTitle("prem_optimization_title").isEmpty());
        assertTrue(ToolboxHooks.permOptimizeIntentUri().contains("miui.intent.action.PERM_OPTIMIZE_ACTIVITY"));
        assertEquals(0, ToolboxHooks.parseUriFlags(ToolboxHooks.permOptimizeIntentUri()));
        assertTrue(ToolboxHooks.appPredictIntentUri().endsWith(";package=com.miui.securitycenter;end"));
        assertEquals(0, ToolboxHooks.parseUriFlags(ToolboxHooks.appPredictIntentUri()));

        // SidebarHooks prepareNewDockLayout(DockWindowType, helper) mode extraction
        assertEquals(Boolean.TRUE, SidebarHooks.resolvePlainFromArgs(List.of("DockWindowType{dockType=4}", "helper")));
        assertEquals(Boolean.FALSE, SidebarHooks.resolvePlainFromArgs(List.of("DockWindowType{dockType=1}", "helper")));
        assertEquals(Boolean.FALSE, SidebarHooks.resolvePlainFromArgs(List.of("other", "DockWindowType{dockType=3}")));
        assertEquals(Boolean.FALSE, SidebarHooks.resolvePlainFromArgs(List.of("DockWindowType{dockType=5}")));
        assertNull(SidebarHooks.resolvePlainFromArgs(List.of("unrelated", 42)));
        assertNull(SidebarHooks.resolvePlainFromArgs(null));
    }

    // --- FlagshipAppHooks (#411 foldable prop, SoundRecorder tri-state, MediaEditor SNPE HTP, hardware guard) ---

    @Test
    public void flagshipAppHooksHyperOs41UnlocksAndHardwareGuards() {
        // Foldable display type detection (fixed multi_display_type > 1 || muiltdisplay_type > 0)
        assertFalse(FlagshipAppHooks.isFoldableDisplayType(1, 0));
        assertFalse(FlagshipAppHooks.isFoldableDisplayType(0, 0));
        assertTrue(FlagshipAppHooks.isFoldableDisplayType(2, 0));
        assertTrue(FlagshipAppHooks.isFoldableDisplayType(1, 1));

        // SoundRecorder tri-state 0 -> 1 upgrade (leave -1 and 1 untouched)
        assertEquals(1, FlagshipAppHooks.resolveSoundRecorderTriState(0));
        assertEquals(1, FlagshipAppHooks.resolveSoundRecorderTriState(1));
        assertEquals(-1, FlagshipAppHooks.resolveSoundRecorderTriState(-1));
        assertNull(FlagshipAppHooks.resolveSoundRecorderTriState(null));

        // MediaEditor Auto Video SNPE HTP guard keeps real SoC (8850/8750/8650/8635/8550)
        assertEquals("auto_video_8850", FlagshipAppHooks.autoVideoModelForSoc("SM8850"));
        assertEquals("auto_video_8750", FlagshipAppHooks.autoVideoModelForSoc("SM8750"));
        assertEquals("auto_video_8650", FlagshipAppHooks.autoVideoModelForSoc("SM8650"));
        assertEquals("auto_video_8635", FlagshipAppHooks.autoVideoModelForSoc("SM8635"));
        assertEquals("auto_video_8550", FlagshipAppHooks.autoVideoModelForSoc("SM8550"));
        assertNull(FlagshipAppHooks.autoVideoModelForSoc("MT6991"));
        assertNull(FlagshipAppHooks.autoVideoModelForSoc(""));
        assertNull(FlagshipAppHooks.autoVideoModelForSoc(null));

        // MediaEditor XRING NPU protection: non-XRING phones spoofing "madrid" must never select XRING models
        assertFalse(FlagshipAppHooks.isRealXringHardware("xuanyuan", "SM8750", "QTI", "qcom"));
        assertFalse(FlagshipAppHooks.isRealXringHardware("pudding", "SM8850", "Qualcomm", "qcom"));
        assertFalse(FlagshipAppHooks.isRealXringHardware("rothko", "MT6989", "MediaTek", "mt6989"));
        assertTrue(FlagshipAppHooks.isRealXringHardware("lhasa", "XRING O1", "Xiaomi", "xring"));
        assertTrue(FlagshipAppHooks.isRealXringHardware("yingtian", "O1", "Xiaomi", "xring"));
        assertTrue(FlagshipAppHooks.isRealXringHardware("custom", "XRING O2", "Xiaomi", "generic"));

        assertEquals("image_magic_matting_sd_high",
                FlagshipAppHooks.mediaEditorMattingModel("xuanyuan", "SM8750", "QTI", "qcom"));
        assertEquals("ai_remover_sd_high_v2",
                FlagshipAppHooks.mediaEditorRemoverModel("pudding", "SM8850", "Qualcomm", "qcom"));
        assertEquals("image_magic_matting_mtk_high",
                FlagshipAppHooks.mediaEditorMattingModel("rothko", "MT6989", "MediaTek", "mt6989"));
        assertEquals("ai_remover_mtk_high_v2",
                FlagshipAppHooks.mediaEditorRemoverModel("rothko", "MT6989", "MediaTek", "mt6989"));
        assertEquals("ai_remover_mtk_high_v2",
                FlagshipAppHooks.mediaEditorRemoverModel("prague", "MT6991", "MediaTek", "mt6991"));
        assertNull(FlagshipAppHooks.mediaEditorMattingModel("lhasa", "XRING O1", "Xiaomi", "xring"));
        assertNull(FlagshipAppHooks.mediaEditorRemoverModel("lhasa", "XRING O1", "Xiaomi", "xring"));

        // SoundRecorder safe feature flags enabled
        assertTrue(FlagshipAppHooks.isSafeSupportFlag("support_hd_record_param"));
        assertTrue(FlagshipAppHooks.isSafeSupportFlag("support_record_param"));
        assertTrue(FlagshipAppHooks.isSafeSupportFlag("support_voip_record"));

        // Hardware-only gates MUST NEVER be unlocked
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("ro.sf.support_privacy_shield"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("support_simplified_colormode"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("support_special_localized_aod_brightness"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("support_night_driving_mode"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("input_shortcut_support_ai_key"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("support_owner_faces_aon"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("support_owner_faces_aon_v2"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("ro.vendor.audio.flexkws.support"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("support_ai_hd_icon"));
        assertNull(FlagshipAppHooks.propOverride("ro.sf.support_privacy_shield", "madrid", "Xiaomi 18 Pro Max", false));
        assertNull(FlagshipAppHooks.propOverride("ro.vendor.audio.flexkws.support", "madrid", "Xiaomi 18 Pro Max", false));
    }

    // --- FlagshipAppHooks (#420 ThreadLocal removePreference guard + MiuiStackedModeRepository StateFlow sync) ---

    @SuppressWarnings("unused")
    private static final class FakeStateFlow {
        Object value;
        public void setValue(Object v) { this.value = v; }
    }

    @SuppressWarnings("unused")
    private static final class FakeUpdateOnlyStateFlow {
        Object value;
        boolean updateState$1(Object expected, Object next) {
            this.value = next;
            return true;
        }
    }

    @SuppressWarnings("unused")
    private static final class FakeStackedModeRepo {
        private final Object _userSettingEnabled;
        private boolean settingValue;

        FakeStackedModeRepo(Object flow, boolean initialSetting) {
            this._userSettingEnabled = flow;
            this.settingValue = initialSetting;
        }

        boolean loadSetting() {
            return settingValue;
        }
    }

    @Test
    public void flagshipAppHooksStackedSignalZeroGlobalMutationAndStateFlowSync() throws Exception {
        // ThreadLocal removePreference guard only blocks mobile_signal_style while inside setupMobileSignalStyle
        assertTrue(FlagshipAppHooks.shouldBlockSignalStyleRemoval(true, FlagshipAppHooks.PREF_MOBILE_SIGNAL_STYLE));
        assertTrue(FlagshipAppHooks.shouldBlockSignalStyleRemoval(true, FlagshipAppHooks.SETTING_MOBILE_STACKED_STYLE));
        assertFalse(FlagshipAppHooks.shouldBlockSignalStyleRemoval(false, FlagshipAppHooks.PREF_MOBILE_SIGNAL_STYLE));
        assertFalse(FlagshipAppHooks.shouldBlockSignalStyleRemoval(true, "show_network_speed"));
        assertFalse(FlagshipAppHooks.shouldBlockSignalStyleRemoval(true, null));

        // Direct StateFlowImpl.setValue sync (zero global Build.IS_INTERNATIONAL_BUILD mutation)
        FakeStateFlow flow = new FakeStateFlow();
        FakeStackedModeRepo repo = new FakeStackedModeRepo(flow, true);
        assertTrue(FlagshipAppHooks.syncStackedModeStateFlow(repo));
        assertEquals(Boolean.TRUE, flow.value);
        repo.settingValue = false;
        assertTrue(FlagshipAppHooks.syncStackedModeStateFlow(repo));
        assertEquals(Boolean.FALSE, flow.value);

        // Fallback updateState$1 sync
        FakeUpdateOnlyStateFlow fallbackFlow = new FakeUpdateOnlyStateFlow();
        FakeStackedModeRepo fallbackRepo = new FakeStackedModeRepo(fallbackFlow, true);
        assertTrue(FlagshipAppHooks.syncStackedModeStateFlow(fallbackRepo));
        assertEquals(Boolean.TRUE, fallbackFlow.value);
        assertFalse(FlagshipAppHooks.syncStackedModeStateFlow(null));

        // Verify FlagshipAppHooks.java never mutates global IS_INTERNATIONAL_BUILD
        java.io.File src = new java.io.File("src/main/java/io/github/leekin2/xsecurity/FlagshipAppHooks.java");
        if (!src.isFile()) {
            src = new java.io.File("xsecurity/src/main/java/io/github/leekin2/xsecurity/FlagshipAppHooks.java");
        }
        assertTrue("FlagshipAppHooks.java must be readable", src.isFile());
        String code = java.nio.file.Files.readString(src.toPath());
        assertFalse(code.contains("runWithCnBuildFlag"));
        assertFalse(code.contains("setStaticFinalBoolean"));
        assertFalse(code.contains("CN_BUILD_LOCK"));
    }

    // --- Pad 9 Pro Max (yingtian XRING O3) & EEA Global HyperOS 4.1 fixes (#495) ---

    @SuppressWarnings("unused")
    private enum FakeDrmResult { DRM_SUCCESS, DRM_FAIL }

    @SuppressWarnings("unused")
    private static final class FakeMamlDrmUtil {
        static boolean isLegal(String path) { return false; }
        static FakeDrmResult isLegal(String path, int flags) { return FakeDrmResult.DRM_FAIL; }
        static String isLegal(int id) { return ""; }
        static boolean otherCheck(String path) { return false; }
    }

    @SuppressWarnings("unused")
    private static final class FakeReportStore {
        enum Result { Success, Permanent, Transient }
    }

    @SuppressWarnings("unused")
    private static final class FakeAmbiguousReportStore {
        enum First { Success, Fail }
        enum Second { Success, Retry }
    }

    @SuppressWarnings("unused")
    private static final class FakeAlertDialog { }

    @SuppressWarnings("unused")
    private static final class FakeConfirmStartCn {
        void onDialogCreated(FakeAlertDialog dialog) { }
        static void helper(FakeAlertDialog dialog) { }
    }

    @SuppressWarnings("unused")
    private static final class FakeConfirmStartGlobalR8 {
        void I0(FakeAlertDialog dialog) { }
        static void staticHelper(FakeAlertDialog dialog) { }
        boolean inspect(FakeAlertDialog dialog) { return false; }
    }

    @SuppressWarnings("unused")
    private static final class FakeConfirmStartAmbiguous {
        void a(FakeAlertDialog dialog) { }
        void b(FakeAlertDialog dialog) { }
    }

    @SuppressWarnings("unused")
    private static final class FakeIslandCompat {
        private static boolean a() { return false; }
        public static boolean b(android.content.Context ctx) { return a(); }
        private static boolean c(android.content.Context ctx) { return true; }
    }

    @SuppressWarnings("unused")
    private static final class FakeAmbiguousIslandCompat {
        private static boolean a() { return false; }
        private static boolean b() { return true; }
    }

    @SuppressWarnings("unused")
    private static final class FakeGyroBoostHelper {
        public static boolean u(String pkg, android.view.View v) { return true; }
        public static void t(android.view.View v, boolean selected) { }
        public static boolean m() { return false; }
    }

    @SuppressWarnings("unused")
    private static final class FakeAmbiguousGyroBoostHelper {
        public static boolean u1(String pkg, android.view.View v) { return true; }
        public static boolean u2(String pkg, android.view.View v) { return false; }
        public static void t1(android.view.View v, boolean selected) { }
        public static void t2(android.view.View v, boolean selected) { }
    }

    @Test
    public void xringO3GppQuarantineInJoyoseAndSecurityHooks() {
        // JoyoseHooks Qualcomm GPP quarantine
        assertFalse(JoyoseHooks.isGppHardwareSupported(true, false, false, false, false));
        assertFalse(JoyoseHooks.isGppHardwareSupported(true, true, true, true, true));
        assertFalse(JoyoseHooks.isGppHardwareSupported(false, false, false, false, false));
        assertTrue(JoyoseHooks.isGppHardwareSupported(false, false, true, false, false));
        assertTrue(JoyoseHooks.isGppHardwareSupported(false, false, false, true, false));
        assertTrue(JoyoseHooks.isGppHardwareSupported(false, false, false, false, true));
        assertTrue(JoyoseHooks.isGppHardwareSupported(false, true, false, false, false));

        // SecurityHooks Super Resolution hardware gate
        assertFalse(SecurityHooks.isSuperResHardwareSupported(true, false, false, false, false, false, false, false));
        assertFalse(SecurityHooks.isSuperResHardwareSupported(true, true, true, true, true, false, false, false));
        assertTrue(SecurityHooks.isSuperResHardwareSupported(false, false, false, true, false, false, false, false));
        assertTrue(SecurityHooks.isSuperResHardwareSupported(false, false, false, false, false, true, false, false));
        assertTrue(SecurityHooks.isSuperResHardwareSupported(false, false, false, false, false, false, true, false));
        assertTrue(SecurityHooks.isSuperResHardwareSupported(true, false, false, false, false, false, false, true));
    }

    @Test
    public void eeaGlobalThemeGuardChainStartFindDeviceAndAppLockScrambleFixes() {
        // ThemeHooks MamlDrmUtilKt resolver & Global anchor constants
        assertEquals("DrmService", ThemeHooks.GLOBAL_ANCHOR_TAG);
        assertEquals("check rights file: ", ThemeHooks.GLOBAL_ANCHOR_LOG);
        java.util.List<Method> mamlLegal = ThemeHooks.resolveMamlLegalMethods(FakeMamlDrmUtil.class, FakeDrmResult.class);
        assertEquals(2, mamlLegal.size());
        assertTrue(ThemeHooks.resolveMamlLegalMethods(null, FakeDrmResult.class).isEmpty());

        // GuardHooks ReportStore Success enum resolver (0 hardcoded R8 inner names)
        Object success = GuardHooks.resolveReportStoreSuccessEnum(FakeReportStore.class);
        assertEquals(FakeReportStore.Result.Success, success);
        assertNull(GuardHooks.resolveReportStoreSuccessEnum(FakeAmbiguousReportStore.class));
        assertNull(GuardHooks.resolveReportStoreSuccessEnum(String.class));
        assertNull(GuardHooks.resolveReportStoreSuccessEnum(null));

        // ChainStartHooks ConfirmStartActivity dialog callback resolver (CN + Global R8 + ambiguity guard)
        Method cnCallback = ChainStartHooks.resolveOnDialogCreated(FakeConfirmStartCn.class, FakeAlertDialog.class);
        assertNotNull(cnCallback);
        assertEquals("onDialogCreated", cnCallback.getName());
        Method globalCallback = ChainStartHooks.resolveOnDialogCreated(FakeConfirmStartGlobalR8.class, FakeAlertDialog.class);
        assertNotNull(globalCallback);
        assertEquals("I0", globalCallback.getName());
        assertNull(ChainStartHooks.resolveOnDialogCreated(FakeConfirmStartAmbiguous.class, FakeAlertDialog.class));
        assertNull(ChainStartHooks.resolveOnDialogCreated(null, FakeAlertDialog.class));

        // GoogleMapLayer Baidu SDK probe on Global builds (no property pollution)
        String prevProp = System.getProperty("leekin2.googlemap.layer");
        try {
            System.clearProperty("leekin2.googlemap.layer");
            assertFalse(GoogleMapLayer.hasBaiduSdk(getClass().getClassLoader()));
            assertNull(System.getProperty("leekin2.googlemap.layer"));
        } finally {
            if (prevProp != null) System.setProperty("leekin2.googlemap.layer", prevProp);
        }

        // SecurityExtraHooks appLockScramble focus & visibility gates
        assertTrue(SecurityExtraHooks.shouldReshuffleOnFocus(false, true, true, 0L, 100L));
        assertFalse(SecurityExtraHooks.shouldReshuffleOnFocus(true, true, true, 0L, 1000L));
        assertFalse(SecurityExtraHooks.shouldReshuffleOnFocus(false, false, true, 0L, 1000L));
        assertFalse(SecurityExtraHooks.shouldReshuffleOnFocus(false, true, false, 0L, 1000L));
        assertFalse(SecurityExtraHooks.shouldReshuffleOnFocus(false, true, true, 500L, 600L));
        assertTrue(SecurityExtraHooks.shouldReshuffleOnFocus(false, true, true, 500L, 800L));

        assertTrue(SecurityExtraHooks.shouldReshuffleOnVisibility(android.view.View.VISIBLE, 0L, 50L));
        assertFalse(SecurityExtraHooks.shouldReshuffleOnVisibility(android.view.View.GONE, 0L, 500L));
        assertFalse(SecurityExtraHooks.shouldReshuffleOnVisibility(android.view.View.INVISIBLE, 0L, 500L));
        assertFalse(SecurityExtraHooks.shouldReshuffleOnVisibility(android.view.View.VISIBLE, 400L, 500L));
        assertTrue(SecurityExtraHooks.shouldReshuffleOnVisibility(android.view.View.VISIBLE, 400L, 700L));
    }

    @Test
    public void pad9AodEditorVisualEffectsNightEyeScreenRecorderIslandAndGyroBoost() {
        // AodHooks :keyguardeditor visual unlock on LCD tablets without enabling Doze hooks
        try {
            io.github.leekin2.xapps.common.DeviceCapabilities.setTestOverride(
                    io.github.leekin2.xapps.common.DeviceCapabilities.Snapshot.pad9ProMaxPreset());
            assertFalse("LCD Pad 9 Pro Max must NOT install Doze hooks", AodHooks.shouldInstallDozeHooks());
            assertTrue(AodHooks.shouldInstallEditorFeature(Features.AOD_EDITOR_UNLOCK));
            assertTrue(AodHooks.shouldUnlockTabletEditorLite(false, true));
            assertFalse(AodHooks.shouldUnlockTabletEditorLite(true, true));
            assertFalse(AodHooks.shouldUnlockTabletEditorLite(false, false));

            assertTrue(AodHooks.isEditorVisualMethod("supportHomeBlur", false));
            assertTrue(AodHooks.isEditorVisualMethod("supportGlassAnim", false));
            assertFalse(AodHooks.isEditorVisualMethod("isLiteDevice", false));
            assertTrue(AodHooks.isEditorVisualMethod("isLiteDevice", true));
            assertTrue(AodHooks.isEditorVisualMethod("isLowComputeDevice", true));
            assertTrue(AodHooks.editorVisualReturnValue("supportHomeBlur"));
            assertTrue(AodHooks.editorVisualReturnValue("supportGlassAnim"));
            assertFalse(AodHooks.editorVisualReturnValue("isLiteDevice"));
            assertFalse(AodHooks.editorVisualReturnValue("isLowComputeDevice"));
        } finally {
            io.github.leekin2.xapps.common.DeviceCapabilities.setTestOverride(null);
        }

        // NightEyeProtectionHooks strictly opt-in, isolated from FlagshipAppHooks
        assertTrue(NightEyeProtectionHooks.isNightEyeFeatureKey("support_night_wakeup_mode"));
        assertTrue(NightEyeProtectionHooks.isNightEyeFeatureKey("support_night_wakeup_mode_setting"));
        assertFalse(NightEyeProtectionHooks.isNightEyeFeatureKey("support_night_driving_mode"));
        assertFalse(NightEyeProtectionHooks.isNightEyeFeatureKey(null));
        assertFalse(Features.defaultValue(Features.NIGHT_EYE_PROTECTION));
        assertFalse(Features.legacyDefault(Features.NIGHT_EYE_PROTECTION));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("support_night_wakeup_mode"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("support_night_wakeup_mode_setting"));

        // ScreenRecorder HyperIsland IslandCompat resolver (0 hardcoded R8 names)
        Method islandGate = FlagshipAppHooks.resolveIslandRegionGate(FakeIslandCompat.class);
        assertNotNull(islandGate);
        assertEquals("a", islandGate.getName());
        assertNull(FlagshipAppHooks.resolveIslandRegionGate(FakeAmbiguousIslandCompat.class));
        assertNull(FlagshipAppHooks.resolveIslandRegionGate(null));

        // GyroBoostHelper Global highlight resolver (0 hardcoded R8 names)
        Method gyroToggle = KashiSecurityHooks.resolveGyroToggleMethod(FakeGyroBoostHelper.class);
        Method gyroHighlight = KashiSecurityHooks.resolveGyroHighlightMethod(FakeGyroBoostHelper.class);
        assertNotNull(gyroToggle);
        assertEquals("u", gyroToggle.getName());
        assertNotNull(gyroHighlight);
        assertEquals("t", gyroHighlight.getName());
        assertNull(KashiSecurityHooks.resolveGyroToggleMethod(FakeAmbiguousGyroBoostHelper.class));
        assertNull(KashiSecurityHooks.resolveGyroHighlightMethod(FakeAmbiguousGyroBoostHelper.class));
        assertNull(KashiSecurityHooks.resolveGyroToggleMethod(null));
        assertNull(KashiSecurityHooks.resolveGyroHighlightMethod(null));
    }

    // --- HyperOS 4 HyperCeiler sync: MessageHooks, GuardHooks, HomeHooks ---

    @SuppressWarnings("unused")
    private static final class FakeYellowPageTargets {
        void fillStructural(Object contact, Object phone) { }
        void fillLegacy(Object contact, Object phone) { }
    }

    @SuppressWarnings("unused")
    private static final class FakeGuardOs4 {
        static void updateAllDetectApps(android.content.Context ctx) { }
        static void anotherUpdate(android.content.Context ctx) { }
    }

    @SuppressWarnings("unused")
    private static final class FakePreLaunchAppUtil {
        static boolean isEnableTouchDown = true;
        static boolean preLaunchProcess(String pkg) { return true; }
        boolean preLaunchProcess(String pkg, int uid) { return true; }
        static String unrelatedMethod() { return "keep"; }
    }

    @SuppressWarnings("unused")
    private static final class FakePreLaunchNonStaticField {
        boolean isEnableTouchDown = true;
    }

    @Test
    public void messageHooksYellowPageStructuralAndFallbackSelection() throws Exception {
        assertEquals("com.miui.smsextra.internal.sdk.xiaomi.YellowpageContactFetcher",
                MessageHooks.YELLOWPAGE_FETCHER_CLASS);
        assertEquals("fillYellowPageContact", MessageHooks.YELLOWPAGE_FETCHER_METHOD);
        assertEquals("com.miui.smsextra.sdk.SmartContact", MessageHooks.SMART_CONTACT_CLASS);
        assertEquals("com.miui.smsextra.internal.sdk.xiaomi.YellowPagePhone",
                MessageHooks.YELLOWPAGE_PHONE_CLASS);
        assertNotNull(MessageHooks.smartContactMatcher());
        assertNotNull(MessageHooks.yellowPageStructuralMatcher());
        assertNotNull(MessageHooks.yellowPageLegacyMatcher());

        Method structural = FakeYellowPageTargets.class.getDeclaredMethod("fillStructural", Object.class, Object.class);
        Method legacy = FakeYellowPageTargets.class.getDeclaredMethod("fillLegacy", Object.class, Object.class);

        // Prefers structural match over legacy string fallback
        assertEquals(List.of(structural), MessageHooks.selectYellowPageMethods(List.of(structural), List.of(legacy)));
        // Falls back to legacy when structural match is absent or contains only nulls
        assertEquals(List.of(legacy), MessageHooks.selectYellowPageMethods(List.of(), List.of(legacy)));
        assertEquals(List.of(legacy), MessageHooks.selectYellowPageMethods(null, List.of(legacy)));
        assertEquals(List.of(legacy), MessageHooks.selectYellowPageMethods(
                java.util.Collections.singletonList(null), List.of(legacy)));
        // Empty when both are absent
        assertTrue(MessageHooks.selectYellowPageMethods(List.of(), List.of()).isEmpty());
        assertTrue(MessageHooks.selectYellowPageMethods(null, null).isEmpty());
    }

    @Test
    public void guardHooksOs4MiEngineAutoUpdateMatchersAndThreadLocalScope() throws Exception {
        assertEquals("com.miui.guardprovider.engine.mi.MiEngineNG", GuardHooks.MI_ENGINE_NG);
        assertEquals("updateAllDetectApps error", GuardHooks.UPDATE_ALL_DETECT_APPS_ERR);
        assertNotNull(GuardHooks.os4UpdateAppListMatcher());

        Method update = FakeGuardOs4.class.getDeclaredMethod("updateAllDetectApps", android.content.Context.class);
        Method other = FakeGuardOs4.class.getDeclaredMethod("anotherUpdate", android.content.Context.class);
        assertNotNull(GuardHooks.os4AutoUpdateMatcher(update));

        assertEquals(update, GuardHooks.selectUniqueMethod(List.of(update)));
        assertNull(GuardHooks.selectUniqueMethod(List.of()));
        assertNull(GuardHooks.selectUniqueMethod(List.of(update, other)));
        assertNull(GuardHooks.selectUniqueMethod(null));

        // ThreadLocal scope suppresses only inside auto-update and leaves manual scans & other threads intact
        GuardHooks.AutoUpdateScope scope = new GuardHooks.AutoUpdateScope();
        assertFalse(scope.shouldSuppress(true));
        assertTrue(scope.enter());
        try {
            assertTrue(scope.shouldSuppress(true));
            assertFalse(scope.shouldSuppress(false));
            // Re-entrant enter returns false so nested calls do not clear the outer scope prematurely
            assertFalse(scope.enter());
            assertTrue(scope.shouldSuppress(true));

            // Other threads must not observe the auto-update flag
            boolean[] otherThreadSuppressed = {true};
            Thread t = new Thread(() -> otherThreadSuppressed[0] = scope.shouldSuppress(true));
            t.start();
            t.join();
            assertFalse(otherThreadSuppressed[0]);
        } finally {
            scope.exit();
        }
        assertFalse(scope.shouldSuppress(true));
    }

    @Test
    public void homeHooksPreLaunchAppUtilResolutionAndTouchDownFlag() {
        assertEquals("com.miui.home.isolate.Utils.PreLaunchAppUtil", HomeHooks.PRE_LAUNCH_APP_UTIL);
        assertEquals("preLaunchProcess", HomeHooks.PRE_LAUNCH_PROCESS_METHOD);
        assertEquals("isEnableTouchDown", HomeHooks.FIELD_IS_ENABLE_TOUCH_DOWN);

        assertEquals(FakePreLaunchAppUtil.class,
                HomeHooks.loadClassIfPresent(getClass().getClassLoader(), FakePreLaunchAppUtil.class.getName()));
        assertNull(HomeHooks.loadClassIfPresent(getClass().getClassLoader(), "com.miui.home.nonexistent.AbsentClass"));
        assertNull(HomeHooks.loadClassIfPresent(null, FakePreLaunchAppUtil.class.getName()));

        List<Method> preLaunchMethods = HomeHooks.resolvePreLaunchProcessMethods(FakePreLaunchAppUtil.class);
        assertEquals(2, preLaunchMethods.size());
        for (Method m : preLaunchMethods) {
            assertEquals("preLaunchProcess", m.getName());
        }
        assertTrue(HomeHooks.resolvePreLaunchProcessMethods(null).isEmpty());

        FakePreLaunchAppUtil.isEnableTouchDown = true;
        assertTrue(HomeHooks.disableTouchDownPreLaunchField(FakePreLaunchAppUtil.class));
        assertFalse(FakePreLaunchAppUtil.isEnableTouchDown);
        // Second call sees false already and is a no-op
        assertFalse(HomeHooks.disableTouchDownPreLaunchField(FakePreLaunchAppUtil.class));
        // Non-static or absent field must fail safely
        assertFalse(HomeHooks.disableTouchDownPreLaunchField(FakePreLaunchNonStaticField.class));
        assertFalse(HomeHooks.disableTouchDownPreLaunchField(String.class));
        assertFalse(HomeHooks.disableTouchDownPreLaunchField(null));
    }

    // --- HyperCeiler sync: CarSickness remind timing, CorePatch low target SDK, OS4 PIN, Root checks ---

    @SuppressWarnings("unused")
    private static final class FakeInstallArgs {
        int mInstallFlags;

        FakeInstallArgs(int flags) {
            this.mInstallFlags = flags;
        }
    }

    @SuppressWarnings("unused")
    private static final class FakeInstallRequest {
        FakeInstallArgs mInstallArgs;

        FakeInstallRequest(FakeInstallArgs args) {
            this.mInstallArgs = args;
        }
    }

    @SuppressWarnings("unused")
    private static final class FakeInstallHelperU {
        void preparePackageLI(FakeInstallRequest req) { }
        void unrelated(FakeInstallRequest req) { }
    }

    @SuppressWarnings("unused")
    private static final class FakeInstallHelperB {
        void preparePackage(FakeInstallRequest req) { }
    }

    @SuppressWarnings("unused")
    private static class FakeLegacyPinView extends android.view.View {
        FakeLegacyPinView() { super(null); }
        @Override
        protected void onFinishInflate() { }
        void startAppearAnimation() { }
    }

    @SuppressWarnings("unused")
    private static final class FakeMiuiPinView extends FakeLegacyPinView {
        @Override
        protected void onFinishInflate() { }
    }

    @SuppressWarnings("unused")
    private static final class FakeViewWithoutInflate extends android.view.View {
        FakeViewWithoutInflate() { super(null); }
    }

    @SuppressWarnings("unused")
    private static final class FakeGuardRootChecks {
        static boolean rootManagerFound() { return true; }
        static boolean rootManagerDup() { return true; }
        static boolean legacySuCheck() { return true; }
        static boolean legacyTagsCheck() { return true; }
    }

    @Test
    public void carSicknessRemindTimingSelectionAndMatchers() throws Exception {
        assertEquals("motion_sickness_relief_remind_time", CarSicknessHooks.REMIND_TIME_SETTING);
        assertEquals(33171091, CarSicknessHooks.DRIVING_SENSOR_TYPE);
        assertEquals(0, CarSicknessHooks.REMIND_WHILE_DRIVING);
        assertEquals(1, CarSicknessHooks.REMIND_ALWAYS);

        assertEquals(0, CarSicknessHooks.resolveRemindTiming(0));
        assertEquals(1, CarSicknessHooks.resolveRemindTiming(1));
        assertEquals(1, CarSicknessHooks.resolveRemindTiming(2));
        assertEquals(1, CarSicknessHooks.resolveRemindTiming(-1));

        assertTrue(CarSicknessHooks.shouldShowRemindTimingSetting(true, false, false));
        assertTrue(CarSicknessHooks.shouldShowRemindTimingSetting(false, true, true));
        assertFalse(CarSicknessHooks.shouldShowRemindTimingSetting(false, true, false));
        assertFalse(CarSicknessHooks.shouldShowRemindTimingSetting(false, false, true));
        assertFalse(CarSicknessHooks.supportsDrivingReminder(null));

        assertNotNull(CarSicknessHooks.carSicknessUtilsClassMatcher());
        assertNotNull(CarSicknessHooks.getRemindTimingMatcher());
        assertNotNull(CarSicknessHooks.unlockRemindTimingMatcher());

        Method m1 = FakeGuardRootChecks.class.getDeclaredMethod("rootManagerFound");
        Method m2 = FakeGuardRootChecks.class.getDeclaredMethod("rootManagerDup");
        assertEquals(m1, CarSicknessHooks.selectUniqueMethod(List.of(m1)));
        assertNull(CarSicknessHooks.selectUniqueMethod(List.of()));
        assertNull(CarSicknessHooks.selectUniqueMethod(List.of(m1, m2)));
        assertNull(CarSicknessHooks.selectUniqueMethod(null));
    }

    @Test
    public void corePatchLowTargetSdkInstallFlagAndPrepareResolvers() throws Exception {
        assertEquals(0x01000000, CorePatchHooks.INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK);
        assertEquals(0x01000000, CorePatchHooks.withLowTargetSdkBypassFlag(0));
        assertEquals(0x01000002, CorePatchHooks.withLowTargetSdkBypassFlag(0x00000002));
        assertEquals(0x01000002, CorePatchHooks.withLowTargetSdkBypassFlag(0x01000002));

        List<Method> uMethods = CorePatchHooks.resolvePreparePackageMethods(
                FakeInstallHelperU.class, FakeInstallRequest.class);
        assertEquals(1, uMethods.size());
        assertEquals("preparePackageLI", uMethods.get(0).getName());

        List<Method> bMethods = CorePatchHooks.resolvePreparePackageMethods(
                FakeInstallHelperB.class, FakeInstallRequest.class);
        assertEquals(1, bMethods.size());
        assertEquals("preparePackage", bMethods.get(0).getName());

        assertTrue(CorePatchHooks.resolvePreparePackageMethods(String.class, FakeInstallRequest.class).isEmpty());
        assertTrue(CorePatchHooks.resolvePreparePackageMethods(null, FakeInstallRequest.class).isEmpty());

        java.lang.reflect.Field argsField = CorePatchHooks.findInstanceField(FakeInstallRequest.class, "mInstallArgs");
        java.lang.reflect.Field flagsField = CorePatchHooks.findIntInstanceField(FakeInstallArgs.class, "mInstallFlags");
        assertNotNull(argsField);
        assertNotNull(flagsField);

        FakeInstallArgs args = new FakeInstallArgs(0x00000010);
        FakeInstallRequest req = new FakeInstallRequest(args);
        assertTrue(CorePatchHooks.addLowTargetSdkBypassFlag(req, argsField, flagsField));
        assertEquals(0x01000010, args.mInstallFlags);

        // Fallback dynamic mInstallFlags lookup when flagsField is null
        FakeInstallArgs args2 = new FakeInstallArgs(0x00000004);
        assertTrue(CorePatchHooks.addLowTargetSdkBypassFlag(new FakeInstallRequest(args2), argsField, null));
        assertEquals(0x01000004, args2.mInstallFlags);

        // Null mInstallArgs or null request safely returns false
        assertFalse(CorePatchHooks.addLowTargetSdkBypassFlag(new FakeInstallRequest(null), argsField, flagsField));
        assertFalse(CorePatchHooks.addLowTargetSdkBypassFlag(null, argsField, flagsField));
    }

    @Test
    public void lockscreenPinResolvesMiuiPinViewBeforeLegacyKeyguardPinView() {
        assertEquals("com.android.keyguard.widget.MiuiKeyguardPINView", LockscreenPinHooks.MIUI_PIN_VIEW);
        assertEquals("com.android.keyguard.KeyguardPINView", LockscreenPinHooks.LEGACY_PIN_VIEW);
        assertEquals("com.android.keyguard.NumPadKey", LockscreenPinHooks.NUM_PAD_KEY);

        ClassLoader cl = getClass().getClassLoader();
        // A build can carry both keypads and show either of them, so both are hooked
        assertEquals(List.of(FakeMiuiPinView.class, FakeLegacyPinView.class), LockscreenPinHooks.resolvePinViewClasses(
                cl, FakeMiuiPinView.class.getName(), FakeLegacyPinView.class.getName()));
        // Legacy KeyguardPINView alone when MiuiKeyguardPINView is absent
        assertEquals(List.of(FakeLegacyPinView.class), LockscreenPinHooks.resolvePinViewClasses(
                cl, "com.android.keyguard.widget.AbsentMiuiPinView", FakeLegacyPinView.class.getName()));
        // Skips non-View classes and View subclasses without onFinishInflate
        assertEquals(List.of(FakeLegacyPinView.class), LockscreenPinHooks.resolvePinViewClasses(
                cl, String.class.getName(), FakeViewWithoutInflate.class.getName(), FakeLegacyPinView.class.getName()));
        assertTrue(LockscreenPinHooks.resolvePinViewClasses(
                cl, "com.android.keyguard.widget.AbsentA", "com.android.keyguard.AbsentB").isEmpty());
        assertNull(LockscreenPinHooks.ownerOf("not a keypad", List.of(FakeMiuiPinView.class, FakeLegacyPinView.class)));
        assertEquals(String.class, LockscreenPinHooks.ownerOf("both", List.of(String.class, CharSequence.class)));

        Method miuiInflate = LockscreenPinHooks.findLifecycleMethod(FakeMiuiPinView.class, "onFinishInflate");
        assertNotNull(miuiInflate);
        assertEquals(FakeMiuiPinView.class, miuiInflate.getDeclaringClass());
        // Inherited startAppearAnimation is still discovered on subclass
        Method inheritedAppear = LockscreenPinHooks.findLifecycleMethod(FakeMiuiPinView.class, "startAppearAnimation");
        assertNotNull(inheritedAppear);
        assertEquals(FakeLegacyPinView.class, inheritedAppear.getDeclaringClass());
        assertNull(LockscreenPinHooks.findLifecycleMethod(FakeViewWithoutInflate.class, "onFinishInflate"));
    }

    @Test
    public void guardAndSecurityRootCheckOffTargets() throws Exception {
        assertEquals("root manager found: ", GuardHooks.ROOT_MANAGER_ANCHOR);
        assertEquals("/system/bin/", GuardHooks.ROOT_LEGACY_ANCHOR);

        Method mgr1 = FakeGuardRootChecks.class.getDeclaredMethod("rootManagerFound");
        Method mgr2 = FakeGuardRootChecks.class.getDeclaredMethod("rootManagerDup");
        Method leg1 = FakeGuardRootChecks.class.getDeclaredMethod("legacySuCheck");
        Method leg2 = FakeGuardRootChecks.class.getDeclaredMethod("legacyTagsCheck");

        // GuardHooks: unique manager match takes precedence and skips legacy
        assertEquals(List.of(mgr1), GuardHooks.selectGuardRootCheckMethods(List.of(mgr1), List.of(leg1, leg2)));
        // Missing or ambiguous manager match falls back to legacy
        assertEquals(List.of(leg1, leg2), GuardHooks.selectGuardRootCheckMethods(List.of(), List.of(leg1, leg2)));
        assertEquals(List.of(leg1), GuardHooks.selectGuardRootCheckMethods(List.of(mgr1, mgr2), List.of(leg1)));
        assertTrue(GuardHooks.selectGuardRootCheckMethods(List.of(), List.of()).isEmpty());
        assertTrue(GuardHooks.selectGuardRootCheckMethods(null, null).isEmpty());

        assertEquals("/system/bin/", SecurityHooks.ROOT_BIN_ANCHOR);
    }
}
