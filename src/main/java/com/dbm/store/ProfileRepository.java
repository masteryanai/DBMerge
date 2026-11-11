package com.dbm.store;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.dbm.config.DbMergeProperties;
import com.dbm.domain.*;
import com.dbm.safety.SecretCipher;
import com.fasterxml.jackson.core.type.TypeReference;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;

/**
 * Persistence of connection profiles (the only mutable configuration of the
 * tool). Thread safe: the whole list is guarded by a monitor and written
 * atomically on every change.
 */
@Slf4j
@Component
public class ProfileRepository {

    private static final String FILE = "profiles.json";
    /** 密码密文单独落一个文件：Profile.passwordEnc 带 @JsonIgnore，不能写进 profiles.json。 */
    private static final String SECRETS_FILE = "secrets.json";

    private final JsonStore store;
    private final SecretCipher cipher;
    private final DbMergeProperties properties;
    private final Object lock = new Object();
    private final List<Profile> cache = new ArrayList<>();
    private boolean loaded;

    public ProfileRepository(JsonStore store, SecretCipher cipher, DbMergeProperties properties) {
        this.store = store;
        this.cipher = cipher;
        this.properties = properties;
    }

    @PostConstruct
    void bootstrap() {
        synchronized (lock) {
            ensureLoaded();
            if (cache.isEmpty() && !properties.getSeedProfiles().isEmpty()) {
                seed();
            } else if (!cache.isEmpty() && readSecrets().isEmpty()) {
                log.warn("检测到连接配置缺少已保存的密码（可能是旧版本数据），请到「连接管理」重新输入密码后再使用。");
            }
        }
    }

    private void seed() {
        int i = 0;
        for (DbMergeProperties.SeedProfile s : properties.getSeedProfiles()) {
            Profile p = new Profile();
            p.setName(s.getName());
            p.setRole(parseRole(s.getRole()));
            p.setDbType(parseType(s.getDbType()));
            p.setHost(s.getHost());
            p.setPort(s.getPort());
            p.setDatabase(s.getDatabase());
            p.setUsername(s.getUsername());
            p.setPasswordEnc(cipher.encrypt(s.getPassword()));
            p.setReadOnly(s.isReadOnly() || p.getRole() == Role.OLD);
            p.setRemark(s.getRemark());
            p.setId("p" + (++i));
            p.setCreatedAt(Instant.now());
            p.setUpdatedAt(p.getCreatedAt());
            cache.add(p);
        }
        persist();
        log.info("已根据配置创建 {} 个初始数据库连接", cache.size());
    }

    public List<Profile> findAll() {
        synchronized (lock) {
            ensureLoaded();
            List<Profile> copy = new ArrayList<>(cache);
            copy.sort(Comparator.comparingInt((Profile p) -> roleOrder(p.getRole()))
                    .thenComparing(p -> p.getName() == null ? "" : p.getName()));
            return copy;
        }
    }

    public Optional<Profile> find(String id) {
        if (id == null) {
            return Optional.empty();
        }
        synchronized (lock) {
            ensureLoaded();
            return cache.stream().filter(p -> id.equals(p.getId())).findFirst();
        }
    }

    public Profile findRequired(String id) {
        return find(id).orElseThrow(() ->
                new IllegalArgumentException("连接配置不存在: " + id));
    }

    public List<Profile> findByRole(Role role) {
        return findAll().stream().filter(p -> p.getRole() == role).collect(Collectors.toList());
    }

    /**
     * Creates or updates a profile. When {@code plainPassword} is blank the
     * previously stored password is kept.
     */
    public Profile save(Profile incoming, String plainPassword) {
        synchronized (lock) {
            ensureLoaded();
            Profile stored;
            boolean isNew = incoming.getId() == null || incoming.getId().isBlank();
            if (isNew) {
                stored = new Profile();
                stored.setId(nextId());
                stored.setCreatedAt(Instant.now());
                cache.add(stored);
            } else {
                stored = cache.stream()
                        .filter(p -> incoming.getId().equals(p.getId()))
                        .findFirst()
                        .orElseGet(() -> {
                            Profile p = new Profile();
                            p.setId(incoming.getId());
                            p.setCreatedAt(Instant.now());
                            cache.add(p);
                            return p;
                        });
            }
            stored.setName(incoming.getName());
            stored.setRole(incoming.getRole());
            stored.setDbType(incoming.getDbType());
            stored.setHost(incoming.getHost());
            stored.setPort(incoming.getPort());
            stored.setDatabase(incoming.getDatabase());
            stored.setUsername(incoming.getUsername());
            stored.setReadOnly(incoming.isReadOnly() || incoming.getRole() == Role.OLD);
            stored.setJdbcUrl(incoming.getJdbcUrl());
            stored.setProperties(incoming.getProperties());
            stored.setOracleSid(incoming.isOracleSid());
            stored.setRemark(incoming.getRemark());
            stored.setParentProfileId(incoming.getParentProfileId());
            stored.setCopiedDatabase(incoming.getCopiedDatabase());
            stored.setBackupFilePath(incoming.getBackupFilePath());
            stored.setCopiedAt(incoming.getCopiedAt());
            stored.setUpdatedAt(Instant.now());
            if (stored.getRole() == Role.REPLICA) {
                validateReplica(stored);
            }
            if (plainPassword != null && !plainPassword.isBlank()) {
                stored.setPasswordEnc(cipher.encrypt(plainPassword));
            }
            persist();
            return stored;
        }
    }

