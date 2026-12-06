package dev.difme.vc.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.jose.Signer;
import java.io.ByteArrayOutputStream;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Token Status List (IETF OAuth draft-ietf-oauth-status-list): {@code bits} (1, 2, 4 or 8) per referenced token, with
 * VALID 0x00, INVALID 0x01 and SUSPENDED 0x02 (2-bit lists and wider). Entry {@code i} occupies the bits starting at
 * bit {@code (i * bits) % 8} (least significant first) of byte {@code i * bits / 8}; the byte array travels ZLIB
 * compressed and base64url encoded as {@code status_list.lst} in a {@code statuslist+jwt}.
 */
public final class StatusList {
    public static final int VALID = 0, INVALID = 1, SUSPENDED = 2;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final byte[] bytes;
    private final int size, bits;

    public StatusList(int size, int bits) {
        if (bits != 1 && bits != 2 && bits != 4 && bits != 8) throw new IllegalArgumentException("status list bits: 1, 2, 4 or 8");
        if (size <= 0 || ((long) size * bits) % 8 != 0) throw new IllegalArgumentException("status list size: whole bytes");
        this.size = size;
        this.bits = bits;
        this.bytes = new byte[size * bits / 8];
    }

    private StatusList(byte[] bytes, int bits) {
        this.bytes = bytes;
        this.bits = bits;
        this.size = bytes.length * 8 / bits;
    }

    public int size() { return size; }
    public int bits() { return bits; }

    public void set(int idx, int status) {
        check(idx);
        if (status < 0 || status >= (1 << bits)) throw new IllegalArgumentException("status does not fit in " + bits + " bit(s)");
        int bit = idx * bits, shift = bit & 7, mask = ((1 << bits) - 1) << shift;
        bytes[bit >>> 3] = (byte) ((bytes[bit >>> 3] & ~mask) | (status << shift));
    }

    public int get(int idx) {
        check(idx);
        int bit = idx * bits;
        return (bytes[bit >>> 3] >>> (bit & 7)) & ((1 << bits) - 1);
    }

    private void check(int idx) {
        if (idx < 0 || idx >= size) throw new IllegalArgumentException("status index out of range");
    }

    /** ZLIB (RFC 1950) compressed, base64url: the {@code lst} value. */
    public String lst() {
        Deflater d = new Deflater(Deflater.BEST_COMPRESSION, false);
        d.setInput(bytes);
        d.finish();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        while (!d.finished()) o.write(buf, 0, d.deflate(buf));
        d.end();
        return B64.enc(o.toByteArray());
    }

    /** Reads a {@code lst} value of {@code bits} per entry; refuses a list that would inflate past {@code maxBytes}. */
    public static StatusList fromLst(String lst, int bits, int maxBytes) {
        Inflater in = new Inflater(false);
        in.setInput(B64.dec(lst));
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        try {
            while (!in.finished()) {
                int n = in.inflate(buf);
                if (n == 0 && (in.needsInput() || in.needsDictionary())) throw new IllegalArgumentException("status list: truncated");
                o.write(buf, 0, n);
                if (o.size() > maxBytes) throw new IllegalArgumentException("status list: too large");
            }
        } catch (java.util.zip.DataFormatException e) {
            throw new IllegalArgumentException("status list: not ZLIB");
        } finally {
            in.end();
        }
        return new StatusList(o.toByteArray(), bits);
    }

    /** The signed Status List Token: {@code sub} is the list's URI, {@code ttl} how long a relying party may cache it. */
    public String token(String uri, long iat, long exp, long ttl, Signer s) {
        ObjectNode p = JSON.createObjectNode().put("sub", uri).put("iat", iat).put("exp", exp).put("ttl", ttl);
        p.putObject("status_list").put("bits", bits).put("lst", lst());
        return Jws.sign(JSON.createObjectNode().put("typ", "statuslist+jwt"), p, s);
    }
}
