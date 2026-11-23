package com.datacollect.common;

import cn.hutool.crypto.asymmetric.SM2;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CryptoServiceTest {
    private final CryptoService crypto = new CryptoService("0123456789abcdeffedcba9876543210");

    @Test
    void testSm4RoundTrip() {
        String plain = "DcAdmin@2026!敏感密码";
        String enc = crypto.encryptSm4(plain);
        assertNotEquals(plain, enc);
        assertEquals(plain, crypto.decryptSm4(enc));
    }

    @Test
    void testSm2RoundTrip() {
        SM2 sm2 = crypto.createSm2();
        String plain = "国密SM2测试消息";
        String enc = crypto.encryptSm2(sm2, plain);
        assertEquals(plain, crypto.decryptSm2(sm2, enc));
    }

    @Test
    void testCommonEncodingsAndMasking() {
        assertEquals("e10adc3949ba59abbe56e057f20f883e", crypto.md5("123456"));
        assertEquals("hello", crypto.base64Decode(crypto.base64Encode("hello")));
        assertEquals("hello", crypto.hexDecode(crypto.hexEncode("hello")));
        assertEquals("138****8001", crypto.mask("13800138001", "PHONE"));
        assertEquals("110101********1234", crypto.mask("110101199001011234", "ID_CARD"));
        assertEquals("a***@example.com", crypto.mask("alice@example.com", "EMAIL"));
    }
}
