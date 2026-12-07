/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.gateway.ha.persistence;

import com.zaxxer.hikari.HikariDataSource;
import io.trino.gateway.ha.config.DataStoreConfiguration;
import io.trino.gateway.ha.config.HaGatewayConfiguration;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.util.Properties;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class TestJdbcConnectionManager
{
    @Test
    void testOauth2RoutingSweepScheduledWhenEnabled()
    {
        try (JdbcConnectionManager connectionManager = new JdbcConnectionManager(dataStoreConfig("jdbc:postgresql://localhost:5432/mydb"), gatewayConfig(true))) {
            assertThat(connectionManager.isOauth2RoutingSweepScheduled()).isTrue();
        }
    }

    @Test
    void testOauth2RoutingSweepNotScheduledWhenDisabled()
    {
        try (JdbcConnectionManager connectionManager = new JdbcConnectionManager(dataStoreConfig("jdbc:postgresql://localhost:5432/mydb"), gatewayConfig(false))) {
            assertThat(connectionManager.isOauth2RoutingSweepScheduled()).isFalse();
        }
    }

    @Test
    void testUnknownJdbcPrefixAllowedWhenOauth2RoutingDisabled()
    {
        try (JdbcConnectionManager connectionManager = new JdbcConnectionManager(dataStoreConfig("jdbc:h2:mem:test"), gatewayConfig(false))) {
            assertThat(connectionManager.isOauth2RoutingSweepScheduled()).isFalse();
        }
    }

    @Test
    void testUnknownJdbcPrefixRejectedWhenOauth2RoutingEnabled()
    {
        assertThatThrownBy(() -> new JdbcConnectionManager(dataStoreConfig("jdbc:h2:mem:test"), gatewayConfig(true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid JDBC URL: jdbc:h2:mem:test. Only PostgreSQL, MySQL, and Oracle are supported.");
    }

    @Test
    void testNullMaxPoolSizeDefaultsToBoundedHikariPool()
            throws Exception
    {
        Driver fakeDriver = new FakeDriver();
        DriverManager.registerDriver(fakeDriver);
        try {
            try (JdbcConnectionManager defaultPool = new JdbcConnectionManager(dataStoreConfig("jdbc:uqp-fake:mem"), gatewayConfig(false))) {
                assertThat(defaultPool.getJdbi()).isNotNull();
                HikariDataSource ds = defaultPool.getDataSource();
                assertThat(ds).isNotNull();
                assertThat(ds.getMaximumPoolSize()).isEqualTo(JdbcConnectionManager.DEFAULT_MAX_POOL_SIZE);
                assertThat(ds.getConnectionTimeout()).isEqualTo(JdbcConnectionManager.DEFAULT_CONNECTION_TIMEOUT_MS);
            }
            DataStoreConfiguration explicit = new DataStoreConfiguration("jdbc:uqp-fake:mem", "sa", "sa", "", true, 4, true, 7);
            try (JdbcConnectionManager explicitPool = new JdbcConnectionManager(explicit, gatewayConfig(false))) {
                assertThat(explicitPool.getJdbi()).isNotNull();
                HikariDataSource ds = explicitPool.getDataSource();
                assertThat(ds).isNotNull();
                assertThat(ds.getMaximumPoolSize()).isEqualTo(7);
                assertThat(ds.getConnectionTimeout()).isEqualTo(JdbcConnectionManager.DEFAULT_CONNECTION_TIMEOUT_MS);
            }
        }
        finally {
            DriverManager.deregisterDriver(fakeDriver);
        }
    }

    private static DataStoreConfiguration dataStoreConfig(String jdbcUrl)
    {
        return new DataStoreConfiguration(jdbcUrl, "sa", "sa", "", true, 4, true, null);
    }

    private static HaGatewayConfiguration gatewayConfig(boolean oauth2RoutingEnabled)
    {
        HaGatewayConfiguration configuration = new HaGatewayConfiguration();
        configuration.getRouting().setOauth2RoutingEnabled(oauth2RoutingEnabled);
        return configuration;
    }

    private static final class FakeDriver
            implements Driver
    {
        @Override
        public Connection connect(String url, Properties info)
                throws SQLException
        {
            if (!acceptsURL(url)) {
                return null;
            }
            Connection conn = mock(Connection.class);
            when(conn.isValid(anyInt())).thenReturn(true);
            when(conn.isClosed()).thenReturn(false);
            when(conn.getAutoCommit()).thenReturn(true);
            when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
            return conn;
        }

        @Override
        public boolean acceptsURL(String url)
        {
            return url != null && url.startsWith("jdbc:uqp-fake:");
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info)
        {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion()
        {
            return 1;
        }

        @Override
        public int getMinorVersion()
        {
            return 0;
        }

        @Override
        public boolean jdbcCompliant()
        {
            return false;
        }

        @Override
        public Logger getParentLogger()
        {
            return Logger.getGlobal();
        }
    }
}
