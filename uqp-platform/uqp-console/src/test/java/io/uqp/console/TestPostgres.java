package io.uqp.console;

import org.jdbi.v3.core.Jdbi;
import org.postgresql.ds.PGSimpleDataSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Throwaway databases on the PostgreSQL 15 server that UQP_TEST_PG_URL names (a server URL such as
 * {@code jdbc:postgresql://host:5432/}), as UQP_TEST_PG_USER (default {@code postgres}) with UQP_TEST_PG_PASSWORD.
 * They are dropped on close unless UQP_TEST_KEEP_DATABASES=1.
 */
final class TestPostgres
        implements AutoCloseable
{
    private final String serverUrl = System.getenv("UQP_TEST_PG_URL").replaceAll("/+$", "/");
    private final String user = System.getenv().getOrDefault("UQP_TEST_PG_USER", "postgres");
    private final String password = System.getenv().getOrDefault("UQP_TEST_PG_PASSWORD", "");
    private final Jdbi server = Jdbi.create(serverUrl + "postgres", user, password);
    private final List<String> databases = new ArrayList<>();

    /** A new, empty database. */
    PGSimpleDataSource newDatabase()
    {
        String name = "uqp_t_" + Long.toString(ThreadLocalRandom.current().nextLong(1L << 40), 36);
        server.useHandle(h -> h.execute("CREATE DATABASE " + name + " ENCODING 'UTF8'"));
        databases.add(name);
        PGSimpleDataSource db = new PGSimpleDataSource();
        db.setURL(serverUrl + name);
        db.setUser(user);
        db.setPassword(password);
        db.setOptions("-c TimeZone=UTC");
        return db;
    }

    @Override
    public void close()
    {
        if (!"1".equals(System.getenv("UQP_TEST_KEEP_DATABASES"))) {
            server.useHandle(h -> databases.forEach(name -> h.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)")));
        }
    }

    /** Encryption with a new random master key (version 1). */
    static SecretCrypto newCrypto()
            throws IOException
    {
        Path keys = Files.createTempDirectory("uqp-test-master-key");
        byte[] key = new byte[32];
        ThreadLocalRandom.current().nextBytes(key);
        Files.writeString(keys.resolve("v1.key"), Base64.getEncoder().encodeToString(key));
        Files.writeString(keys.resolve("active-version"), "1");
        return new SecretCrypto(keys);
    }
}
