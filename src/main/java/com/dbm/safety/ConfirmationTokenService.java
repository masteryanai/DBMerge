package com.dbm.safety;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.dbm.config.DbMergeProperties;

import lombok.extern.slf4j.Slf4j;

/**
 * One-shot, short-lived confirmation tokens used for every destructive or
 * high-risk action (applying schema changes, synchronising data, cloning a
 * database).
 *
 * <p>The browser asks for a token through a dedicated endpoint, the server shows
 * a confirmation dialog, and the actual write request must carry the token. The
 * token is bound to the operation, the target subject and an optional payload
 * fingerprint, so it cannot be replayed against different data.</p>
 */
@Slf4j
@Component
public class ConfirmationTokenService {

    private final Map<String, Token> tokens = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final long ttlSeconds;

    public ConfirmationTokenService(DbMergeProperties properties) {
        this.ttlSeconds = Math.max(30, properties.getConfirmTokenTtlSeconds());
    }

    /**
     * Issues a token.
     *
     * @param operation   operation name, e.g. {@code SCHEMA_SYNC}
     * @param subject     usually the target profile id
     * @param fingerprint optional hash of the exact payload
     */
    public String issue(String operation, String subject, String fingerprint) {
        String token = UUID.randomUUID().toString().replace("-", "");
        tokens.put(token, new Token(operation, subject, fingerprint,
                Instant.now().plusSeconds(ttlSeconds)));
        return token;
    }

    /**
     * Validates and consumes a token. Throws {@link SafetyException} when the
     * token is unknown, expired, already used or bound to something else.
     */
    public void consume(String token, String operation, String subject, String fingerprint) {
        if (token == null || token.isBlank()) {
            throw new SafetyException("缺少确认令牌，请重新确认本次操作。");
        }
        Token t = tokens.remove(token.strip());
        if (t == null) {
            throw new SafetyException("确认令牌无效或已被使用，请重新确认本次操作。");
        }
        if (t.expiresAt.isBefore(Instant.now())) {
            throw new SafetyException("确认令牌已过期，请重新确认本次操作。");
        }
        if (operation != null && !operation.equals(t.operation)) {
            throw new SafetyException("确认令牌与本次操作不匹配。");
        }
        if (subject != null && !subject.equals(t.subject)) {
            throw new SafetyException("确认令牌与目标数据库不匹配。");
        }
        if (fingerprint != null && t.fingerprint != null && !fingerprint.equals(t.fingerprint)) {
            throw new SafetyException("确认令牌与本次提交的内容不匹配，请刷新页面后重试。");
        }
    }

    public long ttlSeconds() {
        return ttlSeconds;
    }

    @Scheduled(fixedDelay = 60_000)
    void purgeExpired() {
        Instant now = Instant.now();
        tokens.entrySet().removeIf(e -> {
            boolean expired = e.getValue().expiresAt.isBefore(now);
            if (expired) {
                log.debug("丢弃过期的确认令牌 {}", e.getKey());
            }
            return expired;
        });
    }

    private record Token(String operation, String subject, String fingerprint, Instant expiresAt) {
    }
}
