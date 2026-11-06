package com.dbm.metadata;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;

import com.dbm.jdbc.JdbcUtil;

/**
 * Forward-only result cursor that renders every column as a normalised display
 * string (same normalisation as {@link JdbcUtil#readValue}), so rows coming from
 * different databases can be compared and hashed without type juggling.
 */
public final class RowCursor implements AutoCloseable {

    private final ResultSet rs;
    private final int columnCount;
    private final String[] buffer;

    private RowCursor(ResultSet rs, int columnCount) {
        this.rs = rs;
        this.columnCount = columnCount;
        this.buffer = new String[columnCount];
    }

    /**
     * Open a cursor. {@code sql} must be a SELECT — it is executed through the
     * read-only proxy, so any non-SELECT statement is rejected.
     */
    public static RowCursor open(Connection conn, String sql, int fetchSize) throws SQLException {
        var ps = conn.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        try {
            ps.setFetchSize(fetchSize > 0 ? fetchSize : 500);
        } catch (SQLException ignore) {
            // some drivers reject fetch size on certain statement types
        }
        try {
            ResultSet rs = ps.executeQuery();
            return new RowCursor(rs, rs.getMetaData().getColumnCount());
        } catch (SQLException e) {
            JdbcUtil.closeQuietly(ps);
            throw e;
        }
    }

    public boolean next() throws SQLException {
        return rs.next();
    }

    /** Values of the current row, 0-based, normalised to display strings (never null). */
    public String[] values() throws SQLException {
        for (int i = 0; i < columnCount; i++) {
            buffer[i] = JdbcUtil.readValue(rs, i + 1);
        }
        return buffer;
    }

    /** Value by 0-based column position of the current row. */
    public String value(int zeroBasedIndex) throws SQLException {
        return JdbcUtil.readValue(rs, zeroBasedIndex + 1);
    }

    public int columnCount() {
        return columnCount;
    }

    @Override
    public void close() {
        try {
            rs.getStatement().close();
        } catch (Exception ignore) {
            // ignore
        }
        JdbcUtil.closeQuietly(rs);
    }
}
