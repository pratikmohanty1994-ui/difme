package dev.difme.possim;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** Minimal BER-TLV (EMV Book 3 annex B): build field 55, read the issuer's answer (tag 91, templates 71 / 72). */
final class Tlv {
    static final HexFormat HEX = HexFormat.of().withUpperCase();

    record Item(String tag, byte[] value) {
        String hex() { return HEX.formatHex(value); }
    }

    static String of(String tag, String valueHex) {
        int n = valueHex.length() / 2;
        return tag + (n < 0x80 ? String.format("%02X", n) : String.format("81%02X", n)) + valueHex.toUpperCase();
    }

    static List<Item> parse(byte[] b) {
        List<Item> out = new ArrayList<>();
        int i = 0;
        while (i < b.length) {
            if (b[i] == 0 || b[i] == (byte) 0xFF) { i++; continue; } // padding
            int start = i++;
            if ((b[start] & 0x1F) == 0x1F) while ((b[i++] & 0x80) != 0) { /* multi-byte tag */ }
            String tag = HEX.formatHex(b, start, i);
            int len = b[i++] & 0xFF;
            if (len > 0x80) {
                int k = len & 0x7F;
                len = 0;
                for (int j = 0; j < k; j++) len = (len << 8) | (b[i++] & 0xFF);
            }
            if (i + len > b.length) throw new IllegalArgumentException("TLV length");
            byte[] v = new byte[len];
            System.arraycopy(b, i, v, 0, len);
            out.add(new Item(tag, v));
            i += len;
        }
        return out;
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.writeBytes(p);
        return o.toByteArray();
    }
}
