package io.uqp.console;

import io.uqp.console.db.Sql;
import io.uqp.console.http.Json;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.api.migration.Context;
import org.flywaydb.core.api.migration.JavaMigration;
import org.flywaydb.core.api.output.MigrateResult;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Map;

/**
 * The console's tables in {@code uqp_gateway}, migrated by Flyway with the scripts in {@code db/migration}. Only the
 * local demo deployment ({@code UQP_SEED_DEMO=true}) also adds {@code db/demo}: the demo records and, encrypted with
 * the master key, their test credentials.
 *
 * <p>trino-gateway's own Flyway keeps {@code flyway_schema_history} in the same database, so the console's history is
 * {@code uqp_schema_history}. A database that is not empty but has no such history (trino-gateway started first, or
 * an earlier console created the tables) is baselined below V1, as trino-gateway does, so V1 still runs and leaves
 * what is there as it is. Flyway locks the history while it migrates, so replicas may start together.
 */
public final class SchemaMigration
{
    static final String HISTORY_TABLE = "uqp_schema_history";
    private static final Logger log = LoggerFactory.getLogger(SchemaMigration.class);

    private SchemaMigration() {}

    public static MigrateResult migrate(DataSource dataSource, SecretCrypto crypto, boolean seedDemo)
    {
        FluentConfiguration flyway = Flyway.configure()
                .dataSource(dataSource)
                .table(HISTORY_TABLE)
                .baselineOnMigrate(true)
                .baselineVersion("0")
                // A database that once had the demo records still starts without UQP_SEED_DEMO.
                .ignoreMigrationPatterns("*:future", "repeatable:missing");
        if (seedDemo) {
            flyway.locations("classpath:db/migration", "classpath:db/demo").javaMigrations(new DemoSecrets(crypto));
        }
        else {
            flyway.locations("classpath:db/migration");
        }
        MigrateResult result = flyway.load().migrate();
        if (seedDemo) {
            registerDemoTrino(Jdbi.create(dataSource));
        }
        return result;
    }

    /**
     * The demo deployment registers the local Trino cluster in trino-gateway's backend table. The gateway creates that
     * table itself, possibly after the console's first start, so this runs at every start and in the maintenance task,
     * and only while the table exists and is empty.
     */
    public static void registerDemoTrino(Jdbi jdbi)
    {
        jdbi.useHandle(SchemaMigration::registerDemoTrino);
    }

    private static void registerDemoTrino(Handle h)
    {
        if (!Sql.tableExists(h, "gateway_backend")) {
            return;
        }
        int rows = h.createQuery("SELECT COUNT(*) FROM gateway_backend").mapTo(Integer.class).one();
        if (rows == 0) {
            h.execute("""
                    INSERT INTO gateway_backend (name, routing_group, backend_url, external_url, active)
                    VALUES ('trino-local-1', 'adhoc', 'http://uqp-trino.uqp.svc.cluster.local:8080', 'http://uqp-trino.uqp.svc.cluster.local:8080', TRUE)
                    ON CONFLICT (name) DO NOTHING
                    """);
            log.info("Registered the local Trino cluster trino-local-1 in gateway_backend");
        }
    }

    /**
     * The demo data sources' test credentials, encrypted with the active master key, so they cannot be a SQL script.
     * Repeatable like {@code R__demo_records.sql}: applied once, next to the demo records.
     */
    static final class DemoSecrets
            implements JavaMigration
    {
        private static final String BIZ_MYSQL = "jdbc:mysql://uqp-biz-mysql.uqp.svc.cluster.local:3306/uqp_biz?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=utf8";

        private final SecretCrypto crypto;

        DemoSecrets(SecretCrypto crypto)
        {
            this.crypto = crypto;
        }

        @Override
        public MigrationVersion getVersion()
        {
            return null;
        }

        @Override
        public String getDescription()
        {
            return "demo secrets";
        }

        @Override
        public Integer getChecksum()
        {
            return null;
        }

        @Override
        public boolean canExecuteInTransaction()
        {
            return true;
        }

        @Override
        public void migrate(Context context)
                throws Exception
        {
            Connection c = context.getConnection();
            insert(c, "48", "analytic", Map.of("engine", "MYSQL", "jdbcUrl", BIZ_MYSQL, "username", "biz_rw", "password", "biz_rw_pass_2026"));
            insert(c, "48", "serving", Map.of("engine", "MYSQL", "jdbcUrl", BIZ_MYSQL, "username", "biz_ro", "password", "biz_ro_pass_2026"));
            insert(c, "30", "analytic", Map.of("engine", "SPARK", "jdbcUrl", "sc://uqp-spark-connect.uqp.svc.cluster.local:15002", "username", "spark", "password", ""));
        }

        private void insert(Connection c, String cid, String usage, Map<String, Object> credentials)
                throws SQLException
        {
            int keyVersion = crypto.activeKeyVersion();
            try (PreparedStatement insert = c.prepareStatement(
                    "INSERT INTO uqp_datasource_secret (cid, usage_type, key_version, secret_version, ciphertext) VALUES (?, ?, ?, 1, ?) ON CONFLICT (cid, usage_type) DO NOTHING")) {
                insert.setString(1, cid);
                insert.setString(2, usage);
                insert.setInt(3, keyVersion);
                insert.setBytes(4, crypto.encrypt(Json.write(credentials), keyVersion));
                insert.executeUpdate();
            }
        }
    }
}
