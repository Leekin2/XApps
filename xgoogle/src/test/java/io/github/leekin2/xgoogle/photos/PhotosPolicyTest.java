package io.github.leekin2.xgoogle.photos;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class PhotosPolicyTest {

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
