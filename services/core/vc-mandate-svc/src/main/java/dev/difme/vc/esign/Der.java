package dev.difme.vc.esign;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The few DER (X.690) pieces CMS SignedData needs: definite-length TLVs, OIDs, integers, and a reader. */
public final class Der {
    private Der() {}

    public static final int INTEGER = 0x02, OCTET_STRING = 0x04, NULL = 0x05, OID = 0x06, UTC_TIME = 0x17, SEQUENCE = 0x30, SET = 0x31;

    public static byte[] tlv(int tag, byte[]... parts) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (byte[] p : parts) body.writeBytes(p);
        byte[] v = body.toByteArray();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(tag);
        int n = v.length;
        if (n < 0x80) o.write(n);
        else {
            byte[] len = BigInteger.valueOf(n).toByteArray();
            int skip = len[0] == 0 ? 1 : 0;
            o.write(0x80 | (len.length - skip));
            o.write(len, skip, len.length - skip);
        }
        o.writeBytes(v);
        return o.toByteArray();
    }

    public static byte[] seq(byte[]... parts) { return tlv(SEQUENCE, parts); }

    /** A SET OF in DER order (elements sorted by their encodings, X.690 §11.6). */
    public static byte[] setOf(byte[]... parts) {
        byte[][] s = parts.clone();
        Arrays.sort(s, Arrays::compareUnsigned);
        return tlv(SET, s);
    }

    public static byte[] integer(BigInteger i) { return tlv(INTEGER, i.toByteArray()); }

    public static byte[] octets(byte[] b) { return tlv(OCTET_STRING, b); }

    public static byte[] oid(String dotted) {
        String[] p = dotted.split("\\.");
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(Integer.parseInt(p[0]) * 40 + Integer.parseInt(p[1]));
        for (int i = 2; i < p.length; i++) {
            long v = Long.parseLong(p[i]);
            byte[] tmp = new byte[10];
            int k = tmp.length;
            tmp[--k] = (byte) (v & 0x7F);
            while ((v >>>= 7) != 0) tmp[--k] = (byte) (0x80 | (v & 0x7F));
            o.write(tmp, k, tmp.length - k);
        }
        return tlv(OID, o.toByteArray());
    }

    /** Context-specific constructed tag {@code [n]} (EXPLICIT, or IMPLICIT over a constructed type). */
    public static byte[] ctx(int n, byte[]... parts) { return tlv(0xA0 | n, parts); }

    /** The raw ECDSA signature (r||s, as the security module and JWS produce it) as an ECDSA-Sig-Value. */
    public static byte[] ecdsaDer(byte[] raw) {
        int h = raw.length / 2;
        return seq(integer(new BigInteger(1, Arrays.copyOfRange(raw, 0, h))), integer(new BigInteger(1, Arrays.copyOfRange(raw, h, raw.length))));
    }

    // ------------------------------------------------------------------------------------------------------- reader

    /** One TLV: its tag, the whole encoding, and the offsets of its value. */
    public record Node(int tag, byte[] src, int start, int valueStart, int end) {
        public byte[] value() { return Arrays.copyOfRange(src, valueStart, end); }
        public byte[] encoded() { return Arrays.copyOfRange(src, start, end); }
        public List<Node> children() {
            List<Node> out = new ArrayList<>();
            int i = valueStart;
            while (i < end) {
                Node c = read(src, i, end);
                out.add(c);
                i = c.end;
            }
            return out;
        }
        public Node child(int i) {
            List<Node> c = children();
            if (i >= c.size()) throw new IllegalArgumentException("DER: missing element " + i);
            return c.get(i);
        }
    }

    public static Node parse(byte[] b) {
        Node n = read(b, 0, b.length);
        if (n.end != b.length) throw new IllegalArgumentException("DER: trailing bytes");
        return n;
    }

    static Node read(byte[] b, int at, int limit) {
        if (at + 2 > limit) throw new IllegalArgumentException("DER: truncated");
        int tag = b[at] & 0xFF;
        if ((tag & 0x1F) == 0x1F) throw new IllegalArgumentException("DER: high tag numbers not supported");
        int i = at + 1;
        int len = b[i++] & 0xFF;
        if (len == 0x80) throw new IllegalArgumentException("DER: indefinite length");
        if (len > 0x80) {
            int k = len & 0x7F;
            if (k > 4 || i + k > limit) throw new IllegalArgumentException("DER: bad length");
            len = 0;
            for (int j = 0; j < k; j++) len = (len << 8) | (b[i++] & 0xFF);
            if (len < 0) throw new IllegalArgumentException("DER: bad length");
        }
        if (i + len > limit) throw new IllegalArgumentException("DER: truncated");
        return new Node(tag, b, at, i, i + len);
    }

    public static String oidText(Node n) {
        if (n.tag() != OID) throw new IllegalArgumentException("DER: not an OID");
        byte[] v = n.value();
        StringBuilder s = new StringBuilder();
        long acc = 0;
        boolean first = true;
        for (byte x : v) {
            acc = (acc << 7) | (x & 0x7F);
            if ((x & 0x80) == 0) {
                if (first) {
                    int a = (int) Math.min(acc / 40, 2);
                    s.append(a).append('.').append(acc - 40L * a);
                    first = false;
                } else s.append('.').append(acc);
                acc = 0;
            }
        }
        return s.toString();
    }
}
