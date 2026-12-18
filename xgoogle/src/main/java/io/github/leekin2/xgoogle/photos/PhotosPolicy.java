package io.github.leekin2.xgoogle.photos;

/**
 * Pure Java implementation of the 11-byte Photos backup/routing policy ABI
 * (adapted from MrxSiN/PixelPhotosEvolved, MIT License).
 * Replaces spawning an external native binary with an exact, zero-overhead evaluation.
 */
public final class PhotosPolicy {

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
