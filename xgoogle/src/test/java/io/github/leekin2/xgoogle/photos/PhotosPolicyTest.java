package io.github.leekin2.xgoogle.photos;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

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
}
