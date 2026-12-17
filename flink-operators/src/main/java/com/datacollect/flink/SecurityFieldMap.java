package com.datacollect.flink;

import cn.hutool.core.codec.Base64;
import cn.hutool.core.util.HexUtil;
import org.bouncycastle.asn1.gm.GMNamedCurves;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.crypto.engines.SM2Engine;
import org.bouncycastle.crypto.engines.SM4Engine;
import org.bouncycastle.crypto.generators.ECKeyPairGenerator;
import org.bouncycastle.crypto.paddings.PaddedBufferedBlockCipher;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECKeyGenerationParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.bouncycastle.crypto.params.ParametersWithRandom;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.flink.api.common.accumulators.LongCounter;
import org.apache.flink.api.common.functions.RichMapFunction;
import org.apache.flink.configuration.Configuration;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Matches CryptoService. Keys are initialized in the worker, never in JobSpec. */
public final class SecurityFieldMap extends RichMapFunction<GenericRow, GenericRow> {
    private final String id, op, field, mode, strategy;
    private transient SM2Engine sm2;
    private transient PaddedBufferedBlockCipher sm4;
    private transient MessageDigest digest;
    private transient LongCounter in, out;

    public SecurityFieldMap(String id, String op, JsonNode params) {
        this.id = id;
        this.op = op;
        field = params.path("field").asText();
        mode = params.path("mode").asText("").toUpperCase(Locale.ROOT);
        strategy = params.path("strategy").asText("PHONE").toUpperCase(Locale.ROOT);
    }

    @Override
    public void open(Configuration config) throws Exception {
        in = getRuntimeContext().getLongCounter("node." + id + ".in");
        out = getRuntimeContext().getLongCounter("node." + id + ".out");
        if ("sec_md5".equals(op)) digest = MessageDigest.getInstance("MD5");
        // 每个任务有独立类加载器，使用轻量接口避免 JVM 全局 Provider 持有已关闭的作业类。
        if ("sec_sm2".equals(op)) {
            SecureRandom random = new SecureRandom();
            var generator = new ECKeyPairGenerator();
            generator.init(new ECKeyGenerationParameters(new ECDomainParameters(GMNamedCurves.getByName("sm2p256v1")), random));
            sm2 = new SM2Engine(SM2Engine.Mode.C1C3C2);
            sm2.init(true, new ParametersWithRandom(generator.generateKeyPair().getPublic(), random));
        }
        if ("sec_sm4".equals(op)) {
            String key = System.getenv().getOrDefault("DC_SM4_KEY", "0123456789abcdeffedcba9876543210");
            sm4 = new PaddedBufferedBlockCipher(new SM4Engine());
            sm4.init(!"DECRYPT".equals(mode), new KeyParameter(HexFormat.of().parseHex(key)));
        }
    }

    @Override
    public GenericRow map(GenericRow row) throws InvalidCipherTextException {
        in.add(1L);
        if (!row.getFields().containsKey(field)) throw new IllegalArgumentException("找不到字段 " + field);
        Object value = row.get(field);
        GenericRow result = new GenericRow(row.getFields());
        if (value != null) result.put(field, apply(value.toString()));
        out.add(1L);
        return result;
    }

    private String apply(String value) throws InvalidCipherTextException {
        return switch (op) {
            case "sec_mask" -> mask(value);
            case "sec_md5" -> HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
            case "sec_hex" -> "DECODE".equals(mode) ? HexUtil.decodeHexStr(value, StandardCharsets.UTF_8)
                    : HexUtil.encodeHexStr(value, StandardCharsets.UTF_8);
            case "sec_base64" -> "DECODE".equals(mode) ? Base64.decodeStr(value, StandardCharsets.UTF_8)
                    : Base64.encode(value, StandardCharsets.UTF_8);
            case "sec_sm2" -> {
                // SM2 的全零掩码重试对零长度输入无法结束。
                if (value.isEmpty()) yield value;
                byte[] data = value.getBytes(StandardCharsets.UTF_8);
                yield HexFormat.of().withUpperCase().formatHex(sm2.processBlock(data, 0, data.length));
            }
            case "sec_sm4" -> {
                if (value.isEmpty()) yield value;
                boolean decrypt = "DECRYPT".equals(mode);
                byte[] data = decrypt ? HexFormat.of().parseHex(value) : value.getBytes(StandardCharsets.UTF_8);
                byte[] buffer = new byte[sm4.getOutputSize(data.length)];
                int count = sm4.processBytes(data, 0, data.length, buffer, 0);
                count += sm4.doFinal(buffer, count);
                yield decrypt ? new String(buffer, 0, count, StandardCharsets.UTF_8) : HexFormat.of().formatHex(buffer, 0, count);
            }
            default -> throw new IllegalArgumentException(op);
        };
    }

    private String mask(String s) {
        int n = s.length();
        if (n == 0) return s;
        return switch (strategy) {
            case "PHONE" -> n < 7 ? "***" : s.substring(0, 3) + "****" + s.substring(n - 4);
            case "ID_CARD" -> n < 10 ? "***" : s.substring(0, 6) + "********" + s.substring(n - 4);
            case "EMAIL" -> s.indexOf('@') > 1 ? s.charAt(0) + "***" + s.substring(s.indexOf('@')) : "***";
            default -> n <= 2 ? "**" : s.charAt(0) + "***" + s.charAt(n - 1);
        };
    }
}
