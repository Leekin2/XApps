package io.github.leekin2.xgoogle;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;

/**
 * Adapts a verified TFLite Micro hotword FlatBuffer (TFL3 + trailing CRC32) from legacy
 * Framer/Window/Pcan custom operator names to Signal* names for ADSP firmwares that expect them.
 */
public final class SignalModelAdapter {
    private static final int HEADER_SIZE = 8;
    private static final long MIN_MAX_OUTPUT_BYTES = 16L * 1024L * 1024L;
    private static final long HARD_MAX_OUTPUT_BYTES = Integer.MAX_VALUE - 16L;
    private static byte[] cachedOriginal;
    private static byte[] cachedAdapted;
    private static final Map<String, String> NAMES = Map.of(
        "Framer", "SignalFramer", "Window", "SignalWindow",
        "FftAutoScale", "SignalFftAutoScale", "Rfft", "SignalRfft",
        "Energy", "SignalEnergy", "FilterBank", "SignalFilterBank",
        "FilterBankSquareRoot", "SignalFilterBankSquareRoot",
        "FilterBankSpectralSubtraction", "SignalFilterBankSpectralSubtraction",
        "Stacker", "SignalStacker", "Pcan", "SignalPCAN");

    private static int field(ByteBuffer b, int table, int index, long limit) {
        if (index < 0 || table < HEADER_SIZE || (long) table + 4L > limit) return 0;
        long vt = (long) table - (long) b.getInt(table);
        long vtableFieldOffset = 4L + (long) index * 2L;
        if (vt < 0L || vt + vtableFieldOffset + 2L > limit) return 0;
        if (vtableFieldOffset >= Short.toUnsignedInt(b.getShort((int) vt))) return 0;
        int offset = Short.toUnsignedInt(b.getShort((int) (vt + vtableFieldOffset)));
        if (offset == 0) return 0;
        long result = (long) table + (long) offset;
        if (result < HEADER_SIZE || result + 4L > limit) return 0;
        return (int) result;
    }

    public static synchronized byte[] adapt(byte[] original) throws Exception {
        if (original == null || original.length < 16) {
            throw new IllegalArgumentException("Model data is null or too small");
        }
        // Compare the entire content: length or object identity cannot validate a model.
        if (cachedOriginal != null && Arrays.equals(cachedOriginal, original)) {
            return cachedAdapted.clone();
        }
        original = original.clone();
        // Verify TFLite FlatBuffer file identifier ("TFL3") and trailing little-endian CRC32.
        if (original[4] != 'T' || original[5] != 'F' || original[6] != 'L' || original[7] != '3') {
            throw new IllegalArgumentException("Not a TFL3 FlatBuffer model");
        }
        ByteBuffer input = ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN);
        long flatLimit = (long) original.length - 4L;
        CRC32 verify = new CRC32();
        verify.update(original, 0, (int) flatLimit);
        if ((int) verify.getValue() != input.getInt((int) flatLimit)) {
            throw new IllegalArgumentException("Model CRC32 mismatch");
        }
        int root = input.getInt(0);
        int opCodesSlot = field(input, root, 1, flatLimit);
        if (opCodesSlot < HEADER_SIZE || (long) opCodesSlot + 4L > flatLimit) {
            throw new IllegalArgumentException("Missing operator_codes table");
        }
        long vectorLong = (long) opCodesSlot + (long) input.getInt(opCodesSlot);
        if (vectorLong < HEADER_SIZE || vectorLong + 4L > flatLimit) {
            throw new IllegalArgumentException("Invalid operator_codes vector");
        }
        int vector = (int) vectorLong;
        int count = input.getInt(vector);
        if (count <= 0 || vectorLong + 4L + (long) count * 4L > flatLimit) {
            throw new IllegalArgumentException("Invalid operator_codes count");
        }
        long maxOutputSize = Math.min(
            HARD_MAX_OUTPUT_BYTES,
            Math.max((long) original.length * 2L + 4096L, MIN_MAX_OUTPUT_BYTES)
        );
        long initialCapacity = Math.min(maxOutputSize, (long) original.length + 1024L);
        byte[] copy = Arrays.copyOf(original, (int) initialCapacity);
        ByteBuffer output = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN);
        int end = original.length;
        int changed = 0;
        Set<Integer> rewrittenSlots = new HashSet<>();
        Map<String, Integer> writtenStrings = new HashMap<>();
        for (int i = 0; i < count; i++) {
            long entryLong = vectorLong + 4L + (long) i * 4L;
            if (entryLong < HEADER_SIZE || entryLong + 4L > flatLimit) continue;
            long tableLong = entryLong + (long) input.getInt((int) entryLong);
            if (tableLong < HEADER_SIZE || tableLong + 4L > flatLimit) continue;
            int slot = field(input, (int) tableLong, 1, flatLimit);
            if (slot < HEADER_SIZE || (long) slot + 4L > flatLimit) continue;
            long stringLong = (long) slot + (long) input.getInt(slot);
            if (stringLong < HEADER_SIZE || stringLong + 4L > flatLimit) continue;
            int string = (int) stringLong;
            int strLen = input.getInt(string);
            if (strLen <= 0 || stringLong + 4L + (long) strLen > flatLimit) continue;
            String name = new String(original, string + 4, strLen, StandardCharsets.US_ASCII);
            String replacement = NAMES.get(name);
            if (replacement == null) continue;
            if (!rewrittenSlots.add(slot)) continue;
            Integer existingOffset = writtenStrings.get(replacement);
            if (existingOffset != null) {
                output.putInt(slot, existingOffset - slot);
                changed++;
                continue;
            }
            byte[] text = replacement.getBytes(StandardCharsets.US_ASCII);
            long alignedEnd = ((long) end + 3L) & ~3L;
            long needed = alignedEnd + 4L + (long) text.length + 1L + 8L;
            if (needed > maxOutputSize) {
                throw new IllegalStateException("Adapted model exceeds size limit");
            }
            if (needed > copy.length) {
                long doubled = Math.max(needed, (long) copy.length * 2L);
                copy = Arrays.copyOf(copy, (int) Math.min(maxOutputSize, doubled));
                output = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN);
            }
            end = (int) alignedEnd;
            writtenStrings.put(replacement, end);
            output.putInt(slot, end - slot);
            output.putInt(end, text.length);
            System.arraycopy(text, 0, copy, end + 4, text.length);
            end += 4 + text.length + 1;
            changed++;
        }
        if (changed == 0) {
            // Already uses Signal* operator names or has no legacy signal ops; pass through unchanged.
            return original;
        }
        // The DSP checks the final little-endian CRC32 before parsing TFLite.
        // The old trailer is now unreferenced padding inside the FlatBuffer.
        long payloadEndLong = ((long) end + 3L) & ~3L;
        if (payloadEndLong + 4L > maxOutputSize) {
            throw new IllegalStateException("Adapted model exceeds size limit");
        }
        if (payloadEndLong + 4L > copy.length) {
            copy = Arrays.copyOf(copy, (int) (payloadEndLong + 4L));
            output = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN);
        }
        int payloadEnd = (int) payloadEndLong;
        CRC32 crc = new CRC32();
        crc.update(copy, 0, payloadEnd);
        output.putInt(payloadEnd, (int) crc.getValue());
        cachedAdapted = Arrays.copyOf(copy, payloadEnd + 4);
        cachedOriginal = original;
        return cachedAdapted.clone();
    }
}
