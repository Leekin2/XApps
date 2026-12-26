package io.github.leekin2.xnotify;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.media.audiofx.Visualizer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.After;
import org.junit.Test;

/** Unit tests covering XNotify stability, parsers, security boundaries, and zero-emoji compliance. */
public class XNotifyAuditTest {

    @After
    public void tearDown() {
        IconServer.shutdown();
    }

    @Test
    public void packageNameValidationRejectsTraversalAndMalformedNames() {
        assertTrue(AppCatalog.isValidPackageName("com.whatsapp"));
        assertTrue(AppCatalog.isValidPackageName("org.telegram.messenger"));
        assertTrue(AppCatalog.isValidPackageName("a.b_c-1"));
        assertFalse(AppCatalog.isValidPackageName(null));
        assertFalse(AppCatalog.isValidPackageName(""));
        assertFalse(AppCatalog.isValidPackageName("../etc/passwd"));
        assertFalse(AppCatalog.isValidPackageName("com..evil"));
        assertFalse(AppCatalog.isValidPackageName(".leading.dot"));
        assertFalse(AppCatalog.isValidPackageName("trailing.dot."));
        assertFalse(AppCatalog.isValidPackageName("com.foo;rm -rf /"));
        assertFalse(AppCatalog.isValidPackageName("com.foo/bar"));
        assertFalse(AppCatalog.isValidPackageName("a".repeat(256)));
    }

    @Test
    public void partHeaderParsingAndCatalogTitleDetection() {
        String title = AppCatalog.partTitle(AppCatalog.MARKER, 0, 3, "deadbeef12345678");
        AppCatalog.PartHeader header = AppCatalog.parsePartHeader(title);
        assertNotNull(header);
        assertEquals(AppCatalog.MARKER, header.kind);
        assertEquals(0, header.index);
        assertEquals(3, header.count);
        assertEquals("deadbeef12345678", header.id);

        assertTrue(AppCatalog.isCatalogPartTitle(title));
        assertTrue(AppCatalog.isCatalogPartTitle("Xiaomi 17 · " + title));
        assertFalse(AppCatalog.isCatalogPartTitle("Regular notification"));
        assertFalse(AppCatalog.isCatalogPartTitle(null));

        // Out-of-bounds and malformed headers rejected
        assertNull(AppCatalog.parsePartHeader(AppCatalog.MARKER + "|-1|3|abc"));
        assertNull(AppCatalog.parsePartHeader(AppCatalog.MARKER + "|3|3|abc"));
        assertNull(AppCatalog.parsePartHeader(AppCatalog.MARKER + "|0|0|abc"));
        assertNull(AppCatalog.parsePartHeader(AppCatalog.MARKER + "|0|9999|abc"));
        assertNull(AppCatalog.parsePartHeader("incomplete|0|1"));
        assertNull(AppCatalog.parsePartHeader(AppCatalog.MARKER + "|x|2|abc"));
    }

