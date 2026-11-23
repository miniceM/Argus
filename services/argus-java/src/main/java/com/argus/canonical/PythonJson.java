package com.argus.canonical;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * 与 Python {@code json.dumps(..., sort_keys=True, separators=(",", ":"))} 逐字节对齐的序列化器。
 *
 * <p>存在的唯一理由：{@code spec_digest} / Manifest digest 是历史证据的可比性锚点。
 * 只要有一处字节不同（键序、空格、非 ASCII 转义），同一份配置就会算出不同指纹，
 * 进而把"没变"误报成"变了"。因此这里不复用 Jackson 的默认输出，而是自己拼。
 *
 * <p>已对齐的行为：
 * <ul>
 *   <li>键按 Unicode 码点升序（Java 的 {@link String#compareTo} 在 BMP 内等价；</li>
 *   <li>非 ASCII 一律转义为 {@code \\uXXXX}（Python 默认 {@code ensure_ascii=True}）；</li>
 *   <li>控制字符用短转义 {@code \\b \\t \\n \\f \\r}，其余 {@code \\u00xx}；</li>
 *   <li>不输出任何多余空白。</li>
 * </ul>
 *
 * <p><b>已知边界</b>：浮点数只覆盖常规范围（整数形小数、常规指数）。极端量级
 * （如 {@code 1e20}）的表示形式与 Python 可能不同，因此业务字段一律使用整数或
 * 用户给定的十进制字符串，避免在摘要里放浮点。
 */
public final class PythonJson {

    private PythonJson() {
    }

    /** 规范化 JSON 文本（非 ASCII 转义），与 {@code json.dumps(sort_keys, 紧凑)} 一致。 */
    public static String canonical(Object value) {
        StringBuilder out = new StringBuilder();
        write(value, out, true);
        return out.toString();
    }

    /**
     * 规范化 JSON 文本（非 ASCII 原样保留）。
     *
     * <p>仓库里存在两套摘要口径，不能混用：
     * <ul>
     *   <li>{@code registry.compute_spec_digest} → {@code ensure_ascii=True}（转义）；</li>
     *   <li>{@code evaluator_binding.canonical_digest} / {@code quality_policy} → {@code ensure_ascii=False}。</li>
     * </ul>
     * 用错任何一个，摘要都会"稳定地错误"。
     */
    public static String canonicalRaw(Object value) {
        StringBuilder out = new StringBuilder();
        write(value, out, false);
        return out.toString();
    }

    /** 规范化 JSON 文本的 SHA-256（小写十六进制），与 {@code compute_payload_digest} 一致。 */
    public static String sha256Hex(Object value) {
        return sha256Hex(canonical(value));
    }

    /** 非转义口径的 SHA-256（裸十六进制）。 */
    public static String sha256HexRaw(Object value) {
        return sha256Hex(canonicalRaw(value));
    }

    /** {@code sha256:<hex>} 前缀形式，对应 {@code evaluator_binding.canonical_digest}。 */
    public static String digestRaw(Object value) {
        return "sha256:" + sha256Hex(canonicalRaw(value));
    }

    public static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256", e);
        }
    }

    private static void write(Object value, StringBuilder out, boolean asciiOnly) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof String text) {
            writeString(text, out, asciiOnly);
        } else if (value instanceof Boolean flag) {
            out.append(flag ? "true" : "false");
        } else if (value instanceof Number number) {
            out.append(number(number));
        } else if (value instanceof Map<?, ?> map) {
            writeObject(map, out, asciiOnly);
        } else if (value instanceof Iterable<?> items) {
            writeArray(items, out, asciiOnly);
        } else if (value instanceof Object[] items) {
            writeArray(List.of(items), out, asciiOnly);
        } else {
            throw new IllegalArgumentException("不支持的摘要节点类型: " + value.getClass().getName());
        }
    }

    private static void writeObject(Map<?, ?> map, StringBuilder out, boolean asciiOnly) {
        List<String> keys = new ArrayList<>(map.size());
        for (Object key : map.keySet()) {
            if (!(key instanceof String text)) {
                throw new IllegalArgumentException("对象键必须是字符串");
            }
            keys.add(text);
        }
        keys.sort(String::compareTo);
        out.append('{');
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            writeString(keys.get(i), out, asciiOnly);
            out.append(':');
            write(map.get(keys.get(i)), out, asciiOnly);
        }
        out.append('}');
    }

    private static void writeArray(Iterable<?> items, StringBuilder out, boolean asciiOnly) {
        out.append('[');
        boolean first = true;
        for (Object item : items) {
            if (!first) {
                out.append(',');
            }
            first = false;
            write(item, out, asciiOnly);
        }
        out.append(']');
    }

    private static void writeString(String text, StringBuilder out, boolean asciiOnly) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\t' -> out.append("\\t");
                case '\n' -> out.append("\\n");
                case '\f' -> out.append("\\f");
                case '\r' -> out.append("\\r");
                default -> {
                    if (c < 0x20 || (asciiOnly && c > 0x7e)) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    private static String number(Number value) {
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
            return value.toString();
        }
        if (value instanceof BigInteger big) {
            return big.toString();
        }
        if (value instanceof BigDecimal decimal) {
            BigDecimal stripped = decimal.stripTrailingZeros();
            return stripped.scale() <= 0 ? stripped.toBigInteger().toString() : stripped.toPlainString();
        }
        double d = value.doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            throw new IllegalArgumentException("摘要中不允许 NaN/Infinity");
        }
        // Python repr(1.0) == "1.0"，与 Java 的 "1.0" 一致；整数形小数统一补 .0。
        if (d == Math.rint(d) && Math.abs(d) < 1e16) {
            return String.format("%.1f", d);
        }
        return Double.toString(d).replace("E", "e").replace("e+", "e+");
    }
}
