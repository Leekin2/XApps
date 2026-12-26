package io.github.leekin2.xgoogle.photos;

import java.util.Map;

/**
 * Pure Java implementation of the 11-byte Photos backup/routing policy ABI
 * (adapted from MrxSiN/PixelPhotosEvolved, MIT License).
 * Replaces spawning an external native binary with an exact, zero-overhead evaluation.
 */
public final class PhotosPolicy {

    /**
     * Every Google Photos class and member Reclaim uses to remove the cloud copy and then to upload
     * the file again (PhotosEngine f1167 and f919). The names are PhotosEngine's own lookup keys.
     */
    static final String RECLAIM_SYMBOLS =
            "#aahm.f0 #amud.f0 #bnda.f0 #bney.m0 #cdmo.get #cdmo.of #cnxj.f0 #noz.m0 #pht.f0 #pht.m0 "
            + "#tpx.m0 #tpx.m1 #ywm.m0 #yxd.f0 #yxq.m0 aahm ajzn amud bnda bnes bney calu caly calz "
            + "cawc cdmo cnxj noz pgo pht tpx yvp ywm yxd yxq "
            + "#abiy.m0 #alzs.m0 #cbug.m0 #cbzj.m0 #ccbt.f0 #cccb.m0 #cccb.m1 #cccp.f0 #cccp.f1 "
            + "#cccp.f2 #cccp.f3 #cccp.f4 #cccp.f5 #cccp.m0 #cccp.m1 #cccp.m2 #cccp.m3 #cccp.m4 "
            + "#cdmo.optget #cnes.f0 #cnew.f0 #cnfl.f0 #cxa #cxz #tnk.m0 #tqv.f0 #tqv.m0 #tqx.f0 "
            + "#tqx.f1 #trc.f0 abix abiy alzs cbug cbuy cbzj ccbt ccbz cccb cccp cccq ccxa cnes cnew "
            + "cnfl cxmy tnk tqv tqx trc";

    /**
     * The first symbol Reclaim would miss on this Photos version, or null when it has them all.
     * Asked before an item is touched: on Photos 8.3 the upload lookup failed and the job stopped
     * only after the cloud copy had been deleted.
     */
    static String missingReclaimSymbol(Map<?, ?> symbols) {
        for (String symbol : RECLAIM_SYMBOLS.split(" ")) {
            if (symbols == null || symbols.get(symbol) == null) {
                return symbol;
            }
        }
        return null;
    }

    /**
     * Evaluates the 11-byte policy input vector:
     * [0]=v, [1]=op, [2]=mc, [3]=ws, [4]=cap, [5]=m, [6]=x, [7]=s, [8]=b, [9]=xb, [10]=e.
     *
     * @return {@code out0 + out1 * 256}, or {@code -1} if {@code input} is null or not 11 bytes.
     */
    public static int evaluate(byte[] input) {
        if (input == null || input.length != 11) {
            return -1;
        }
        int v = input[0] & 0xFF;
        int op = input[1] & 0xFF;
        int mc = input[2] & 0xFF;
        int ws = input[3] & 0xFF;
        int cap = input[4] & 0xFF;
        int m = input[5] & 0xFF;
        int x = input[6] & 0xFF;
        int s = input[7] & 0xFF;
        int b = input[8] & 0xFF;
        int xb = input[9] & 0xFF;
        int e = input[10] & 0xFF;

        int out0 = 0;
        if (v == 1 && m == 1) {
            if (x == 1 && xb == 1 && (op == 1
                    || (op == 2 && mc == 1 && ws == 1)
                    || (op == 4 && mc == 3 && ws == 3 && s == 1 && b == 1))) {
                out0 = 1;
            } else if (s == 1 && b == 1 && op == 3 && ws == 2 && (mc == 2 || mc == 3) && (cap == 1 || cap == 2)) {
                out0 = cap + 1;
            } else if (x == 1 && b == 1 && op == 5) {
                out0 = 4;
            }
        }

        int out1 = (v == 1 && (e == 1 || e == 2)) ? e : 0;
        return out0 + (out1 * 256);
    }

    /**
     * Reads a protobuf lite {@code RawMessageInfo} base-13 encoded varint starting at {@code pos[0]}.
     */
    static int readRawMessageVarint(String info, int[] pos) {
        int index = pos[0];
        int value = info.charAt(index);
        int next = index + 1;
        if (value >= 55296) {
            int result = value & 8191;
            int cursor = next;
            int mult = 8192;
            while (true) {
                char c = info.charAt(cursor);
                cursor++;
                if (c < 55296) {
                    result |= c * mult;
                    next = cursor;
                    value = result;
                    break;
                }
                result |= (c & 8191) * mult;
                mult *= 8192;
            }
        }
        pos[0] = next;
        return value;
    }

    /**
     * Resolves a protobuf lite {@code RawMessageInfo} field name for {@code targetFieldNumber}.
     * Pure Java so JVM unit tests can exercise it without {@code compileOnly} Xposed classes.
     */
    static String findRawMessageFieldName(String info, Object[] objects, int targetFieldNumber) {
        if (info == null || objects == null || info.isEmpty()) {
            return null;
        }
        int[] pos = {0};
        readRawMessageVarint(info, pos);
        if (readRawMessageVarint(info, pos) == 0) {
            return null;
        }
        int oneofCount = readRawMessageVarint(info, pos);
        int hasBitsCount = readRawMessageVarint(info, pos);
        readRawMessageVarint(info, pos);
        readRawMessageVarint(info, pos);
        readRawMessageVarint(info, pos);
        readRawMessageVarint(info, pos);
        readRawMessageVarint(info, pos);
        readRawMessageVarint(info, pos);
        int objectsLength = objects.length;
        int infoLength = info.length();
        int objectCursor = (oneofCount * 2) + hasBitsCount;
        while (pos[0] < infoLength) {
            int fieldNumber = readRawMessageVarint(info, pos);
            int fieldTypeWithFlags = readRawMessageVarint(info, pos);
            int fieldType = fieldTypeWithFlags & 255;
            if (fieldType < 51) {
                if ((fieldTypeWithFlags & 4096) != 0 && fieldType <= 17) {
                    readRawMessageVarint(info, pos);
                }
                while (objectCursor < objectsLength) {
                    Object obj = objects[objectCursor];
                    int nextCursor = objectCursor + 1;
                    if (obj instanceof String) {
                        if (fieldNumber == targetFieldNumber) {
                            return (String) obj;
                        }
                        objectCursor = nextCursor;
                        break;
                    }
                    objectCursor = nextCursor;
                }
                if (objectCursor >= objectsLength) {
                    return null;
                }
                continue;
            }
            readRawMessageVarint(info, pos);
        }
        return null;
    }

    private PhotosPolicy() { }
}