    @Test
    public void catalogParseChunksAndIconAddress() {
        String payload = AppCatalog.ICON_LINE + "\t192.168.1.5:41234/tok#mac\n"
                + "com.whatsapp\tWhatsApp\n"
                + "../bad.pkg\tEvil\n"
                + "org.telegram.messenger\tTelegram\r\n";
        assertEquals("192.168.1.5:41234/tok#mac", AppCatalog.iconAddress(payload));
        Map<String, String> parsed = AppCatalog.parse(payload);
        assertEquals(2, parsed.size());
        assertEquals("WhatsApp", parsed.get("com.whatsapp"));
        assertEquals("Telegram", parsed.get("org.telegram.messenger"));
        assertFalse(parsed.containsKey("../bad.pkg"));

        // Chunking preserves all lines within CHUNK size
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            big.append("com.example.app").append(i).append('\t').append("Example App ").append(i).append('\n');
        }
        List<String> parts = AppCatalog.chunks(big.toString());
        assertTrue(parts.size() > 1);
        StringBuilder rejoined = new StringBuilder();
        for (String p : parts) {
            assertTrue(p.length() <= AppCatalog.CHUNK + 64);
            rejoined.append(p);
        }
        assertEquals(big.toString(), rejoined.toString());
    }

    @Test
    public void chargeIslandFormatPowerValidatesUnitsAndBounds() {
        // 5 A (5,000,000 uA) at 4400 mV = 22.0 W -> ">= 10W rounds to whole watts"
        assertEquals("22 W", ChargeIsland.formatPower(5_000_000, 4400));
        // Negative current convention (-2,000,000 uA) at 4200 mV = 8.4 W
        assertEquals("8.4 W", ChargeIsland.formatPower(-2_000_000, 4200));
        // Trickle < 20 mA rejected (prevents false rescaling spikes)
        assertNull(ChargeIsland.formatPower(15_000, 4200));
        assertNull(ChargeIsland.formatPower(0, 4200));
        assertNull(ChargeIsland.formatPower(Integer.MIN_VALUE, 4200));
        assertNull(ChargeIsland.formatPower(2_000_000, 0));
        // Unrealistic > 300 W rejected
        assertNull(ChargeIsland.formatPower(100_000_000, 4500));
    }

    @Test
    public void musicSpectrumAnalyseFftIsSafeAndFrequencySelective() {
        float[] out = new float[4];
        // Null/empty/invalid samplingRate never throw
        MusicSpectrum.analyseFft(null, 44100_000, out);
        MusicSpectrum.analyseFft(new byte[4], 44100_000, out);
        MusicSpectrum.analyseFft(new byte[128], 0, out);

        // 128-byte FFT -> 64 bins at 44.1 kHz (Nyquist 22050 Hz -> ~344 Hz/bin).
        // Put strong energy in bin 1 (bass/low-mid) and zero in high bins.
        byte[] fft = new byte[128];
        fft[2] = 100;
        fft[3] = 0;
        MusicSpectrum.analyseFft(fft, 44_100_000, out);
        assertTrue("Expected low band energy > 0.5, got " + out[0], out[0] > 0.5f);
        assertEquals(0f, out[3], 0.001f);
        for (float level : out) {
            assertTrue(level >= 0f && level <= 1f);
        }
    }

    @Test
    public void iconServerIpv4ParsingAndAuthenticatedLoopbackRoundtrip() {
        assertArrayEquals(new byte[]{(byte) 192, (byte) 168, 1, 10}, IconServer.parseIpv4("192.168.1.10"));
        assertArrayEquals(new byte[]{127, 0, 0, 1}, IconServer.parseIpv4("127.0.0.1"));
        assertNull(IconServer.parseIpv4(null));
        assertNull(IconServer.parseIpv4("192.168.01.1")); // leading zero rejected
        assertNull(IconServer.parseIpv4("256.0.0.1"));
        assertNull(IconServer.parseIpv4("1.2.3"));
        assertNull(IconServer.parseIpv4("example.com"));

        String payload = "com.whatsapp\tAAAA\norg.telegram.messenger\tBBBB\n";
        String address = IconServer.serveOn("127.0.0.1", payload);
        assertNotNull(address);
        // Loopback rejected when allowLoopback=false
        assertNull(IconServer.fetch(address, false));
        // Wrong token rejected
        String wrongToken = address.replace("/", "/00000000000000000000000000000000");
        assertNull(IconServer.fetch(wrongToken, true));
        // Valid fetch succeeds once
        assertEquals(payload, IconServer.fetch(address, true));
        // One-time token cannot be replayed
        assertNull(IconServer.fetch(address, true));
    }

    private static final class ConsumerDismissLayout {
        void performDismissAllAnimations(ArrayList<?> views, boolean anim, Consumer<Boolean> done) { }
    }

    private static final class RunnableDismissLayout {
        void performDismissAllAnimations(List<?> views, boolean anim, Runnable done) { }
    }

    @Test
    public void clearParticlesFindsConsumerAndRunnableDismissVariants() {
        Method m1 = ClearParticles.findDismissAllMethod(ConsumerDismissLayout.class);
        assertNotNull(m1);
        assertEquals(Consumer.class, m1.getParameterTypes()[2]);

        Method m2 = ClearParticles.findDismissAllMethod(RunnableDismissLayout.class);
        assertNotNull(m2);
        assertEquals(Runnable.class, m2.getParameterTypes()[2]);
    }

    private interface FakeNotifiDevice { }

    private static final class FakeStrategy {
        interface DynamicListener {
            void onCacheDeviceFound(FakeNotifiDevice d);
            void onDeviceLost(FakeNotifiDevice d);
            void x(FakeNotifiDevice d);
        }
    }

    private static final class ValidBindingModel {
        void customRegister(FakeStrategy.DynamicListener listener) { }
    }

    private static final class InvalidStaticBindingModel {
        static void customRegister(FakeStrategy.DynamicListener listener) { }
    }

    @Test
    public void receiveScreenBindingResolvesStructurallyAndInvalidatesCacheOnFingerprintChange() throws Exception {
        Class<?> listener = ReceiveScreenBinding.findListenerInterface(FakeStrategy.class, FakeNotifiDevice.class);
        assertEquals(FakeStrategy.DynamicListener.class, listener);

        Method m = ReceiveScreenBinding.validateRegisterMethod(
                ValidBindingModel.class, "customRegister", FakeStrategy.DynamicListener.class);
        assertNotNull(m);
        assertEquals("customRegister", m.getName());

        boolean threw = false;
        try {
            ReceiveScreenBinding.validateRegisterMethod(
                    InvalidStaticBindingModel.class, "customRegister", FakeStrategy.DynamicListener.class);
        } catch (NoSuchMethodException expected) {
            threw = true;
        }
        assertTrue(threw);

        // Cold-start dataDir cache resolution (when ActivityThread.currentApplication() is null)
        Path tmpDataDir = Files.createTempDirectory("xnotify_datadir_test");
        File cacheFile = ReceiveScreenBinding.cacheFileFor(tmpDataDir.toString(), null);
        assertNotNull(cacheFile);
        assertEquals("xnotify_milink_receive.cache", cacheFile.getName());
        assertEquals("code_cache", cacheFile.getParentFile().getName());
        try {
            ReceiveScreenBinding.Symbols syms = new ReceiveScreenBinding.Symbols(
                    "a.b$c", "a.m", "reg", "cch", "fnd", "onF", "rt");
            ReceiveScreenBinding.saveCache(cacheFile, "v1|/apk|100|200", syms);
            ReceiveScreenBinding.Symbols hit = ReceiveScreenBinding.loadCache(cacheFile, "v1|/apk|100|200");
            assertNotNull(hit);
            assertEquals("reg", hit.registerMethod);
            assertEquals("rt", hit.routeMethod);
            // Updated APK timestamp or length must invalidate cache immediately
            assertNull(ReceiveScreenBinding.loadCache(cacheFile, "v1|/apk|101|200"));
            assertNull(ReceiveScreenBinding.loadCache(cacheFile, "v1|/apk|100|201"));
        } finally {
            cacheFile.delete();
            File parent = cacheFile.getParentFile();
            if (parent != null) parent.delete();
            Files.deleteIfExists(tmpDataDir);
        }
    }

    @Test
    public void receiveScreenBindingResolvesAcrossMultipleDexFilesWithRenamedR8Symbols() throws Exception {
        String notifPkg = "Lcom/miui/circulate/world/ui/connectivitysettings/Notification/";
        String strategy = notifPkg + "DeviceReceiveStrategy;";
        String listener = notifPkg + "DeviceReceiveStrategy$z;";
        String runnableInner = notifPkg + "DeviceReceiveStrategy$9;";
        String manager = notifPkg + "q;";
        String helper = "Lcom/miui/circulate/world/ui/connectivitysettings/ConnectivityHelper;";
        String search = "Lcom/milink/data/SettingSearchProvider;";
        String device = "Lcom/xiaomi/dist/notification/discover/NotifiDevice;";
        String iDevListener = "Lcom/xiaomi/dist/notification/discover/NotificationTransDeviceManager$IDeviceListener;";

        // DEX 1 owns DeviceReceiveStrategy and SettingSearchProvider ONLY.
        MiniDex dex1 = new MiniDex();
        int mReg = dex1.methodId(manager, "regM", "(" + listener + ")V");
        int mCached = dex1.methodId(manager, "cchM", "()Ljava/util/List;");
        int mOuterCheck = dex1.methodId(helper, "visGate", "(Landroid/content/Context;)Z");
        int mRouteGate = dex1.methodId(helper, "rtGate", "(Landroid/content/Context;)Z");
        int sShareExtra = dex1.str("extra_pref_key:text_pref_key_share_notification");
        int sFeatureAct = dex1.str("com.miui.circulate.world.ui.connectivitysettings.Notification.FeatureNotificationActivity");
        dex1.addClass(strategy, 0x1, List.of(),
                List.of(dex1.fieldId(strategy, "mgr", manager)),
                List.of(new int[]{dex1.methodId(strategy, "prepare", "()V"), 0x1}),
                List.of(new short[]{
                        0x0071, (short) mReg, 0x0000,
                        0x0071, (short) mCached, 0x0000,
                        0x000e
                }));
        dex1.addClass(search, 0x1, List.of(), List.of(),
                List.of(new int[]{dex1.methodId(search, "a", "()Ljava/util/List;"), 0x1}),
                List.of(new short[]{
                        0x0071, (short) mOuterCheck, 0x0000,
                        0x0071, (short) mRouteGate, 0x0000,
                        0x001a, (short) sShareExtra,
                        0x001a, (short) sFeatureAct,
                        0x000e
                }));

        // DEX 2 owns ConnectivityHelper, DeviceReceiveStrategy$z, DeviceReceiveStrategy$9, and Notification.q!
        MiniDex dex2 = new MiniDex();
        int mCached2 = dex2.methodId(manager, "cchM", "()Ljava/util/List;");
        int mFound2 = dex2.methodId(manager, "fndM", "()Ljava/util/List;");
        int mOnCache = dex2.methodId(listener, "onCacheDeviceFound", "(" + device + ")V");
        int mOnLost = dex2.methodId(listener, "onDeviceLost", "(" + device + ")V");
        int mOnFound = dex2.methodId(listener, "onFM", "(" + device + ")V");
        int sMiConnect = dex2.str("com.xiaomi.mi_connect_service");
        dex2.addClass(listener, 0x0601, List.of(), List.of(),
                List.of(new int[]{mOnCache, 0x0401}, new int[]{mOnLost, 0x0401}, new int[]{mOnFound, 0x0401}),
                List.of(new short[0], new short[0], new short[0]));
        dex2.addClass(runnableInner, 0x1, List.of("Ljava/lang/Runnable;"), List.of(),
                List.of(new int[]{dex2.methodId(runnableInner, "run", "()V"), 0x1}),
                List.of(new short[]{
                        0x006e, (short) mCached2, 0x0000,
                        0x006e, (short) mFound2, 0x0000,
                        0x000e
                }));
        dex2.addClass(manager, 0x1, List.of(iDevListener),
                List.of(dex2.fieldId(manager, "cb", listener)),
                List.of(new int[]{dex2.methodId(manager, "onDeviceFound", "(" + device + ")V"), 0x1}),
                List.of(new short[]{
                        0x0072, (short) mOnCache, 0x0000,
                        0x0072, (short) mOnFound, 0x0000,
                        0x000e
                }));
        dex2.addClass(helper, 0x1, List.of(), List.of(),
                List.of(
                        new int[]{dex2.methodId(helper, "visGate", "(Landroid/content/Context;)Z"), 0x9},
                        new int[]{dex2.methodId(helper, "rtGate", "(Landroid/content/Context;)Z"), 0x9}),
                List.of(
                        new short[]{0x001a, (short) sMiConnect, 0x000e},
                        new short[]{0x000e}));

        Path tmpDir = Files.createTempDirectory("xnotify_multidex_test");
        File apk = tmpDir.resolve("synthetic_multidex.apk").toFile();
        File cacheFile = ReceiveScreenBinding.cacheFileFor(tmpDir.toString(), null);
        try {
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(apk))) {
                zos.putNextEntry(new ZipEntry("classes.dex"));
                zos.write(dex1.build());
                zos.closeEntry();
                zos.putNextEntry(new ZipEntry("classes2.dex"));
                zos.write(dex2.build());
                zos.closeEntry();
            }
            ReceiveScreenBinding.Symbols s = ReceiveScreenBinding.resolveSymbols(apk, cacheFile);
            assertNotNull("Expected cross-DEX resolution to succeed", s);
            assertTrue(s.hasDeviceListBinding());
            assertTrue(s.hasRouteMethod());
            assertEquals("com.miui.circulate.world.ui.connectivitysettings.Notification.DeviceReceiveStrategy$z", s.listenerClass);
            assertEquals("com.miui.circulate.world.ui.connectivitysettings.Notification.q", s.managerClass);
            assertEquals("regM", s.registerMethod);
            assertEquals("cchM", s.cachedMethod);
            assertEquals("fndM", s.foundMethod);
            assertEquals("onFM", s.onFoundMethod);
            assertEquals("rtGate", s.routeMethod);
            assertTrue("Expected dataDir code_cache file to be written", cacheFile != null && cacheFile.isFile());
        } finally {
            apk.delete();
            if (cacheFile != null) {
                cacheFile.delete();
                if (cacheFile.getParentFile() != null) cacheFile.getParentFile().delete();
            }
            Files.deleteIfExists(tmpDir);
        }
    }

    /** Minimal DEX generator for cross-DEX structural resolver unit tests. */
    private static final class MiniDex {
        private final List<String> strings = new ArrayList<>();
        private final Map<String, Integer> strMap = new LinkedHashMap<>();
        private final List<String> types = new ArrayList<>();
        private final Map<String, Integer> typeMap = new LinkedHashMap<>();
        private final List<String> protos = new ArrayList<>();
        private final Map<String, Integer> protoMap = new LinkedHashMap<>();
        private final List<int[]> fields = new ArrayList<>();
        private final List<int[]> methods = new ArrayList<>();
        private final List<ClassSpec> classes = new ArrayList<>();

        private static final class ClassSpec {
            final int typeIdx, access;
            final List<Integer> ifaces;
            final List<Integer> instanceFields;
            final List<int[]> virtualMethods; // [mid, acc]
            final List<short[]> methodInsns;
            ClassSpec(int t, int a, List<Integer> i, List<Integer> f, List<int[]> m, List<short[]> c) {
                typeIdx = t; access = a; ifaces = i; instanceFields = f; virtualMethods = m; methodInsns = c;
            }
        }

        int str(String s) {
            Integer id = strMap.get(s);
            if (id != null) return id;
            int idx = strings.size();
            strings.add(s);
            strMap.put(s, idx);
            return idx;
        }

        int type(String desc) {
            Integer id = typeMap.get(desc);
            if (id != null) return id;
            str(desc);
            int idx = types.size();
            types.add(desc);
            typeMap.put(desc, idx);
            return idx;
        }

        int proto(String sig) {
            Integer id = protoMap.get(sig);
            if (id != null) return id;
            int close = sig.indexOf(')');
            type(sig.substring(close + 1));
            for (String p : splitParams(sig.substring(1, close))) type(p);
            str("V");
            int idx = protos.size();
            protos.add(sig);
            protoMap.put(sig, idx);
            return idx;
        }

        int fieldId(String owner, String name, String desc) {
            int idx = fields.size();
            fields.add(new int[]{type(owner), type(desc), str(name)});
            return idx;
        }

        int methodId(String owner, String name, String sig) {
            int idx = methods.size();
            methods.add(new int[]{type(owner), proto(sig), str(name)});
            return idx;
        }

        void addClass(String desc, int acc, List<String> ifaces, List<Integer> instFields,
                List<int[]> vMethods, List<short[]> insns) {
            List<Integer> ifaceIds = new ArrayList<>();
            for (String i : ifaces) ifaceIds.add(type(i));
            classes.add(new ClassSpec(type(desc), acc, ifaceIds, instFields, vMethods, insns));
        }

        byte[] build() {
            int stringIdsOff = 112;
            int typeIdsOff = stringIdsOff + strings.size() * 4;
            int protoIdsOff = typeIdsOff + types.size() * 4;
            int fieldIdsOff = protoIdsOff + protos.size() * 12;
            int methodIdsOff = fieldIdsOff + fields.size() * 8;
            int classDefsOff = methodIdsOff + methods.size() * 8;
            int dataStart = classDefsOff + classes.size() * 32;

            ByteArrayOutputStream data = new ByteArrayOutputStream();
            int[] strDataOff = new int[strings.size()];
            for (int i = 0; i < strings.size(); i++) {
                strDataOff[i] = dataStart + data.size();
                byte[] utf8 = strings.get(i).getBytes(StandardCharsets.UTF_8);
                writeUleb128(data, utf8.length);
                data.write(utf8, 0, utf8.length);
                data.write(0);
            }
            int[] protoParamsOff = new int[protos.size()];
            for (int i = 0; i < protos.size(); i++) {
                String sig = protos.get(i);
                List<String> ps = splitParams(sig.substring(1, sig.indexOf(')')));
                if (!ps.isEmpty()) {
                    align4(data, dataStart);
                    protoParamsOff[i] = dataStart + data.size();
                    writeU32(data, ps.size());
                    for (String p : ps) writeU16(data, type(p));
                }
            }
            int[] classIfacesOff = new int[classes.size()];
            int[] classDataOff = new int[classes.size()];
            for (int i = 0; i < classes.size(); i++) {
                ClassSpec cs = classes.get(i);
                if (!cs.ifaces.isEmpty()) {
                    align4(data, dataStart);
                    classIfacesOff[i] = dataStart + data.size();
                    writeU32(data, cs.ifaces.size());
                    for (int tid : cs.ifaces) writeU16(data, tid);
                }
                int[] codeOffs = new int[cs.virtualMethods.size()];
                for (int m = 0; m < cs.virtualMethods.size(); m++) {
                    short[] insns = cs.methodInsns.get(m);
                    if (insns.length > 0) {
                        align4(data, dataStart);
                        codeOffs[m] = dataStart + data.size();
                        writeU16(data, 4); writeU16(data, 0); writeU16(data, 0); writeU16(data, 0);
                        writeU32(data, 0);
                        writeU32(data, insns.length);
                        for (short u : insns) writeU16(data, u & 0xffff);
                    }
                }
                classDataOff[i] = dataStart + data.size();
                writeUleb128(data, 0);
                writeUleb128(data, cs.instanceFields.size());
                writeUleb128(data, 0);
                writeUleb128(data, cs.virtualMethods.size());
                int prevF = 0;
                for (int fid : cs.instanceFields) {
                    writeUleb128(data, fid - prevF);
                    writeUleb128(data, 0x2);
                    prevF = fid;
                }
                int prevM = 0;
                for (int m = 0; m < cs.virtualMethods.size(); m++) {
                    int mid = cs.virtualMethods.get(m)[0];
                    writeUleb128(data, mid - prevM);
                    writeUleb128(data, cs.virtualMethods.get(m)[1]);
                    writeUleb128(data, codeOffs[m]);
                    prevM = mid;
                }
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(new byte[]{'d', 'e', 'x', '\n', '0', '3', '5', 0}, 0, 8);
            while (out.size() < 56) out.write(0);
            writeU32(out, strings.size()); writeU32(out, stringIdsOff);
            writeU32(out, types.size()); writeU32(out, typeIdsOff);
            writeU32(out, protos.size()); writeU32(out, protoIdsOff);
            writeU32(out, fields.size()); writeU32(out, fieldIdsOff);
            writeU32(out, methods.size()); writeU32(out, methodIdsOff);
            writeU32(out, classes.size()); writeU32(out, classDefsOff);
            writeU32(out, data.size()); writeU32(out, dataStart);

            for (int off : strDataOff) writeU32(out, off);
            for (String desc : types) writeU32(out, str(desc));
            for (int i = 0; i < protos.size(); i++) {
                String sig = protos.get(i);
                writeU32(out, str("V"));
                writeU32(out, type(sig.substring(sig.indexOf(')') + 1)));
                writeU32(out, protoParamsOff[i]);
            }
            for (int[] f : fields) { writeU16(out, f[0]); writeU16(out, f[1]); writeU32(out, f[2]); }
            for (int[] m : methods) { writeU16(out, m[0]); writeU16(out, m[1]); writeU32(out, m[2]); }
            for (int i = 0; i < classes.size(); i++) {
                ClassSpec cs = classes.get(i);
                writeU32(out, cs.typeIdx); writeU32(out, cs.access); writeU32(out, -1);
                writeU32(out, classIfacesOff[i]); writeU32(out, -1); writeU32(out, 0);
                writeU32(out, classDataOff[i]); writeU32(out, 0);
            }
            byte[] tail = data.toByteArray();
            out.write(tail, 0, tail.length);
            return out.toByteArray();
        }

        private static List<String> splitParams(String s) {
            List<String> out = new ArrayList<>();
            int i = 0;
            while (i < s.length()) {
                int start = i;
                while (s.charAt(i) == '[') i++;
                if (s.charAt(i) == 'L') {
                    int semi = s.indexOf(';', i);
                    out.add(s.substring(start, semi + 1));
                    i = semi + 1;
                } else {
                    out.add(s.substring(start, i + 1));
                    i++;
                }
            }
            return out;
        }

        private static void align4(ByteArrayOutputStream b, int base) {
            while (((base + b.size()) & 3) != 0) b.write(0);
        }

        private static void writeU16(ByteArrayOutputStream b, int v) {
            b.write(v & 0xff); b.write((v >>> 8) & 0xff);
        }

        private static void writeU32(ByteArrayOutputStream b, int v) {
            b.write(v & 0xff); b.write((v >>> 8) & 0xff); b.write((v >>> 16) & 0xff); b.write((v >>> 24) & 0xff);
        }

        private static void writeUleb128(ByteArrayOutputStream b, int v) {
            do {
                int part = v & 0x7f;
                v >>>= 7;
                if (v != 0) part |= 0x80;
                b.write(part);
            } while (v != 0);
        }
    }

    @Test
    public void turkishSearchNormalizationAndAddToGroupVerifyParent() throws Exception {
        // Turkish dotted capital 'İ' (U+0130) must match lowercase 'i' queries after stripping U+0307.
        assertEquals("işcep", XNotifyModule.normalizeSearchText("İşCep"));
        assertTrue(XNotifyModule.normalizeSearchText("İşCep")
                .contains(XNotifyModule.normalizeSearchText("işcep")));
        assertTrue(XNotifyModule.normalizeSearchText("İstanbulkart")
                .contains(XNotifyModule.normalizeSearchText("istanbul")));
        assertTrue(XNotifyModule.normalizeSearchText("INSTAGRAM")
                .contains(XNotifyModule.normalizeSearchText("insta")));
        assertEquals("", XNotifyModule.normalizeSearchText(null));

        // ChargeIsland remaining duration floor >= 1000 ms (never truncates duration/1000 to 0)
        assertEquals(1_000L, ChargeIsland.computeRemainingDurationMs(10_000L, 1_000L, 10_600L));
        assertEquals(1_000L, ChargeIsland.computeRemainingDurationMs(10_000L, 1_000L, 12_000L));
        assertEquals(4_000L, ChargeIsland.computeRemainingDurationMs(10_000L, 1_000L, 7_000L));
        // Stock wireless duration (10_000 ms) recognized in fallback when plugged extra unavailable
        assertTrue(ChargeIsland.detectWirelessFromFallback(10_000L, 0));
        assertFalse(ChargeIsland.detectWirelessFromFallback(5_000L, 0));
        assertTrue(ChargeIsland.isPowerCacheFresh(1_000L, 1_499L));
        assertFalse(ChargeIsland.isPowerCacheFresh(1_000L, 1_500L));
        assertFalse(ChargeIsland.isPowerCacheFresh(-1L, 1_000L));

        // addToGroup must skip unrelated void(Preference) methods until getParent() == group holds!
        FakePref pref = new FakePref();
        FakeObfuscatedPreferenceGroup group = new FakeObfuscatedPreferenceGroup();
        XNotifyModule.addToGroup(group, pref);
        assertEquals(group, pref.getParent());
        assertTrue(group.added.contains(pref));

        // SystemUiPlugin snapshot safely tolerates ConcurrentModificationException and filters systemUi.
        ClassLoader selfLoader = XNotifyAuditTest.class.getClassLoader();
        ClassLoader fakePlugin = new ClassLoader(selfLoader) {};
        Map<String, Object> flakyMap = new java.util.HashMap<>() {
            private int calls;
            @Override public java.util.Collection<Object> values() {
                if (calls++ == 0) throw new java.util.ConcurrentModificationException("simulated ArrayMap race");
                return List.of(selfLoader, fakePlugin, "not-a-loader");
            }
        };
        List<ClassLoader> snap = SystemUiPlugin.snapshotPluginLoaders(flakyMap, selfLoader);
        assertEquals(List.of(fakePlugin), snap);
    }

    private static final class FakePref {
        Object parent;
        @SuppressWarnings("unused")
        public Object getParent() { return parent; }
    }

    private static final class FakeObfuscatedPreferenceGroup {
        final List<FakePref> added = new ArrayList<>();
        @SuppressWarnings("unused")
        void a(FakePref p) { /* decoy void(Preference) that does NOT attach parent */ }
        @SuppressWarnings("unused")
        void k(FakePref p) { p.parent = this; added.add(p); }
    }

    @Test
    public void zeroEmojisAcrossAllXNotifyJavaSources() throws Exception {
        Path root = Paths.get("src/main/java/io/github/leekin2/xnotify");
        assertTrue("Expected xnotify java source dir at " + root.toAbsolutePath(), Files.isDirectory(root));
        Pattern emoji = Pattern.compile("[\\x{1F300}-\\x{1FAFF}\\u2600-\\u27BF]");
        List<String> hits = new ArrayList<>();
        try (var stream = Files.walk(root)) {
            stream.filter(Files::isRegularFile).forEach(file -> {
                try {
                    String text = Files.readString(file, StandardCharsets.UTF_8);
                    if (emoji.matcher(text).find()) hits.add(file.toString());
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }
        assertTrue("Found emojis in: " + hits, hits.isEmpty());
    }

    private static final class Android17Row {
        public boolean isHeadsUpState() { return true; }
    }

    private static final class LegacyRow {
        public boolean isHeadsUp() { return true; }
    }

    @Test
    public void replyHooksResolvesIsHeadsUpStateAndLegacyFallback() {
        Method m17 = ReplyHooks.findNoArgBoolMethod(Android17Row.class, "isHeadsUpState", "isHeadsUp");
        assertNotNull(m17);
        assertEquals("isHeadsUpState", m17.getName());

        Method mLegacy = ReplyHooks.findNoArgBoolMethod(LegacyRow.class, "isHeadsUpState", "isHeadsUp");
        assertNotNull(mLegacy);
        assertEquals("isHeadsUp", mLegacy.getName());
    }

    @Test
    public void milinkProcessFilterExcludesUnrelatedSubprocesses() {
        assertTrue(XNotifyModule.isMilinkTargetProcess("com.milink.crossdeviceservice"));
        assertTrue(XNotifyModule.isMilinkTargetProcess("com.milink.service:ui"));
        assertTrue(XNotifyModule.isMilinkTargetProcess("com.milink.service"));
        assertTrue(XNotifyModule.isMilinkTargetProcess(null));
        assertFalse(XNotifyModule.isMilinkTargetProcess("com.xiaomi.vtcamera"));
        assertFalse(XNotifyModule.isMilinkTargetProcess("com.milink.crossdeviceservice.file"));
        assertFalse(XNotifyModule.isMilinkTargetProcess("com.milink.service:provider"));
        assertFalse(XNotifyModule.isMilinkTargetProcess("com.milink.service.persistent"));

        assertTrue(XNotifyModule.isDistFileTargetProcess("com.milink.crossdeviceservice.file"));
        assertTrue(XNotifyModule.isDistFileTargetProcess("com.milink.crossdeviceservice"));
        assertTrue(XNotifyModule.isDistFileTargetProcess("com.milink.service"));
        assertTrue(XNotifyModule.isDistFileTargetProcess("com.milink.service:ui"));
        assertTrue(XNotifyModule.isDistFileTargetProcess("com.milink.service:core"));
        assertTrue(XNotifyModule.isDistFileTargetProcess("com.milink.service:provider"));
        assertTrue(XNotifyModule.isDistFileTargetProcess("com.milink.service.persistent"));
        assertTrue(XNotifyModule.isDistFileTargetProcess("com.xiaomi.vtcamera"));
        assertTrue(XNotifyModule.isDistFileTargetProcess(null));
        assertFalse(XNotifyModule.isDistFileTargetProcess("com.android.systemui"));
        assertFalse(XNotifyModule.isDistFileTargetProcess("com.android.settings"));
    }

    private static final class FakeDistFileUtil {
        @SuppressWarnings("unused")
        public static boolean isDeviceInWhitelist(Context context) { return false; }
        @SuppressWarnings("unused")
        public static boolean isDistFileDependenceSupported(Context context) { return false; }
    }

    private static final class WrongDistFileUtil {
        @SuppressWarnings("unused")
        public boolean isDeviceInWhitelist(Context context) { return false; }
    }

    @Test
    public void distFileWhitelistMethodLookupRequiresStaticBooleanSignature() {
        Method valid = XNotifyModule.findDistFileWhitelistMethod(FakeDistFileUtil.class);
        assertNotNull(valid);
        assertEquals("isDeviceInWhitelist", valid.getName());
        assertNull(XNotifyModule.findDistFileWhitelistMethod(WrongDistFileUtil.class));
        assertNull(XNotifyModule.findDistFileWhitelistMethod(Object.class));
        assertNull(XNotifyModule.findDistFileWhitelistMethod(null));
    }

    private static final class FakeMiuiPlusClient {
        @SuppressWarnings("unused")
        private static boolean isSupportRemoteControl() { return false; }
    }

    private static final class WrongMiuiPlusClient {
        @SuppressWarnings("unused")
        public boolean isSupportRemoteControl() { return false; }
    }

    private static final class WrongReturnMiuiPlusClient {
        @SuppressWarnings("unused")
        private static int isSupportRemoteControl() { return 0; }
    }

    @Test
    public void remoteControlWhitelistLookupRequiresPrivateOrPublicStaticBooleanZeroArg() {
        Method valid = XNotifyModule.findRemoteControlSupportMethod(FakeMiuiPlusClient.class);
        assertNotNull(valid);
        assertEquals("isSupportRemoteControl", valid.getName());
        assertNull(XNotifyModule.findRemoteControlSupportMethod(WrongMiuiPlusClient.class));
        assertNull(XNotifyModule.findRemoteControlSupportMethod(WrongReturnMiuiPlusClient.class));
        assertNull(XNotifyModule.findRemoteControlSupportMethod(Object.class));
        assertNull(XNotifyModule.findRemoteControlSupportMethod(null));

        assertTrue(XNotifyModule.isRemoteControlTargetProcess("com.milink.service:ui"));
        assertTrue(XNotifyModule.isRemoteControlTargetProcess("com.milink.service:core"));
        assertTrue(XNotifyModule.isRemoteControlTargetProcess("com.milink.service"));
        assertTrue(XNotifyModule.isRemoteControlTargetProcess(null));
        assertFalse(XNotifyModule.isRemoteControlTargetProcess("com.xiaomi.vtcamera"));
        assertFalse(XNotifyModule.isRemoteControlTargetProcess("com.milink.service:provider"));
        assertFalse(XNotifyModule.isRemoteControlTargetProcess("com.milink.crossdeviceservice.file"));
    }

    @Test
    public void musicSpectrumRejectsNonZeroVisualizerStatusCodes() {
        assertTrue(MusicSpectrum.isVisualizerSuccess(Visualizer.SUCCESS));
        assertTrue(MusicSpectrum.isVisualizerSuccess(
                Visualizer.SUCCESS, Visualizer.SUCCESS, Visualizer.SUCCESS, Visualizer.SUCCESS));
        assertFalse(MusicSpectrum.isVisualizerSuccess(Visualizer.ERROR));
        assertFalse(MusicSpectrum.isVisualizerSuccess(
                Visualizer.SUCCESS, Visualizer.SUCCESS, Visualizer.ERROR_INVALID_OPERATION, Visualizer.SUCCESS));
        assertFalse(MusicSpectrum.isVisualizerSuccess(
                Visualizer.SUCCESS, Visualizer.SUCCESS, Visualizer.SUCCESS, Visualizer.ERROR_DEAD_OBJECT));
        assertFalse(MusicSpectrum.isVisualizerSuccess(Visualizer.ERROR_BAD_VALUE));
        assertFalse(MusicSpectrum.isVisualizerSuccess((int[]) null));
    }

    @Test
    public void musicSpectrumDetectsNoCallbackAndSilentOffloadFft() {
        long start = 10_000L;
        // Before timeout: still probing, not timed out
        assertFalse(MusicSpectrum.isCaptureSilent(start + 500L, start, 0L, 0L));
        assertFalse(MusicSpectrum.isCaptureSilent(start + MusicSpectrum.NO_CALLBACK_FALLBACK_MS - 1L, start, 0L, 0L));
        // No FFT callbacks received past NO_CALLBACK_FALLBACK_MS -> silent fallback
        assertTrue(MusicSpectrum.isCaptureSilent(start + MusicSpectrum.NO_CALLBACK_FALLBACK_MS, start, 0L, 0L));

        // Callbacks arriving with all-zero FFT (Qualcomm offload / BT / AppOps muting)
        assertFalse(MusicSpectrum.isCaptureSilent(
                start + MusicSpectrum.SILENT_FALLBACK_MS - 1L, start, start + 1_750L, 0L));
        assertTrue(MusicSpectrum.isCaptureSilent(
                start + MusicSpectrum.SILENT_FALLBACK_MS, start, start + 1_790L, 0L));

        // Active live signal stays healthy
        assertFalse(MusicSpectrum.isCaptureSilent(start + 5_000L, start, start + 4_950L, start + 4_900L));

        // Quiet mid-song passage while callbacks keep arriving must NOT fall back to canned Lottie (v2 A5 fix)
        long lastSig = start + 5_000L;
        assertFalse(MusicSpectrum.isCaptureSilent(
                lastSig + MusicSpectrum.MID_SONG_SILENT_FALLBACK_MS, start, lastSig + 3_450L, lastSig));

        // Mid-song dropped callbacks (e.g. Visualizer preempted) -> fallback after NO_CALLBACK_FALLBACK_MS
        assertTrue(MusicSpectrum.isCaptureSilent(
                lastSig + MusicSpectrum.NO_CALLBACK_FALLBACK_MS, start, lastSig, lastSig));

        // Signal energy detection threshold
        assertFalse(MusicSpectrum.hasSignal(new float[]{0f, 0f, 0f, 0f}));
        assertFalse(MusicSpectrum.hasSignal(new float[]{0.001f, 0.004f, 0f, 0f}));
        assertTrue(MusicSpectrum.hasSignal(new float[]{0f, 0.2f, 0f, 0f}));
    }

    @Test
    public void musicSpectrumRenderModeTransitionsAndReuseCleanup() {
        // Playing starts in PROBING; failed capture or silent offload falls back to native HyperOS wave
        assertEquals(MusicSpectrum.RenderMode.FALLBACK_NATIVE,
                MusicSpectrum.nextRenderMode(MusicSpectrum.RenderMode.PROBING, true, false, false, false));
        assertEquals(MusicSpectrum.RenderMode.PROBING,
                MusicSpectrum.nextRenderMode(MusicSpectrum.RenderMode.PROBING, true, true, false, false));
        assertEquals(MusicSpectrum.RenderMode.FALLBACK_NATIVE,
                MusicSpectrum.nextRenderMode(MusicSpectrum.RenderMode.PROBING, true, true, false, true));

        // Confirmed non-zero FFT promotes to LIVE_BARS; dropped callbacks restore native wave,
        // while alive callbacks during quiet passages hold in LIVE_SILENT_HOLD.
        assertEquals(MusicSpectrum.RenderMode.LIVE_BARS,
                MusicSpectrum.nextRenderMode(MusicSpectrum.RenderMode.PROBING, true, true, true, false));
        assertEquals(MusicSpectrum.RenderMode.LIVE_SILENT_HOLD,
                MusicSpectrum.nextRenderMode(MusicSpectrum.RenderMode.LIVE_BARS, true, true, false, false));
        assertEquals(MusicSpectrum.RenderMode.FALLBACK_NATIVE,
                MusicSpectrum.nextRenderMode(MusicSpectrum.RenderMode.LIVE_BARS, true, true, false, true));

        // Paused state: transition LIVE_BARS / LIVE_SILENT_HOLD to resting IDLE_PAUSED;
        // keep native musicPause if probing/fallback.
        assertEquals(MusicSpectrum.RenderMode.IDLE_PAUSED,
                MusicSpectrum.nextRenderMode(MusicSpectrum.RenderMode.LIVE_BARS, false, false, false, false));
        assertEquals(MusicSpectrum.RenderMode.IDLE_PAUSED,
                MusicSpectrum.nextRenderMode(MusicSpectrum.RenderMode.LIVE_SILENT_HOLD, false, false, false, false));
        assertEquals(MusicSpectrum.RenderMode.FALLBACK_NATIVE,
                MusicSpectrum.nextRenderMode(MusicSpectrum.RenderMode.PROBING, false, false, false, false));
        assertEquals(MusicSpectrum.RenderMode.FALLBACK_NATIVE,
                MusicSpectrum.nextRenderMode(MusicSpectrum.RenderMode.FALLBACK_NATIVE, false, false, false, false));

        // Reprobe cooldown: quick reprobe on track/play state change, slower on steady redraw
        long fbAt = 20_000L;
        assertFalse(MusicSpectrum.shouldReprobeFromFallback(fbAt + 500L, fbAt, true));
        assertTrue(MusicSpectrum.shouldReprobeFromFallback(fbAt + MusicSpectrum.MIN_REPROBE_MS, fbAt, true));
        assertFalse(MusicSpectrum.shouldReprobeFromFallback(fbAt + MusicSpectrum.MIN_REPROBE_MS, fbAt, false));
        assertTrue(MusicSpectrum.shouldReprobeFromFallback(fbAt + MusicSpectrum.SILENT_REPROBE_MS, fbAt, false));

        // IslandIconViewHolder reuse cleanup: detach Bars whenever bound to non-music pic or hidden lottieView
        assertTrue(MusicSpectrum.isMusicPic("musicWave"));
        assertTrue(MusicSpectrum.isMusicPic("musicPause"));
        assertFalse(MusicSpectrum.isMusicPic("stopwatch"));
        assertFalse(MusicSpectrum.isMusicPic(null));

        assertFalse(MusicSpectrum.shouldDetachForBind("musicWave", true));
        assertFalse(MusicSpectrum.shouldDetachForBind("musicPause", true));
        assertTrue(MusicSpectrum.shouldDetachForBind("musicWave", false));
        assertTrue(MusicSpectrum.shouldDetachForBind("alarmSmall", true));
        assertTrue(MusicSpectrum.shouldDetachForBind(null, true));
    }

    @Test
    public void musicSpectrumMutedIdleAndBoundedFallbackReprobe() {
        assertTrue(MusicSpectrum.isMusicMuted(0, false));
        assertTrue(MusicSpectrum.isMusicMuted(-1, false));
        assertTrue(MusicSpectrum.isMusicMuted(10, true));
        assertFalse(MusicSpectrum.isMusicMuted(10, false));

        // Playing with STREAM_MUSIC == 0 or muted enters MUTED_IDLE from any prior state (never FALLBACK_NATIVE)
        assertEquals(MusicSpectrum.RenderMode.MUTED_IDLE,
                MusicSpectrum.nextRenderMode(MusicSpectrum.RenderMode.PROBING, true, true, false, false, false));
        assertEquals(MusicSpectrum.RenderMode.MUTED_IDLE,
                MusicSpectrum.nextRenderMode(MusicSpectrum.RenderMode.LIVE_BARS, true, true, true, true, false));
        assertEquals(MusicSpectrum.RenderMode.MUTED_IDLE,
                MusicSpectrum.nextRenderMode(MusicSpectrum.RenderMode.FALLBACK_NATIVE, true, true, false, false, true));

        // Paused while muted stays in MUTED_IDLE (resting 4 bars, no flicker back to native 5-bar musicPause)
        assertEquals(MusicSpectrum.RenderMode.MUTED_IDLE,
                MusicSpectrum.nextRenderMode(MusicSpectrum.RenderMode.MUTED_IDLE, false, true, false, false, false));
        // Unmuted after MUTED_IDLE transitions back to PROBING when playing
        assertEquals(MusicSpectrum.RenderMode.PROBING,
                MusicSpectrum.nextRenderMode(MusicSpectrum.RenderMode.MUTED_IDLE, true, false, true, false, false));

        // Bounded reprobe budget prevents infinite HAL churn while still recovering after transient silence
        assertTrue(MusicSpectrum.shouldScheduleFallbackReprobe(0));
        assertTrue(MusicSpectrum.shouldScheduleFallbackReprobe(MusicSpectrum.MAX_FALLBACK_REPROBES - 1));
        assertFalse(MusicSpectrum.shouldScheduleFallbackReprobe(MusicSpectrum.MAX_FALLBACK_REPROBES));
        assertFalse(MusicSpectrum.shouldScheduleFallbackReprobe(MusicSpectrum.MAX_FALLBACK_REPROBES + 1));
        assertFalse(MusicSpectrum.shouldScheduleFallbackReprobe(-1));
    }

    private static final class FakeSendController {
        @SuppressWarnings("unused")
        CustomSendRunnable onSendRemoteInputListener;

        static final class CustomSendRunnable implements Runnable {
            @SuppressWarnings("unused")
            FakeSendController owner;
            @Override public void run() { }
        }
    }

    @Test
    public void logLinesTellDevicesApartWithoutNamingThem() {
        String first = XNotifyModule.logId("My own phone");
        assertEquals(first, XNotifyModule.logId("My own phone"));
        assertFalse(first.equals(XNotifyModule.logId("My other tablet")));
        assertTrue(first, first.matches("#[0-9a-f]{6}"));
        assertEquals("?", XNotifyModule.logId(null));
        assertEquals("no region", XNotifyModule.regionForLog(null));
        assertEquals("no region", XNotifyModule.regionForLog(" "));
        assertFalse(XNotifyModule.regionForLog("tr").contains("tr"));
    }

    @Test
    public void replyHooksResolvesSendListenerWithoutHardcodedDollarOne() {
        Class<?> task = ReplyHooks.resolveSendRemoteInputTaskClass(
                FakeSendController.class, FakeSendController.class.getClassLoader());
        assertEquals(FakeSendController.CustomSendRunnable.class, task);

        Field outer = ReplyHooks.resolveOuterControllerField(task, FakeSendController.class);
        assertNotNull(outer);
        assertEquals("owner", outer.getName());
    }
}
