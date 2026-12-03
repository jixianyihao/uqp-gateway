package io.uqp.console;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConsoleConfigTest
{
    /** What apps/03-console.yaml sets. */
    private static Map<String, String> deployed()
    {
        Map<String, String> env = new HashMap<>();
        env.put("UQP_DB_URL", "jdbc:mysql://db:3306/uqp_gateway");
        env.put("UQP_DB_USER", "uqp_admin");
        env.put("UQP_DB_PASSWORD", "db-secret");
        env.put("UQP_GATEWAY_ANALYTIC_URL", "https://uqp-gateway.uqp.svc.cluster.local:8443");
        env.put("UQP_SSO_INTROSPECT_URL", "http://sso/introspect");
        env.put("UQP_CONSOLE_ADMINS", "ops1, ops2");
        env.put("UQP_TRINO_RG_DB_URL", "jdbc:mysql://uqp-mysql.uqp.svc.cluster.local:3306/trino_rg?sslMode=REQUIRED");
        env.put("UQP_TRINO_RG_DB_USER", "uqp_console_rg");
        env.put("UQP_TRINO_RG_DB_PASSWORD", "rg-secret");
        return env;
    }

    @Test
    void adminListIsCommaSeparated()
    {
        assertEquals(List.of("vip_admin", "alice", "bob"), List.copyOf(ConsoleConfig.parseAdmins(" vip_admin, alice ,,bob,")));
        assertTrue(ConsoleConfig.parseAdmins(" , ").isEmpty());
    }

    @Test
    void dayOffsetParses()
    {
        assertEquals(ZoneOffset.ofHours(8), ConsoleConfig.parseOffset("+08:00"));
        assertEquals(ZoneOffset.UTC, ConsoleConfig.parseOffset("Z"));
        assertThrows(IllegalArgumentException.class, () -> ConsoleConfig.parseOffset("Asia/Shanghai"));
    }

    @Test
    void secretsAndAddressesHaveNoBuiltInValues()
    {
        // No DB password, no internal token, no mock enterprise address and no admin list are made up.
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> ConsoleConfig.from(Map.<String, String>of()::get));
        for (String key : List.of("UQP_DB_PASSWORD", "UQP_DB_URL", "UQP_DB_USER", "UQP_GATEWAY_ANALYTIC_URL", "UQP_SSO_INTROSPECT_URL", "UQP_CONSOLE_ADMINS",
                "UQP_TRINO_RG_DB_URL", "UQP_TRINO_RG_DB_USER", "UQP_TRINO_RG_DB_PASSWORD")) {
            assertTrue(e.getMessage().contains(key), key + " is reported: " + e.getMessage());
        }
        Map<String, String> noPassword = deployed();
        noPassword.remove("UQP_DB_PASSWORD");
        assertThrows(IllegalStateException.class, () -> ConsoleConfig.from(noPassword::get));
        Map<String, String> noAdmins = deployed();
        noAdmins.put("UQP_CONSOLE_ADMINS", " , ");
        assertThrows(IllegalStateException.class, () -> ConsoleConfig.from(noAdmins::get));
    }

    @Test
    void deployedSettingsAndDefaults()
            throws Exception
    {
        ConsoleConfig c = ConsoleConfig.from(deployed()::get);
        assertEquals(8443, c.port(), "HTTPS only");
        assertEquals("db-secret", c.dbPassword());
        assertEquals(Path.of("/etc/uqp/tls/tls.crt"), c.tlsCertFile());
        assertEquals(Path.of("/etc/uqp/tls/tls.key"), c.tlsKeyFile());
        assertEquals(Path.of("/etc/uqp/internal-tokens"), c.internalTokensDir());
        assertEquals("uqp-gateway", c.ssoAudience(), "the audience the platform's SSO tokens carry, as on the gateway");
        assertEquals("", c.hrUrl(), "the preview works without HR and only warns");
        assertEquals(List.of("ops1", "ops2"), List.copyOf(c.admins()));
        assertEquals(ZoneOffset.ofHours(8), c.usageDayOffset());
        assertEquals(30, c.configReloadSeconds(), "the gateways' default reload interval (LLD 2.8)");
        assertFalse(c.toString().contains("db-secret"), "secrets never appear in the startup log line");
        assertFalse(c.toString().contains("rg-secret"));
        assertEquals("uqp_console_rg", c.trinoRgDbUser(), "the console's own account on Trino's resource-group database");
        assertEquals("rg-secret", c.trinoRgDbPassword());
        assertFalse(c.seedDemo(), "demo records only for the local deployment");
        Map<String, String> local = deployed();
        local.put("UQP_SEED_DEMO", "true");
        assertTrue(ConsoleConfig.from(local::get).seedDemo());
    }

    @Test
    void databasePasswordCanComeFromAFile(@TempDir Path dir)
            throws Exception
    {
        Path file = dir.resolve("password");
        Files.writeString(file, " from-file \n", StandardCharsets.UTF_8);
        Map<String, String> env = deployed();
        env.remove("UQP_DB_PASSWORD");
        env.put("UQP_DB_PASSWORD_FILE", file.toString());
        assertEquals("from-file", ConsoleConfig.from(env::get).dbPassword());
    }

    @Test
    void reloadIntervalIsAPositiveNumberOfSeconds()
            throws Exception
    {
        Map<String, String> env = deployed();
        env.put("UQP_CONFIG_RELOAD_SECONDS", " 10 ");
        assertEquals(10, ConsoleConfig.from(env::get).configReloadSeconds());
        for (String bad : List.of("0", "-5", "10s", "")) {
            assertThrows(IllegalArgumentException.class, () -> ConsoleConfig.parseSeconds("UQP_CONFIG_RELOAD_SECONDS", bad), bad);
        }
    }
}
