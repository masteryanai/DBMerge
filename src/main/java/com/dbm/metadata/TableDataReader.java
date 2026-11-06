package com.dbm.metadata;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import org.springframework.stereotype.Service;

import com.dbm.domain.DbType;
import com.dbm.jdbc.DbDialect;

/**
 * Builds and opens ordered SELECT statements for table data, so the diff engine
 * can merge-join two sorted streams. Read-only by construction.
 */
@Service
public class TableDataReader {

    /**
     * @param columns column names in the order they should be read (empty = *)
     * @param orderBy columns to ORDER BY (usually the primary key); may be empty
     */
    public String buildSelect(DbType dbType, String schema, String table,
                              List<String> columns, List<String> orderBy) {
        return buildSelect(dbType, schema, table, columns, orderBy, null);
    }

    /**
     * @param orderExpressions 追加在 ORDER BY 末尾的原样表达式（例如带 COLLATE 的二进制
     *                         tiebreak）。用于让数据库的排序结果与比对引擎的比较器完全一致：
     *                         SQL Server 的大小写不敏感排序规则会让「仅大小写不同」的键比较相等，
     *                         此时 ORDER BY 的顺序不确定，流式归并会错位。
     */
    public String buildSelect(DbType dbType, String schema, String table,
                              List<String> columns, List<String> orderBy,
                              List<String> orderExpressions) {
        StringBuilder sql = new StringBuilder("SELECT ");
        if (columns == null || columns.isEmpty()) {
            sql.append('*');
        } else {
            for (int i = 0; i < columns.size(); i++) {
                if (i > 0) {
                    sql.append(", ");
                }
                sql.append(DbDialect.quote(dbType, columns.get(i)));
            }
        }
        sql.append(" FROM ").append(DbDialect.qualify(dbType, schema, table));
        boolean hasOrderBy = orderBy != null && !orderBy.isEmpty();
        boolean hasExtra = orderExpressions != null && !orderExpressions.isEmpty();
        if (hasOrderBy || hasExtra) {
            sql.append(" ORDER BY ");
            boolean first = true;
            if (hasOrderBy) {
                for (int i = 0; i < orderBy.size(); i++) {
                    if (!first) {
                        sql.append(", ");
                    }
                    sql.append(DbDialect.quote(dbType, orderBy.get(i)));
                    first = false;
                }
            }
            if (hasExtra) {
                for (String expression : orderExpressions) {
                    if (expression == null || expression.isBlank()) {
                        continue;
                    }
                    if (!first) {
                        sql.append(", ");
                    }
                    sql.append(expression);
                    first = false;
                }
            }
        }
        return sql.toString();
    }

    public RowCursor open(Connection conn, DbType dbType, String schema, String table,
                          List<String> columns, List<String> orderBy, int fetchSize) throws SQLException {
        return open(conn, dbType, schema, table, columns, orderBy, null, fetchSize);
    }

    public RowCursor open(Connection conn, DbType dbType, String schema, String table,
                          List<String> columns, List<String> orderBy,
                          List<String> orderExpressions, int fetchSize) throws SQLException {
        String sql = buildSelect(dbType, schema, table, columns, orderBy, orderExpressions);
        return RowCursor.open(conn, sql, fetchSize);
    }
}
