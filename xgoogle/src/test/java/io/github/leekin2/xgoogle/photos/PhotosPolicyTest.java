package io.github.leekin2.xgoogle.photos;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Test;

public final class PhotosPolicyTest {

    @Test
    public void rawMessageInfoDecoderFindsSubsequentFieldNumbers() {
        // Header: flags=1, fieldCount=4, oneofCount=1, hasBitsCount=1, 6 header ints=0.
        // Fields: (1, type=9|hasBits, presenceIdx=0), (2, oneof type=51, oneofIdx=0), (3, type=9), (4, type=9).
        String info = new String(new char[]{
                1, 4, 1, 1, 0, 0, 0, 0, 0, 0,
                1, 9 | 4096, 0,
                2, 51, 0,
                3, 9,
                4, 9
        });
        Object[] objects = new Object[]{"oneof_", "oneofCase_", "bitField0_", "itemsField", Object.class, "clientField", "modelField"};
        assertEquals("itemsField", PhotosPolicy.findRawMessageFieldName(info, objects, 1));
        assertEquals("clientField", PhotosPolicy.findRawMessageFieldName(info, objects, 3));
        assertEquals("modelField", PhotosPolicy.findRawMessageFieldName(info, objects, 4));
        assertNull(PhotosPolicy.findRawMessageFieldName(info, objects, 2));
        assertNull(PhotosPolicy.findRawMessageFieldName(info, objects, 99));
        assertNull(PhotosPolicy.findRawMessageFieldName(null, objects, 1));
    }

    @Test
    public void rejectsInvalidLength() {
        assertEquals(-1, PhotosPolicy.evaluate(null));
        assertEquals(-1, PhotosPolicy.evaluate(new byte[0]));
        assertEquals(-1, PhotosPolicy.evaluate(new byte[10]));
        assertEquals(-1, PhotosPolicy.evaluate(new byte[12]));
    }

    @Test
    public void evaluatesLocalOfferEligibility() {
        // v=1, op=5, m=1, x=1, b=1 -> out0=4, out1=0
        assertEquals(4, PhotosPolicy.evaluate(new byte[]{1, 5, 0, 0, 0, 1, 1, 0, 1, 0, 0}));
        // master off -> pass-through
        assertEquals(0, PhotosPolicy.evaluate(new byte[]{1, 5, 0, 0, 0, 0, 1, 0, 1, 0, 0}));
        // unlimited off -> pass-through
        assertEquals(0, PhotosPolicy.evaluate(new byte[]{1, 5, 0, 0, 0, 1, 0, 0, 1, 0, 0}));
    }

    @Test
    public void evaluatesTemporaryNativeUploadRouting() {
        // Verified ABI.md vector: [1,3,2,2,1,1,1,1,1,0,0] -> policy 2 (native)
        assertEquals(2, PhotosPolicy.evaluate(new byte[]{1, 3, 2, 2, 1, 1, 1, 1, 1, 0, 0}));
        // cap=2 -> policy 3 (modern compatibility)
        assertEquals(3, PhotosPolicy.evaluate(new byte[]{1, 3, 3, 2, 2, 1, 0, 1, 1, 0, 0}));
        // smart routing off -> pass-through
        assertEquals(0, PhotosPolicy.evaluate(new byte[]{1, 3, 2, 2, 1, 1, 1, 0, 1, 0, 0}));
    }

    @Test
    public void evaluatesPixelXlUploadPolicy() {
        // op=1, v=m=x=xb=1 -> policy 1
        assertEquals(1, PhotosPolicy.evaluate(new byte[]{1, 1, 0, 0, 0, 1, 1, 0, 0, 1, 0}));
        // op=2 cover validated -> policy 1
        assertEquals(1, PhotosPolicy.evaluate(new byte[]{1, 2, 1, 1, 0, 1, 1, 0, 0, 1, 0}));
        // op=4 processed result confirmed -> policy 1
        assertEquals(1, PhotosPolicy.evaluate(new byte[]{1, 4, 3, 3, 0, 1, 1, 1, 1, 1, 0}));
        // missing xb -> pass-through
        assertEquals(0, PhotosPolicy.evaluate(new byte[]{1, 1, 0, 0, 0, 1, 1, 0, 0, 0, 0}));
    }

    @Test
    public void evaluatesEditingFlagIndependently() {
        // v=1, e=1 -> out1=1 (256) even when backup gate off
        assertEquals(256, PhotosPolicy.evaluate(new byte[]{1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1}));
        // v=1, op=5 + e=2 -> out0=4, out1=2 -> 4 + 512 = 516
        assertEquals(516, PhotosPolicy.evaluate(new byte[]{1, 5, 0, 0, 0, 1, 1, 0, 1, 0, 2}));
        // v!=1 -> 0 even if e=1
        assertEquals(0, PhotosPolicy.evaluate(new byte[]{2, 5, 0, 0, 0, 1, 1, 0, 1, 0, 1}));
    }