    /**
     * 仅用于「草稿测试」：把临时输入的明文密码加密成密文，不落盘、不影响已保存的配置。
     * 传入空值返回 null（表示沿用已保存的密码）。
     */
    public String encryptPassword(String plainPassword) {
        return plainPassword == null || plainPassword.isBlank() ? null : cipher.encrypt(plainPassword);
    }

    /** 旧库副本必须绑定一个已存在的正式旧库连接；且不能绑定自己。 */
    private void validateReplica(Profile replica) {
        String parentId = replica.getParentProfileId();
        if (parentId == null || parentId.isBlank()) {
            throw new IllegalArgumentException(
                    "「旧库副本」必须绑定它对应的正式旧库连接：请在连接配置里选择『来源正式旧库』。");
        }
        if (parentId.equals(replica.getId())) {
            throw new IllegalArgumentException("旧库副本不能把自己作为来源正式旧库。");
        }
        boolean exists = cache.stream().anyMatch(p -> parentId.equals(p.getId()));
        if (!exists) {
            throw new IllegalArgumentException("来源正式旧库连接不存在: " + parentId);
        }
    }

    /** 某个正式旧库连接下的副本连接列表。 */
    public List<Profile> findReplicasOf(String parentProfileId) {
        return findAll().stream()
                .filter(p -> parentProfileId != null && parentProfileId.equals(p.getParentProfileId()))
                .collect(Collectors.toList());
    }

    public void delete(String id) {
        synchronized (lock) {
            ensureLoaded();
            List<Profile> children = cache.stream()
                    .filter(p -> id != null && id.equals(p.getParentProfileId()))
                    .collect(Collectors.toList());
            if (!children.isEmpty()) {
                throw new IllegalArgumentException("该连接是旧库副本 " + children.get(0).getName()
                        + " 的来源正式旧库，请先删除或改绑副本连接后再删除。");
            }
            cache.removeIf(p -> p.getId().equals(id));
            persist();
        }
    }

    public void markChecked(String id, boolean ok, String message) {
        synchronized (lock) {
            ensureLoaded();
            cache.stream().filter(p -> p.getId().equals(id)).findFirst().ifPresent(p -> {
                p.setLastCheckedAt(Instant.now());
                p.setLastCheckMessage(message);
                persist();
            });
        }
    }

    public boolean isEmpty() {
        synchronized (lock) {
            ensureLoaded();
            return cache.isEmpty();
        }
    }

    private void ensureLoaded() {
        if (loaded) {
            return;
        }
        List<Profile> list = store.read(FILE, new TypeReference<List<Profile>>() {
        }, new ArrayList<>());
        cache.clear();
        cache.addAll(list);
        applySecrets(readSecrets());
        loaded = true;
    }

    /** 读取连接密码密文（{@code {profileId: enc}}）。 */
    private Map<String, String> readSecrets() {
        Map<String, String> secrets = store.read(SECRETS_FILE,
                new TypeReference<LinkedHashMap<String, String>>() {
                }, new LinkedHashMap<>());
        return secrets == null ? new LinkedHashMap<>() : secrets;
    }

    private void applySecrets(Map<String, String> secrets) {
        if (secrets.isEmpty()) {
            return;
        }
        for (Profile p : cache) {
            String enc = secrets.get(p.getId());
            if (enc != null && !enc.isBlank()) {
                p.setPasswordEnc(enc);
            }
        }
    }

    private void persist() {
        Map<String, String> secrets = new LinkedHashMap<>();
        for (Profile p : cache) {
            if (p.getId() != null && p.getPasswordEnc() != null && !p.getPasswordEnc().isBlank()) {
                secrets.put(p.getId(), p.getPasswordEnc());
            }
        }
        store.write(FILE, cache);
        store.write(SECRETS_FILE, secrets);
    }

    private String nextId() {
        int max = 0;
        for (Profile p : cache) {
            if (p.getId() != null && p.getId().startsWith("p")) {
                try {
                    max = Math.max(max, Integer.parseInt(p.getId().substring(1)));
                } catch (NumberFormatException ignored) {
                    // non numeric id, ignore
                }
            }
        }
        return "p" + (max + 1);
    }

    private static int roleOrder(Role role) {
        return switch (role == null ? Role.OTHER : role) {
            case OLD -> 0;
            case NEW -> 1;
            case REPLICA -> 2;
            default -> 3;
        };
    }

    private static Role parseRole(String s) {
        try {
            return Role.valueOf(s == null ? "OTHER" : s.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return Role.OTHER;
        }
    }

    private static DbType parseType(String s) {
        try {
            return DbType.valueOf(s == null ? "SQLSERVER" : s.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return DbType.SQLSERVER;
        }
    }
}
