package com.dbm.safety;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.*;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

import com.dbm.config.DbMergeProperties;

import lombok.extern.slf4j.Slf4j;

/**
 * Encrypts stored database passwords with AES/GCM/256.
 *
 * <p>The key lives in {@code <data-dir>/secret.key} and is generated on first
 * use. Supported value forms:</p>
 * <ul>
 *   <li>{@code enc:v1:<base64(iv|ciphertext)>} — encrypted by this class</li>
 *   <li>{@code env:VAR_NAME} — resolve from the process environment</li>
 *   <li>anything else — treated as a legacy plaintext value</li>
 * </ul>
 */
@Slf4j
@Component
public class SecretCipher {

    private static final String PREFIX = "enc:v1:";
    private static final String ENV_PREFIX = "env:";
    private static final String KEY_FILE = "secret.key";
    private static final int IV_LEN = 12;
    private static final int TAG_BITS = 128;

    private final Path dataDir;
    private final SecureRandom random = new SecureRandom();
    private volatile SecretKeySpec key;

    public SecretCipher(DbMergeProperties properties) {
        this.dataDir = properties.dataPath();
    }

    /** Encrypts a plaintext password for persistence. Blank input stays blank. */
    public String encrypt(String plain) {
        if (plain == null || plain.isEmpty()) {
            return "";
        }
        try {
            byte[] iv = new byte[IV_LEN];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key(), new GCMParameterSpec(TAG_BITS, iv));
            byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(ct, 0, out, iv.length, ct.length);
            return PREFIX + Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException("无法加密密码：" + e.getMessage(), e);
        }
    }

    /** Resolves a stored value back to its plaintext password. */
    public String decrypt(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        if (value.startsWith(ENV_PREFIX)) {
            String name = value.substring(ENV_PREFIX.length()).trim();
            String v = System.getenv(name);
            if (v == null) {
                throw new IllegalStateException("环境变量 " + name + " 不存在，无法解析数据库密码");
            }
            return v;
        }
        if (!value.startsWith(PREFIX)) {
            // Legacy / plaintext value (e.g. imported configuration).
            return value;
        }
        try {
            byte[] all = Base64.getDecoder().decode(value.substring(PREFIX.length()));
            if (all.length <= IV_LEN) {
                throw new IllegalStateException("密文长度不足");
            }
            byte[] iv = Arrays.copyOfRange(all, 0, IV_LEN);
            byte[] ct = Arrays.copyOfRange(all, IV_LEN, all.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "无法解密已保存的密码（secret.key 可能已更换，请重新输入密码）：" + e.getMessage(), e);
        }
    }

    public boolean isEncrypted(String value) {
        return value != null && value.startsWith(PREFIX);
    }

    private SecretKeySpec key() throws IOException {
        SecretKeySpec k = key;
        if (k != null) {
            return k;
        }
        synchronized (this) {
            if (key != null) {
                return key;
            }
            key = loadOrCreateKey();
            return key;
        }
    }

    private SecretKeySpec loadOrCreateKey() throws IOException {
        Files.createDirectories(dataDir);
        Path file = dataDir.resolve(KEY_FILE);
        byte[] raw;
        if (Files.exists(file)) {
            String b64 = Files.readString(file, StandardCharsets.UTF_8).strip();
            raw = Base64.getDecoder().decode(b64);
            if (raw.length != 32) {
                throw new IllegalStateException(
                        file + " 内容不是 32 字节密钥，请删除该文件后重新输入数据库密码");
            }
        } else {
            raw = new byte[32];
            random.nextBytes(raw);
            Path tmp = Files.createTempFile(dataDir, "secret", ".tmp");
            Files.writeString(tmp, Base64.getEncoder().encodeToString(raw), StandardCharsets.UTF_8);
            lockDown(tmp);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            log.info("已生成新的密码加密密钥 {}", file);
        }
        return new SecretKeySpec(raw, "AES");
    }

    private void lockDown(Path file) {
        try {
            Set<PosixFilePermission> perms = PosixFilePermissions.fromString("rw-------");
            Files.setPosixFilePermissions(file, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows: the file inherits the data directory ACL.
        }
    }
}
