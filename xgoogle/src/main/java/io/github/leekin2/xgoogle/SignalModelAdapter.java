package io.github.leekin2.xgoogle;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * Adapts a verified TFLite Micro hotword FlatBuffer (TFL3 + trailing CRC32) from legacy
 * Framer/Window/Pcan custom operator names to Signal* names for ADSP firmwares that expect them.
 */
public final class SignalModelAdapter {
    private static byte[] cachedOriginal;
    private static byte[] cachedAdapted;
    private static final Map<String, String> NAMES = Map.of(
        "Framer", "SignalFramer", "Window", "SignalWindow",
        "FftAutoScale", "SignalFftAutoScale", "Rfft", "SignalRfft",
        "Energy", "SignalEnergy", "FilterBank", "SignalFilterBank",
        "FilterBankSquareRoot", "SignalFilterBankSquareRoot",
        "FilterBankSpectralSubtraction", "SignalFilterBankSpectralSubtraction",
        "Stacker", "SignalStacker", "Pcan", "SignalPCAN");

    private static int field(ByteBuffer b, int table, int index) {
        if (table < 4 || table + 4 > b.limit()) return 0;
        int vt = table - b.getInt(table);
        if (vt < 0 || vt + 4 + index * 2 + 2 > b.limit()) return 0;
        if (4 + index * 2 >= Short.toUnsignedInt(b.getShort(vt))) return 0;
        int offset = Short.toUnsignedInt(b.getShort(vt + 4 + index * 2));
        return offset == 0 ? 0 : table + offset;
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
        CRC32 verify = new CRC32();
        verify.update(original, 0, original.length - 4);
        if ((int) verify.getValue() != input.getInt(original.length - 4)) {
            throw new IllegalArgumentException("Model CRC32 mismatch");
        }
        int root = input.getInt(0);
        int slot = field(input, root, 1);
        if (slot == 0 || slot + 4 > original.length) {
            throw new IllegalArgumentException("Missing operator_codes table");
        }
        int vector = slot + input.getInt(slot);
        if (vector < 0 || vector + 4 > original.length) {
            throw new IllegalArgumentException("Invalid operator_codes vector");
        }
        int count = input.getInt(vector);
        if (count <= 0 || vector + 4 + (long) count * 4L > original.length) {
            throw new IllegalArgumentException("Invalid operator_codes count");
        }
        byte[] copy = Arrays.copyOf(original, original.length + 1024);
        ByteBuffer output = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN);
        int end = original.length;
        int changed = 0;
        for (int i = 0; i < count; i++) {
            int entry = vector + 4 + i * 4;
            int table = entry + input.getInt(entry);
            slot = field(input, table, 1);
            if (slot == 0 || slot + 4 > original.length) continue;
            int string = slot + input.getInt(slot);
            if (string < 0 || string + 4 > original.length) continue;
            int strLen = input.getInt(string);
            if (strLen <= 0 || string + 4 + strLen > original.length) continue;
            String name = new String(original, string + 4, strLen, StandardCharsets.US_ASCII);
            String replacement = NAMES.get(name);
            if (replacement == null) continue;
            byte[] text = replacement.getBytes(StandardCharsets.US_ASCII);
            end = (end + 3) & ~3;
            if (end + 4 + text.length + 1 + 8 > copy.length) {
                copy = Arrays.copyOf(copy, copy.length + 1024);
                output = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN);
            }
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
        int payloadEnd = (end + 3) & ~3;
        CRC32 crc = new CRC32();
        crc.update(copy, 0, payloadEnd);
        output.putInt(payloadEnd, (int) crc.getValue());
        cachedAdapted = Arrays.copyOf(copy, payloadEnd + 4);
        cachedOriginal = original;
        return cachedAdapted.clone();
    }
}