    /** Photos 8.3 hid the upload task's cancel type: Reclaim must say so before it deletes the cloud copy. */
    @Test
    public void reclaimStopsBeforeDeletingWhenAnUploadSymbolIsMissing() {
        Map<String, String> found = new HashMap<>();
        for (String symbol : PhotosPolicy.RECLAIM_SYMBOLS.split(" ")) found.put(symbol, "x");
        assertNull(PhotosPolicy.missingReclaimSymbol(found));
        for (String symbol : PhotosPolicy.RECLAIM_SYMBOLS.split(" ")) {
            Map<String, String> without = new HashMap<>(found);
            without.remove(symbol);
            assertEquals(symbol, PhotosPolicy.missingReclaimSymbol(without));
        }
        assertEquals("#aahm.f0", PhotosPolicy.missingReclaimSymbol(new HashMap<>()));
        assertEquals("#aahm.f0", PhotosPolicy.missingReclaimSymbol(null));
    }

    /** A name the scan never looks for would switch Reclaim off for good. */
    @Test
    public void everyReclaimSymbolIsOneTheScanLooksFor() throws Exception {
        Matcher list = Pattern.compile("f1287\\(\"(#PhotoDownloadTask\\.m0 [^\"]+)\", \" \"\\)").matcher(engine());
        assertTrue("PhotosEngine's symbol list", list.find());
        Set<String> scanned = new HashSet<>(Arrays.asList(list.group(1).split(" ")));
        for (String symbol : PhotosPolicy.RECLAIM_SYMBOLS.split(" ")) assertTrue(symbol, scanned.contains(symbol));
    }

    /** The place name never showed: the query called the column one name and the reader asked for another. */
    @Test
    public void everyColumnReadByNameIsNamedInAQuery() throws Exception {
        String engine = engine();
        Matcher read = Pattern.compile("getColumnIndex\\(\"([^\"]+)\"\\)").matcher(engine);
        assertTrue(read.find());
        do {
            assertTrue(read.group(1), Pattern.compile("(?i) AS " + Pattern.quote(read.group(1)) + "\\b").matcher(engine).find());
        } while (read.find());
    }

    /** Photos 8.3 keeps an album's name in title_text and leaves title empty. */
    @Test
    public void albumSearchReadsTheNewTitleColumn() throws Exception {
        String engine = engine();
        assertFalse(engine.contains("FROM collections WHERE title LIKE"));
        assertTrue(engine.contains("FROM collections WHERE COALESCE(NULLIF(title_text,''),title) LIKE"));
    }

    /** The decompiler moved the step ahead of the read, so an export that had to resume always failed. */
    @Test
    public void exportFailuresAreCountedFromTheFirstLine() throws Exception {
        String count = function("f1500");
        assertTrue(count.indexOf("list.get(r10)") > 0);
        assertTrue(count.indexOf("list.get(r10)") < count.indexOf("r10++"));
    }

    /** The original gives up on a static method; the decompiler had turned that around. */
    @Test
    public void videoBoostResolverMustNotBeStatic() throws Exception {
        assertTrue(function("f391").contains("if (!Modifier.isStatic(methodInstance.getModifiers()) && methodInstance.getParameterTypes().length == 1)"));
    }

    /** Below five columns there is room for the place next to the date, same as in the day headers. */
    @Test
    public void scrollPillHidesThePlaceOnlyWhenTheGridIsDense() throws Exception {
        String pill = function("f438");
        assertFalse(pill.contains("r5 < 5"));
        Matcher dense = Pattern.compile("if \\(r5 >= 5 \\|\\| zEquals2?\\) \\{\\s+textView\\.setVisibility\\(8\\);").matcher(pill);
        assertTrue(dense.find());
        assertTrue("both copies of the block", dense.find());
    }

    /** Without the jump back, three alike photos became two overlapping pairs instead of one group. */
    @Test
    public void aPhotoThatJoinsAGroupDoesNotStartAnother() throws Exception {
        assertTrue(Pattern.compile("arrayList3\\.add\\(obj2\\);\\s+continue;").matcher(function("f1519")).find());
    }

    private static String function(String name) throws Exception {
        Matcher body = Pattern.compile("(?ms)^    public static \\S+ " + name + "\\(.*?^    }$").matcher(engine().replace("\r", ""));
        assertTrue(name, body.find());
        return body.group();
    }

    private static String engine() throws Exception {
        Path source = Path.of("src", "main", "java", "io", "github", "leekin2", "xgoogle", "photos", "PhotosEngine.java");
        if (!Files.isRegularFile(source)) source = Path.of("xgoogle").resolve(source);
        return Files.readString(source, StandardCharsets.UTF_8);
    }
}
