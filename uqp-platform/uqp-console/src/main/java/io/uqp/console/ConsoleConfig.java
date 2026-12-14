package io.uqp.console;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Settings of uqp-console, all from environment variables. Secrets and environment-specific addresses have no
 * built-in values: the deployment must set them (apps/03-console.yaml), or the console refuses to start.
 */
public record ConsoleConfig(
        int port,
        String dbUrl,
        String dbUser,
        String dbPassword,
        String trinoRgDbUrl,
        String trinoRgDbUser,
        String trinoRgDbPassword,
        Path masterKeyDir,
        Path signKeyDir,
        String signKid,
        Path tlsCertFile,
        Path tlsKeyFile,
        Path internalTokensDir,
        String gatewayAnalyticUrl,
        Path caCertFile,
        String ssoIntrospectUrl,
        String ssoAudience,
        String hrUrl,
        String authzUrl,
        Set<String> admins,
        ZoneOffset usageDayOffset,
        int configReloadSeconds,
        boolean seedDemo,
        Path sessionKeyFile,
        OidcConfig oidc)
{
    public record OidcConfig(
            String issuerUrl,
            String authorizeUrl,
            String tokenUrl,
            String userinfoUrl,
            String clientId,
            String clientSecret,
            String redirectUri,
            String scopes,
            boolean allowTokenLogin)
    {
        public static final OidcConfig DEFAULT = new OidcConfig("", "", "", "", "", "", "", "openid profile email", true);

        public boolean enabled()
        {
            return authorizeUrl != null && !authorizeUrl.isBlank()
                    && tokenUrl != null && !tokenUrl.isBlank()
                    && clientId != null && !clientId.isBlank();
        }
    }

    public ConsoleConfig(
            int port,
            String dbUrl,
            String dbUser,
            String dbPassword,
            String trinoRgDbUrl,
            String trinoRgDbUser,
            String trinoRgDbPassword,
            Path masterKeyDir,
            Path signKeyDir,
            String signKid,
            Path tlsCertFile,
            Path tlsKeyFile,
            Path internalTokensDir,
            String gatewayAnalyticUrl,
            Path caCertFile,
            String ssoIntrospectUrl,
            String ssoAudience,
            String hrUrl,
            String authzUrl,
            Set<String> admins,
            ZoneOffset usageDayOffset,
            int configReloadSeconds,
            boolean seedDemo)
    {
        this(port, dbUrl, dbUser, dbPassword, trinoRgDbUrl, trinoRgDbUser, trinoRgDbPassword, masterKeyDir,
                signKeyDir, signKid, tlsCertFile, tlsKeyFile, internalTokensDir, gatewayAnalyticUrl, caCertFile,
                ssoIntrospectUrl, ssoAudience, hrUrl, authzUrl, admins, usageDayOffset, configReloadSeconds, seedDemo,
                null, OidcConfig.DEFAULT);
    }

    public ConsoleConfig(
            int port,
            String dbUrl,
            String dbUser,
            String dbPassword,
            String trinoRgDbUrl,
            String trinoRgDbUser,
            String trinoRgDbPassword,
            Path masterKeyDir,
            Path signKeyDir,
            String signKid,
            Path tlsCertFile,
            Path tlsKeyFile,
            Path internalTokensDir,
            String gatewayAnalyticUrl,
            Path caCertFile,
            String ssoIntrospectUrl,
            String ssoAudience,
            String hrUrl,
            String authzUrl,
            Set<String> admins,
            ZoneOffset usageDayOffset,
            int configReloadSeconds,
            boolean seedDemo,
            Path sessionKeyFile)
    {
        this(port, dbUrl, dbUser, dbPassword, trinoRgDbUrl, trinoRgDbUser, trinoRgDbPassword, masterKeyDir,
                signKeyDir, signKid, tlsCertFile, tlsKeyFile, internalTokensDir, gatewayAnalyticUrl, caCertFile,
                ssoIntrospectUrl, ssoAudience, hrUrl, authzUrl, admins, usageDayOffset, configReloadSeconds, seedDemo,
                sessionKeyFile, OidcConfig.DEFAULT);
    }
    public static ConsoleConfig fromEnv()
            throws IOException
    {
        return from(System::getenv);
    }

    static ConsoleConfig from(Function<String, String> env)
            throws IOException
    {
        List<String> missing = new ArrayList<>();
        String dbPassword = get(env, "UQP_DB_PASSWORD", null);
        if (dbPassword == null) {
            String file = get(env, "UQP_DB_PASSWORD_FILE", null);
            if (file != null && Files.isRegularFile(Path.of(file))) {
                dbPassword = Files.readString(Path.of(file), StandardCharsets.UTF_8).trim();
            }
            if (dbPassword == null || dbPassword.isEmpty()) {
                missing.add("UQP_DB_PASSWORD (or UQP_DB_PASSWORD_FILE)");
            }
        }
        String dbUrl = required(env, "UQP_DB_URL", missing);
        String dbUser = required(env, "UQP_DB_USER", missing);
        // Trino's resource-group database (Secret uqp-console-trino-rg): the console writes each cluster's backstop tree there.
        String trinoRgUrl = required(env, "UQP_TRINO_RG_DB_URL", missing);
        String trinoRgUser = required(env, "UQP_TRINO_RG_DB_USER", missing);
        String trinoRgPassword = required(env, "UQP_TRINO_RG_DB_PASSWORD", missing);
        String gatewayUrl = required(env, "UQP_GATEWAY_ANALYTIC_URL", missing);
        String ssoUrl = required(env, "UQP_SSO_INTROSPECT_URL", missing);
        Set<String> admins = parseAdmins(get(env, "UQP_CONSOLE_ADMINS", ""));
        if (admins.isEmpty()) {
            missing.add("UQP_CONSOLE_ADMINS");
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("uqp-console is missing required settings: " + String.join(", ", missing));
        }
        String oidcIssuer = get(env, "UQP_OIDC_ISSUER_URL", "").replaceAll("/+$", "");
        OidcConfig oidc = new OidcConfig(
                oidcIssuer,
                get(env, "UQP_OIDC_AUTHORIZE_URL", oidcIssuer.isEmpty() ? "" : oidcIssuer + "/authorize"),
                get(env, "UQP_OIDC_TOKEN_URL", oidcIssuer.isEmpty() ? "" : oidcIssuer + "/token"),
                get(env, "UQP_OIDC_USERINFO_URL", oidcIssuer.isEmpty() ? "" : oidcIssuer + "/userinfo"),
                get(env, "UQP_OIDC_CLIENT_ID", ""),
                get(env, "UQP_OIDC_CLIENT_SECRET", ""),
                get(env, "UQP_OIDC_REDIRECT_URI", ""),
                get(env, "UQP_OIDC_SCOPES", "openid profile email"),
                Boolean.parseBoolean(get(env, "UQP_ALLOW_TOKEN_LOGIN", "true")));
        boolean tlsEnabled = Boolean.parseBoolean(get(env, "UQP_TLS_ENABLED", "true"));
        String tlsCertRaw = get(env, "UQP_TLS_CERT_FILE", tlsEnabled ? "/etc/uqp/tls/tls.crt" : null);
        String tlsKeyRaw = get(env, "UQP_TLS_KEY_FILE", tlsEnabled ? "/etc/uqp/tls/tls.key" : null);
        String caCertRaw = get(env, "UQP_CA_CERT_FILE", null);
        int defaultPort = (tlsEnabled && tlsCertRaw != null && tlsKeyRaw != null) ? 8443 : 8080;
        return new ConsoleConfig(
                Integer.parseInt(get(env, "UQP_CONSOLE_PORT", String.valueOf(defaultPort))),
                dbUrl,
                dbUser,
                dbPassword,
                trinoRgUrl,
                trinoRgUser,
                trinoRgPassword,
                Path.of(get(env, "UQP_MASTER_KEY_DIR", "/etc/uqp/master-key")),
                Path.of(get(env, "UQP_CONSOLE_SIGN_DIR", "/etc/uqp/console-sign")),
                get(env, "UQP_CONSOLE_SIGN_KID", "c1"),
                (tlsEnabled && tlsCertRaw != null) ? Path.of(tlsCertRaw) : null,
                (tlsEnabled && tlsKeyRaw != null) ? Path.of(tlsKeyRaw) : null,
                Path.of(get(env, "UQP_INTERNAL_TOKENS_DIR", "/etc/uqp/internal-tokens")),
                gatewayUrl,
                caCertRaw == null ? null : Path.of(caCertRaw),
                ssoUrl,
                get(env, "UQP_SSO_AUDIENCE", "uqp-gateway"),
                get(env, "UQP_HR_URL", ""),
                get(env, "UQP_AUTHZ_URL", ""),
                admins,
                parseOffset(get(env, "UQP_USAGE_DAY_OFFSET", "+08:00")),
                parseSeconds("UQP_CONFIG_RELOAD_SECONDS", get(env, "UQP_CONFIG_RELOAD_SECONDS", "30")),
                // Demo records (test datasources, accounts, local Trino) only for the local deployment.
                "true".equalsIgnoreCase(get(env, "UQP_SEED_DEMO", "false")),
                get(env, "UQP_SESSION_KEY_FILE", null) == null ? null : Path.of(get(env, "UQP_SESSION_KEY_FILE", "")),
                oidc);
    }

    /** Never prints the database passwords. */
    @Override
    public String toString()
    {
        return "ConsoleConfig[port=" + port + ", dbUrl=" + dbUrl + ", dbUser=" + dbUser
                + ", trinoRgDbUrl=" + trinoRgDbUrl + ", trinoRgDbUser=" + trinoRgDbUser
                + ", tlsCertFile=" + tlsCertFile + ", internalTokensDir=" + internalTokensDir
                + ", gatewayAnalyticUrl=" + gatewayAnalyticUrl + ", ssoIntrospectUrl=" + ssoIntrospectUrl
                + ", ssoAudience=" + ssoAudience + ", hrUrl=" + hrUrl + ", authzUrl=" + authzUrl + ", admins=" + admins
                + ", usageDayOffset=" + usageDayOffset + ", configReloadSeconds=" + configReloadSeconds + ", seedDemo=" + seedDemo + "]";
    }

    /** A positive number of seconds. */
    static int parseSeconds(String key, String value)
    {
        try {
            int seconds = Integer.parseInt(value.trim());
            if (seconds > 0) {
                return seconds;
            }
        }
        catch (NumberFormatException e) {
            // reported below
        }
        throw new IllegalArgumentException(key + " must be a positive number of seconds, got " + value);
    }

    /** Comma-separated account names; blanks are ignored. */
    static Set<String> parseAdmins(String csv)
    {
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    static ZoneOffset parseOffset(String value)
    {
        try {
            return ZoneOffset.of(value.trim());
        }
        catch (DateTimeException e) {
            throw new IllegalArgumentException("UQP_USAGE_DAY_OFFSET must look like +08:00, got " + value, e);
        }
    }

    private static String required(Function<String, String> env, String key, List<String> missing)
    {
        String value = get(env, key, null);
        if (value == null) {
            missing.add(key);
        }
        return value;
    }

    private static String get(Function<String, String> env, String key, String fallback)
    {
        String v = env.apply(key);
        return v == null || v.isBlank() ? fallback : v.trim();
    }
}
