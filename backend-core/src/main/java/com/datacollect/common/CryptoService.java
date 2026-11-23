package com.datacollect.common;

import cn.hutool.core.codec.Base64;
import cn.hutool.core.util.HexUtil;
import cn.hutool.crypto.SecureUtil;
import cn.hutool.crypto.SmUtil;
import cn.hutool.crypto.asymmetric.KeyType;
import cn.hutool.crypto.asymmetric.SM2;
import cn.hutool.crypto.symmetric.SM4;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;

@Service
public class CryptoService {
    private final SM4 sm4;

    public CryptoService(@Value("${dc.crypto.sm4-key:0123456789abcdeffedcba9876543210}") String sm4HexKey) {
        byte[] keyBytes = HexUtil.decodeHex(sm4HexKey);
        this.sm4 = SmUtil.sm4(keyBytes);
    }

    public String encryptSm4(String plainText) {
        if (plainText == null || plainText.isEmpty()) {
            return plainText;
        }
        return sm4.encryptHex(plainText);
    }

    public String decryptSm4(String cipherHex) {
        if (cipherHex == null || cipherHex.isEmpty()) {
            return cipherHex;
        }
        return sm4.decryptStr(cipherHex, StandardCharsets.UTF_8);
    }

    public SM2 createSm2() {
        return SmUtil.sm2();
    }

    public String encryptSm2(SM2 sm2, String plainText) {
        return sm2.encryptBcd(plainText, KeyType.PublicKey);
    }

    public String decryptSm2(SM2 sm2, String cipherBcd) {
        return sm2.decryptStrFromBcd(cipherBcd, KeyType.PrivateKey);
    }

    public String md5(String input) {
        return input == null ? null : SecureUtil.md5(input);
    }

    public String base64Encode(String input) {
        return input == null ? null : Base64.encode(input, StandardCharsets.UTF_8);
    }

    public String base64Decode(String input) {
        return input == null ? null : Base64.decodeStr(input, StandardCharsets.UTF_8);
    }

    public String hexEncode(String input) {
        return input == null ? null : HexUtil.encodeHexStr(input, StandardCharsets.UTF_8);
    }

    public String hexDecode(String hex) {
        return hex == null ? null : HexUtil.decodeHexStr(hex, StandardCharsets.UTF_8);
    }

    public String mask(String input, String strategy) {
        if (input == null || input.isEmpty()) {
            return input;
        }
        return switch (strategy == null ? "DEFAULT" : strategy.toUpperCase()) {
            case "PHONE" -> input.length() >= 7
                    ? input.substring(0, 3) + "****" + input.substring(input.length() - 4)
                    : "***";
            case "ID_CARD" -> input.length() >= 10
                    ? input.substring(0, 6) + "********" + input.substring(input.length() - 4)
                    : "***";
            case "EMAIL" -> {
                int idx = input.indexOf('@');
                yield idx > 1 ? input.charAt(0) + "***" + input.substring(idx) : "***";
            }
            default -> input.length() <= 2 ? "**" : input.charAt(0) + "***" + input.charAt(input.length() - 1);
        };
    }
}
