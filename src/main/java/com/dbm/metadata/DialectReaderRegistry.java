package com.dbm.metadata;

import java.util.*;

import org.springframework.stereotype.Component;

import com.dbm.domain.DbType;

/**
 * Dispatches to the {@link DialectReader} that matches a {@link DbType}.
 * Implementations of {@link DialectReader} are discovered as Spring beans.
 */
@Component
public class DialectReaderRegistry {

    private final Map<DbType, DialectReader> readers = new EnumMap<>(DbType.class);

    public DialectReaderRegistry(List<DialectReader> discovered) {
        for (DialectReader r : discovered) {
            readers.put(r.dbType(), r);
        }
    }

    public DialectReader forType(DbType type) {
        DialectReader r = readers.get(type);
        if (r == null) {
            throw new IllegalStateException("尚不支持该数据库类型: " + type);
        }
        return r;
    }

    public boolean supports(DbType type) {
        return readers.containsKey(type);
    }

    public Set<DbType> supportedTypes() {
        return readers.keySet();
    }
}
