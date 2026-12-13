package io.trino.cli.bd;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** Environment variables and file locations of bd-cli. */
public final class BdEnv
{
    /** Directory for config, history.db, catalog cache and spill files (default ~/.bd-cli) */
    public static final String HOME = "BD_CLI_HOME";
    /** Config file checked before $BD_CLI_HOME/config and ~/.trino_config */
    public static final String CONFIG = "BD_CLI_CONFIG";
    /** Gateway URL when neither the command line nor the config file names one */
    public static final String SERVER = "BD_CLI_SERVER";
    /** Explicit HTTPS origin of Workspace. Its presence selects shared queries for save and run. */
    public static final String WORKSPACE_URL = "BD_CLI_WORKSPACE_URL";
    /** Access token when neither the command line nor the config file has one */
    public static final String TOKEN = "BD_CLI_TOKEN";
    /** Extra CA bundle (PEM) trusted next to the built-in CA; default /etc/uqp/ca/ca.crt when present */
    public static final String CA_FILE = "BD_CLI_CA_FILE";
    /** Hard cap on agent spill file bytes before cancelling the query (default 16 MiB) */
    public static final String MAX_SPILL_BYTES = "BD_CLI_MAX_SPILL_BYTES";

    private static volatile Map<String, String> overrides;

    private BdEnv() {}

    /** Tests only: replaces the whole environment; null restores the real one. */
    static void override(Map<String, String> values)
    {
        overrides = values == null ? null : new HashMap<>(values);
    }

    public static Optional<String> get(String name)
    {
        Map<String, String> values = overrides;
        String value = values != null ? values.get(name) : System.getenv(name);
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(value.strip());
    }

    public static Path home()
    {
        return get(HOME)
                .map(Path::of)
                .orElseGet(() -> Path.of(System.getProperty("user.home", "."), ".bd-cli"));
    }

    public static Path historyDatabase()
    {
        return home().resolve("history.db");
    }
}
