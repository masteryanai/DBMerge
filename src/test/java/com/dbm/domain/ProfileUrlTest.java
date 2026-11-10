package com.dbm.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** URL building for profiles, including operators typing {@code host:port} into the host field. */
class ProfileUrlTest {

    private Profile sqlServer(String host, Integer port) {
        Profile p = new Profile();
        p.setName("probe");
        p.setDbType(DbType.SQLSERVER);
        p.setHost(host);
        p.setPort(port);
        p.setDatabase("probe");
        p.setUsername("probe");
        return p;
    }

    @Test
    void buildsUrlFromHostAndPort() {
        Profile p = sqlServer("127.0.0.1", 1433);
        assertThat(p.effectiveJdbcUrl()).isEqualTo(
                "jdbc:sqlserver://127.0.0.1:1433;databaseName=probe;encrypt=false;trustServerCertificate=true;loginTimeout=15");
    }

    @Test
    void splitsPortTypedIntoHostField() {
        Profile p = sqlServer("tunnel.example.com:13306", null);
        assertThat(p.effectiveHost()).isEqualTo("tunnel.example.com");
        assertThat(p.effectivePort()).isEqualTo(13306);
        assertThat(p.effectiveJdbcUrl())
                .startsWith("jdbc:sqlserver://tunnel.example.com:13306;databaseName=probe")
                .doesNotContain("13306:13306");
    }

    @Test
    void explicitHostPortWinsOverStoredDefaultPort() {
        // The connection form defaults the port column, so the stored port may be 1433
        // while the operator typed host:port; the explicit suffix must still win.
        Profile p = sqlServer("tunnel.example.com:13306", 1433);
        assertThat(p.effectivePort()).isEqualTo(13306);
        assertThat(p.effectiveJdbcUrl()).startsWith("jdbc:sqlserver://tunnel.example.com:13306");
    }

    @Test
    void keepsSchemeLikeHostValuesUntouched() {
        Profile p = sqlServer("http://tunnel.example.com", null);
        assertThat(p.effectiveHost()).isEqualTo("http://tunnel.example.com");
        assertThat(p.effectivePort()).isEqualTo(1433);
    }

    @Test
    void customJdbcUrlIsReturnedVerbatim() {
        Profile p = sqlServer("", null);
        p.setJdbcUrl("jdbc:sqlserver://db.example.com:1433;databaseName=ERP;encrypt=false;trustServerCertificate=true");
        assertThat(p.effectiveJdbcUrl()).isEqualTo(
                "jdbc:sqlserver://db.example.com:1433;databaseName=ERP;encrypt=false;trustServerCertificate=true");
    }
}
