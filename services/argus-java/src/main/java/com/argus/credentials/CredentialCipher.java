package com.argus.credentials;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 凭据信封：AES-256-GCM。
 *
 * <p>密钥来自 {@code ARGUS_CREDENTIAL_KEY}（base64 的 32 字节）。设计取舍：
 * <ul>
 *   <li>未配置密钥 → {@link #available()} 为 false，凭据接口明确报 503，而不是"静默明文存"；</li>
 *   <li>配置了但格式非法 → 启动即失败，避免带病运行；</li>
 *   <li>每次加密使用随机 12 字节 IV，密文与 IV 分开存；GCM 自带完整性校验。</li>
 * </ul>
 * 明文只在内存中短暂存在，绝不落库、不出响应、不进日志。
 */
@Component
public class CredentialCipher {

    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public CredentialCipher(@Value("${argus.credential-key:}") String base64Key) {
        if (base64Key == null || base64Key.isBlank()) {
            this.key = null;
            return;
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(base64Key.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("ARGUS_CREDENTIAL_KEY 不是合法 base64", e);
        }
        if (decoded.length != 32) {
            throw new IllegalStateException(
                    "ARGUS_CREDENTIAL_KEY 必须是 32 字节（AES-256），实际 " + decoded.length + " 字节");
        }
        this.key = new SecretKeySpec(decoded, "AES");
    }

    public boolean available() {
        return key != null;
    }

    /** 加密结果：密文与 IV 分开保存，均以 base64 表示。 */
    public record Sealed(String ciphertext, String nonce) {
    }

    public Sealed seal(String plaintext) {
        requireAvailable();
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return new Sealed(
                    Base64.getEncoder().encodeToString(encrypted), Base64.getEncoder().encodeToString(iv));
        } catch (Exception e) {
            throw new IllegalStateException("凭据加密失败", e);
        }
    }

    public String open(String ciphertext, String nonce) {
        requireAvailable();
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    key,
                    new GCMParameterSpec(TAG_BITS, Base64.getDecoder().decode(nonce)));
            byte[] decrypted = cipher.doFinal(Base64.getDecoder().decode(ciphertext));
            return new String(decrypted, StandardCharsets.UTF_8);
        } catch (Exception e) {
            // 不把底层异常带出去：它可能包含密钥/填充细节。
            throw new IllegalStateException("凭据解密失败（密钥可能已轮换）");
        }
    }

    private void requireAvailable() {
        if (key == null) {
            throw new IllegalStateException("未配置 ARGUS_CREDENTIAL_KEY");
        }
    }
}
