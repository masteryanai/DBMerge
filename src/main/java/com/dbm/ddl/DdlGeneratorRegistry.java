package com.dbm.ddl;

import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.dbm.domain.DbType;

/**
 * DDL 生成器注册表：按数据库类型路由到具体方言实现。
 *
 * <p>由 Spring 注入全部 {@link DdlGenerator} 实现（构造器注入 List），
 * 新增方言时只需新增一个 {@code @Component} 实现类即可自动注册。</p>
 */
@Component
public class DdlGeneratorRegistry {

    private final Map<DbType, DdlGenerator> generators = new EnumMap<>(DbType.class);

    public DdlGeneratorRegistry(List<DdlGenerator> generatorList) {
        if (generatorList != null) {
            for (DdlGenerator generator : generatorList) {
                if (generator == null || generator.dbType() == null) {
                    continue;
                }
                generators.put(generator.dbType(), generator);
            }
        }
    }

    /**
     * 取得指定数据库类型的 DDL 生成器。
     *
     * @throws IllegalArgumentException 数据库类型为空
     * @throws IllegalStateException    该类型没有可用的生成器
     */
    public DdlGenerator forType(DbType dbType) {
        if (dbType == null) {
            throw new IllegalArgumentException("数据库类型不能为空");
        }
        DdlGenerator generator = generators.get(dbType);
        if (generator == null) {
            throw new IllegalStateException("暂不支持生成 " + dbType.getDisplayName() + " 的 DDL 语句");
        }
        return generator;
    }

    public boolean supports(DbType dbType) {
        return dbType != null && generators.containsKey(dbType);
    }

    public Collection<DdlGenerator> all() {
        return generators.values();
    }
}
