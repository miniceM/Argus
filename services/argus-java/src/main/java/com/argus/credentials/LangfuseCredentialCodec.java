package com.argus.credentials;

import com.argus.bridge.model.LangfuseCredentials;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Langfuse 连接凭据的加解密。
 *
 * <p>存两处，职责不同：
 * <ul>
 *   <li><b>Agent 级绑定</b>（`agents` 表）：一个 Agent 一个 Langfuse，注册时绑定、
 *       之后每轮评测复用，不必重复填写；</li>
 *   <li><b>Launch 级快照</b>（`experiment_launches` 表）：发起评测时把当时生效的凭据
 *       再冻结一份，Agent 换绑后历史轮次仍能自证"证据落在哪个项目"。</li>
 * </ul>
 *
 * <p>为什么由 B 存：A（Bridge）只接受请求头透传，后台任务（收口同步、托管评分采纳）
 * 没有 HTTP 请求可带，必须由 B 解密后再透传。
 *
 * <p>存的是 pk/sk + base_url；`base_url` / `project_id` 另存非密文列，用于拼深链。
 * 明文只在内存中出现，不落库、不进日志、不出响应。
 */
@Component
public class LangfuseCredentialCodec {

    private final CredentialCipher cipher;
    private final ObjectMapper mapper;

    public LangfuseCredentialCodec(CredentialCipher cipher, ObjectMapper mapper) {
        this.cipher = cipher;
        this.mapper = mapper;
    }

    /** 未配置 ARGUS_CREDENTIAL_KEY 时不可用：调用方应明确拒绝，而不是明文落库。 */
    public boolean available() {
        return cipher.available();
    }

    public CredentialCipher.Sealed seal(LangfuseCredentials credentials) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("base_url", credentials.baseUrl());
        payload.put("public_key", credentials.publicKey());
        payload.put("secret_key", credentials.secretKey());
        payload.put("project_id", credentials.projectId());
        try {
            return cipher.seal(mapper.writeValueAsString(payload));
        } catch (Exception e) {
            throw new IllegalStateException("Langfuse 凭据序列化失败", e);
        }
    }

    /** 未绑定时返回 null（调用方按"本轮不做 Langfuse 同步"处理）。 */
    public LangfuseCredentials open(String ciphertext, String nonce) {
        if (ciphertext == null || ciphertext.isBlank() || nonce == null || nonce.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> payload = mapper.readValue(
                    cipher.open(ciphertext, nonce), new TypeReference<LinkedHashMap<String, Object>>() {
                    });
            return new LangfuseCredentials(
                    str(payload.get("base_url")),
                    str(payload.get("public_key")),
                    str(payload.get("secret_key")),
                    str(payload.get("project_id")));
        } catch (Exception e) {
            // 密钥轮换或数据损坏：不把底层异常带出去。
            throw new IllegalStateException("Langfuse 凭据解密失败（ARGUS_CREDENTIAL_KEY 可能已更换）");
        }
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
