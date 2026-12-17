package com.datacollect.flink.sql;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

class BatchFunctionsTest {
    @Test
    void orderPreservesNestedExpressionsAndExplicitNulls() {
        assertEquals("COALESCE(a, b) ASC NULLS LAST, id DESC NULLS FIRST",
                BatchQuery.orderBy("COALESCE(a, b) ASC, id DESC NULLS FIRST"));
        assertEquals("CONCAT(name, ',') NULLS LAST, id NULLS LAST",
                BatchQuery.orderBy("CONCAT(name, ','), id"));
        assertThrows(IllegalArgumentException.class, () -> BatchQuery.orderBy("id,"));
    }

    @Test
    void timeUsesBoundaryCountsAndFractionalSeconds() {
        var diff = new BatchFunctions.DateDiff();
        var t = LocalDateTime.parse("2024-02-29T23:59:59.500");
        assertEquals(1L, diff.eval("day", t, t.plusSeconds(1)));
        assertEquals(-1L, diff.eval("minute", t.plusSeconds(1), t));
        assertNull(diff.eval("hour", null, t));
        assertEquals(-0.5, new BatchFunctions.Epoch().eval(LocalDateTime.parse("1969-12-31T23:59:59.500")));
    }

    @Test
    void radixIsSignedAndDoesNotRoundLargeIntegerInputs() {
        var encode = new BatchFunctions.RadixEncode();
        var decode = new BatchFunctions.RadixDecode();
        assertEquals("7FFFFFFFFFFFFFFF", encode.eval("9223372036854775807", 16));
        assertEquals(-123L, decode.eval("-7B", 16));
        for (int radix : new int[]{2, 8, 16}) {
            assertEquals(Long.MIN_VALUE, decode.eval(encode.eval("-9223372036854775808", radix), radix));
        }
        assertNull(encode.eval(null, 16));
        assertThrows(NumberFormatException.class, () -> decode.eval("G", 16));
    }

    @Test
    void textPreservesNullsAndUsesOneBasedLiteralSplits() {
        var split = new BatchFunctions.SplitPart();
        assertEquals("乙", split.eval("甲.乙.", ".", 2));
        assertEquals("", split.eval("甲.乙.", ".", 3));
        assertNull(split.eval(null, ".", 1));
        var count = new BatchFunctions.RegexCount();
        assertEquals(2L, count.eval("甲12乙34", "[0-9]+"));
        assertNull(count.eval(null, "x"));
    }
}
