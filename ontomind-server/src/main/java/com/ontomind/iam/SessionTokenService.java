package com.ontomind.iam;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;

/**
 * 终端用户会话 Token（供 agent 的 terminal/execute_code 直连平台 REST 时携带身份）。
 *
 * <p>背景：terminal/execute_code 跑在 agent 容器内，与 bridge 共享进程树，能读 env/file，因此
 * 若直接信任其填写的 {@code X-Ontomind-User} 头，LLM 生成的代码可伪造任意用户横向越权。
 * 本服务签发一个<b>短时、不可伪造</b>的 token 绑定真实用户：</p>
 *
 * <ul>
 *   <li>无状态：{@code v1.&lt;base64url(username)&gt;.&lt;expiryEpochSeconds&gt;.&lt;hex-hmac&gt;}，
 *       无需落库，验签即解析；</li>
 *   <li>密钥由 {@code app.encryption.key}（服务端独占，agent 容器无此值）经域分离派生，
 *       故 terminal 无法自行签发或篡改 token；</li>
 *   <li>短时（默认 7200s，可配），配合 mint 端点的 JWT 鉴权把身份收敛到「上游真实登录用户」。</li>
 * </ul>
 *
 * <p>会话级数据源收口：v2 版本在身份之上附加一个<b>作用域引用（scopeRef）</b>，指向
 * {@link SessionScopeRegistry} 里服务端登记的数据源白名单。token 内只出现不透明引用、不出现白名单明文，
 * 作用域可被服务端撤销/刷新（见 SessionTokenController 的 revoke）。
 * {@code v2.&lt;base64url(username)&gt;.&lt;base64url(scopeRef)&gt;.&lt;expiry&gt;.&lt;hmac&gt;}；
 * v1 无 scopeRef 字段表示「不限制（旧行为）」。</p>
 */
@Component
public class SessionTokenService {

    private static final String PREFIX = "v1";
    private static final String PREFIX_V2 = "v2";
    private static final String DOMAIN = "ontomind:session-token:v1:";

    private final byte[] hmacKey;
    private final long ttlSeconds;

    public SessionTokenService(@Value("${app.encryption.key}") String encryptionKey,
                               @Value("${app.session-token.ttl-seconds:7200}") long ttlSeconds) {
        // 域分离：从可逆凭据加密密钥派生独立的 HMAC 密钥，避免与 AES-GCM 复用同一原始字节
        this.hmacKey = sha256((DOMAIN + (encryptionKey == null ? "" : encryptionKey)).getBytes(StandardCharsets.UTF_8));
        this.ttlSeconds = ttlSeconds;
    }

    /** 解析结果：username + 作用域引用（null=不限制，v1；非空=服务端登记的白名单引用，v2）。 */
    public record ResolvedToken(String username, String scopeRef) {
    }

    /** 为指定用户签发短时会话 token（不限制数据源，旧行为）。 */
    public String mint(String username) {
        long expiry = System.currentTimeMillis() / 1000 + ttlSeconds;
        String data = PREFIX + "." + b64url(username) + "." + expiry;
        return data + "." + hmacHex(data);
    }

    /** 为指定用户签发范围化短时会话 token（scopeRef 指向服务端登记的白名单）。 */
    public String mintScoped(String username, String scopeRef) {
        long expiry = System.currentTimeMillis() / 1000 + ttlSeconds;
        String data = PREFIX_V2 + "." + b64url(username) + "." + b64url(scopeRef) + "." + expiry;
        return data + "." + hmacHex(data);
    }

    /** 校验 token 并返回用户名；无效/过期/篡改返回 null（调用方 fail-closed）。 */
    public String resolve(String token) {
        ResolvedToken r = resolveToken(token);
        return r == null ? null : r.username();
    }

    /** 校验 token 并返回用户名 + 作用域引用；无效/过期/篡改返回 null（调用方 fail-closed）。 */
    public ResolvedToken resolveToken(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length == 4 && PREFIX.equals(parts[0])) {
            return resolveV1(parts);
        }
        if (parts.length == 5 && PREFIX_V2.equals(parts[0])) {
            return resolveV2(parts);
        }
        return null;
    }

    private ResolvedToken resolveV1(String[] parts) {
        long expiry;
        try {
            expiry = Long.parseLong(parts[2]);
        } catch (NumberFormatException e) {
            return null;
        }
        if (expiry < System.currentTimeMillis() / 1000) {
            return null;
        }
        String data = PREFIX + "." + parts[1] + "." + expiry;
        if (!constantTimeEquals(hmacHex(data), parts[3])) {
            return null;
        }
        String username = decodeB64url(parts[1]);
        return username == null ? null : new ResolvedToken(username, null);
    }

    private ResolvedToken resolveV2(String[] parts) {
        long expiry;
        try {
            expiry = Long.parseLong(parts[3]);
        } catch (NumberFormatException e) {
            return null;
        }
        if (expiry < System.currentTimeMillis() / 1000) {
            return null;
        }
        String data = PREFIX_V2 + "." + parts[1] + "." + parts[2] + "." + expiry;
        if (!constantTimeEquals(hmacHex(data), parts[4])) {
            return null;
        }
        String username = decodeB64url(parts[1]);
        if (username == null) {
            return null;
        }
        String scopeRef = decodeB64url(parts[2]);
        if (scopeRef == null || scopeRef.isBlank()) {
            return null;
        }
        return new ResolvedToken(username, scopeRef);
    }

    public long ttlSeconds() {
        return ttlSeconds;
    }

    private String b64url(String s) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((s == null ? "" : s).getBytes(StandardCharsets.UTF_8));
    }

    private String decodeB64url(String s) {
        try {
            return new String(Base64.getUrlDecoder().decode(s), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String hmacHex(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("会话 token 签名失败", e);
        }
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (Exception e) {
            throw new IllegalStateException("会话 token 密钥派生失败", e);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) {
            return false;
        }
        int result = 0;
        for (int i = 0; i < a.length(); i++) {
            result |= a.charAt(i) ^ b.charAt(i);
        }
        return result == 0;
    }
}
