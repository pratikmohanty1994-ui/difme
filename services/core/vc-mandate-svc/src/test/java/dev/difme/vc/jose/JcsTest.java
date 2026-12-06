package dev.difme.vc.jose;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class JcsTest {
    static final ObjectMapper M = new ObjectMapper();

    @Test
    void rfc8785Example() throws Exception {
        String in = "{\"numbers\":[333333333.33333329,1E30,4.50,2e-3,0.000000000000000000000000001],"
                + "\"string\":\"\\u20ac$\\u000F\\u000aA'\\u0042\\u0022\\u005c\\\\\\\"\\/\",\"literals\":[null,true,false]}";
        String want = "{\"literals\":[null,true,false],\"numbers\":[333333333.3333333,1e+30,4.5,0.002,1e-27],"
                + "\"string\":\"€$\\u000f\\nA'B\\\"\\\\\\\\\\\"/\"}";
        assertEquals(want, Jcs.canonicalize(M.readTree(in)));
    }

    @Test
    void numbersFollowEcmaScript() {
        assertEquals("0", Jcs.number(-0.0));
        assertEquals("1e+21", Jcs.number(1e21));
        assertEquals("100000000000000000000", Jcs.number(1e20));
        assertEquals("1e-7", Jcs.number(1e-7));
        assertEquals("0.000001", Jcs.number(1e-6));
        assertEquals("5e-324", Jcs.number(Double.MIN_VALUE));
        assertEquals("1.7976931348623157e+308", Jcs.number(Double.MAX_VALUE));
        assertEquals("-123.456", Jcs.number(-123.456));
        assertEquals("9007199254740992", Jcs.number(9007199254740992d));
        assertThrows(IllegalArgumentException.class, () -> Jcs.number(Double.NaN));
    }

    @Test
    void keysSortByUtf16CodeUnits() throws Exception {
        // RFC 8785 §3.2.3: U+1F600 (surrogates D83D DE00) sorts before U+FB33 though its code point is larger
        String in = "{\"\\ufb33\":1,\"\\ud83d\\ude00\":2,\"a\":3,\"\\u00e9\":4}";
        assertEquals("{\"a\":3,\"é\":4,\"\uD83D\uDE00\":2,\"\uFB33\":1}", Jcs.canonicalize(M.readTree(in)));
    }
}
