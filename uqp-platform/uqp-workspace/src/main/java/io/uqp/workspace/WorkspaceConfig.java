package io.uqp.workspace;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Runtime configuration for {@code uqp-workspace}, loaded strictly from environment variables.
 * Never mounts {@code uqp-console-master-key}, {@code uqp-console-sign-private}, or {@code uqp_gateway} DB credentials.
 */
public record WorkspaceConfig(
        int port,
        Path tlsCertFile,
        Path tlsKeyFile,
        Path caCertFile,
        String dbUrl,
        String dbUser,
        String dbPassword,
        String redisUri,
        Path sessionKeyFile,
        Path tokenCryptoKeyFile,
        String consoleUrl,
        Path consoleWorkspaceTokenFile,
        String gatewayAnalyticUrl,
        Set<String> allowedDedicatedGatewayHosts,
        String ssoIntrospectUrl,
        String ssoAudience,
        int previewMaxRows,
        int execIdleTimeoutSec,
        Path spillDir,
        String gatewayPublicUrl,
        String consolePublicUrl,
        boolean consoleProxyEnabled,
        String podName,
        SparkConnectConfig sparkConnect,
        AirflowConfig airflow,
        JupyterConfig jupyter,
        String authzUrl,
        OidcConfig oidc,
        SecurityConfig security,
        SpillConfig spill,
        QueryOpsConfig queryOps,
        GovernanceConfig governance)
{
    public record SparkConnectConfig(String url, Path tokenFile, int maxConcurrency, int arrowMemoryMb, Map<String, String> catalogPermissions)
    {
        public static final SparkConnectConfig DISABLED = new SparkConnectConfig("", null, 4, 128);

        public SparkConnectConfig(String url, Path tokenFile, int maxConcurrency, int arrowMemoryMb)
        {
            this(url, tokenFile, maxConcurrency, arrowMemoryMb, catalogPermissions(""));
        }

        public SparkConnectConfig
        {
            catalogPermissions = Map.copyOf(catalogPermissions);
        }

        static Map<String, String> catalogPermissions(String configured)
        {
            if (configured.isBlank()) {
                return Map.of("spark_catalog", "spark", "spark", "spark");
            }
            Map<String, String> catalogs = new LinkedHashMap<>();
            for (String entry : configured.split(",", -1)) {
                String[] pair = entry.split("=", -1);
                String catalog = pair[0].strip().toLowerCase(Locale.ROOT);
                if (pair.length != 2 || !catalog.matches("[a-z_][a-z0-9_]*") || pair[1].isBlank() ||
                        catalogs.putIfAbsent(catalog, pair[1].strip()) != null) {
                    throw new IllegalArgumentException("Invalid or duplicate UQP_SPARK_CATALOG_PERMISSIONS mapping");
                }
            }
            return Map.copyOf(catalogs);
        }

        public boolean enabled()
        {
            return url != null && !url.isBlank();
        }
    }

    public record AirflowConfig(
            String url,
            String user,
            String password,
            String defaultDagId,
            String publicUrl,
            boolean allowExternalDagBinding)
    {
        public static final AirflowConfig DISABLED = new AirflowConfig("", "", "", "uqp_workspace_runner", "", false);

        public AirflowConfig(String url, String user, String password, String defaultDagId, String publicUrl)
        {
            this(url, user, password, defaultDagId, publicUrl, true);
        }

        public AirflowConfig
        {
            if (url != null && !url.isBlank()
                    && (user == null || user.isBlank() || password == null || password.isBlank())) {
                throw new IllegalArgumentException("Airflow 3.4.1 requires UQP_AIRFLOW_USER and UQP_AIRFLOW_PASSWORD");
            }
        }

        @Override
        public String toString()
        {
            return "AirflowConfig[enabled=" + enabled() + ", allowExternalDagBinding=" + allowExternalDagBinding + "]";
        }

        public boolean enabled()
        {
            return url != null && !url.isBlank();
        }
    }

    public record JupyterConfig(String url, String publicUrl, String token, String mode)
    {
        public static final JupyterConfig DISABLED = new JupyterConfig("", "", "", "lab");

        public boolean enabled()
        {
            return url != null && !url.isBlank();
        }

        public boolean isHub()
        {
            return "hub".equalsIgnoreCase(mode);
        }
    }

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

    public record SecurityConfig(boolean csrfEnforceOrigin, int loginRateLimitPerMin, Set<String> outboundAllowlist, boolean cliQueriesEnabled, boolean trustProxyHeaders)
    {
        public static final SecurityConfig DEFAULT = new SecurityConfig(true, 30, Set.of(), false, false);

        public SecurityConfig(boolean csrfEnforceOrigin, int loginRateLimitPerMin, Set<String> outboundAllowlist, boolean cliQueriesEnabled)
        {
            this(csrfEnforceOrigin, loginRateLimitPerMin, outboundAllowlist, cliQueriesEnabled, false);
        }
    }

    public record SpillConfig(
            String mode,
            Path localDir,
            String s3Endpoint,
            String s3Bucket,
            String s3Region,
            String s3Prefix,
            String s3AccessKey,
            String s3SecretKey)
    {
        public boolean isS3()
        {
            return "s3".equalsIgnoreCase(mode) && s3Endpoint != null && !s3Endpoint.isBlank() && s3Bucket != null && !s3Bucket.isBlank();
        }
    }

    public record QueryOpsConfig(int resultCacheTtlSec, int retentionDays, int auditRetentionDays)
    {
        public static final QueryOpsConfig DEFAULT = new QueryOpsConfig(60, 90, 180);
    }

    public record GovernanceConfig(
            boolean requireDdlApproval,
            boolean requireEtlApproval,
            long exportFreeRowLimit,
            boolean enforceSoD,
            int approvalTtlHours,
            Set<String> sandboxSchemaPrefixes,
            String oaWebhookUrl,
            String oaWebhookSecret)
    {
        public static final GovernanceConfig DEFAULT = new GovernanceConfig(
                false, false, 1000L, true, 24, Set.of("sandbox", "tmp", "temp", "dev"), "", "");

        public GovernanceConfig
        {
            sandboxSchemaPrefixes = sandboxSchemaPrefixes == null ? Set.of() : Set.copyOf(sandboxSchemaPrefixes);
            oaWebhookUrl = oaWebhookUrl == null ? "" : oaWebhookUrl.strip();
            oaWebhookSecret = oaWebhookSecret == null ? "" : oaWebhookSecret.strip();
        }

        public boolean isSandboxSchema(String schema)
        {
            if (schema == null || schema.isBlank()) {
                return false;
            }
            String s = schema.trim().toLowerCase(Locale.ROOT);
            for (String prefix : sandboxSchemaPrefixes) {
                String p = prefix.trim().toLowerCase(Locale.ROOT);
                if (!p.isEmpty() && (s.equals(p) || s.startsWith(p + "_") || s.startsWith(p))) {
                    return true;
                }
            }
            return false;
        }
    }

    public WorkspaceConfig(
            int port,
            Path tlsCertFile,
            Path tlsKeyFile,
            Path caCertFile,
            String dbUrl,
            String dbUser,
            String dbPassword,
            String redisUri,
            Path sessionKeyFile,
            Path tokenCryptoKeyFile,
            String consoleUrl,
            Path consoleWorkspaceTokenFile,
            String gatewayAnalyticUrl,
            Set<String> allowedDedicatedGatewayHosts,
            String ssoIntrospectUrl,
            String ssoAudience,
            int previewMaxRows,
            int execIdleTimeoutSec,
            Path spillDir,
            String gatewayPublicUrl,
            String consolePublicUrl,
            boolean consoleProxyEnabled,
            String podName,
            SparkConnectConfig sparkConnect,
            AirflowConfig airflow,
            JupyterConfig jupyter,
            String authzUrl,
            OidcConfig oidc,
            SecurityConfig security,
            SpillConfig spill,
            QueryOpsConfig queryOps)
    {
        this(port, tlsCertFile, tlsKeyFile, caCertFile, dbUrl, dbUser, dbPassword, redisUri, sessionKeyFile,
                tokenCryptoKeyFile, consoleUrl, consoleWorkspaceTokenFile, gatewayAnalyticUrl,
                allowedDedicatedGatewayHosts, ssoIntrospectUrl, ssoAudience, previewMaxRows, execIdleTimeoutSec,
                spillDir, gatewayPublicUrl, consolePublicUrl, consoleProxyEnabled, podName,
                sparkConnect, airflow, jupyter, authzUrl, oidc, security, spill, queryOps, GovernanceConfig.DEFAULT);
    }

    public WorkspaceConfig(
            int port,
            Path tlsCertFile,
            Path tlsKeyFile,
            Path caCertFile,
            String dbUrl,
            String dbUser,
            String dbPassword,
            String redisUri,
            Path sessionKeyFile,
            Path tokenCryptoKeyFile,
            String consoleUrl,
            Path consoleWorkspaceTokenFile,
            String gatewayAnalyticUrl,
            Set<String> allowedDedicatedGatewayHosts,
            String ssoIntrospectUrl,
            String ssoAudience,
            int previewMaxRows,
            int execIdleTimeoutSec,
            Path spillDir)
    {
        this(port, tlsCertFile, tlsKeyFile, caCertFile, dbUrl, dbUser, dbPassword, redisUri, sessionKeyFile,
                tokenCryptoKeyFile, consoleUrl, consoleWorkspaceTokenFile, gatewayAnalyticUrl,
                allowedDedicatedGatewayHosts, ssoIntrospectUrl, ssoAudience, previewMaxRows, execIdleTimeoutSec,
                spillDir, gatewayAnalyticUrl, "", false,
                "ws-local", SparkConnectConfig.DISABLED, AirflowConfig.DISABLED, JupyterConfig.DISABLED,
                "", OidcConfig.DEFAULT, SecurityConfig.DEFAULT,
                new SpillConfig("local", spillDir, "", "", "us-east-1", "uqp-workspace/spills", "", ""),
                QueryOpsConfig.DEFAULT);
    }

    public static WorkspaceConfig fromEnv()
            throws IOException
    {
        return from(System::getenv);
    }

    static WorkspaceConfig from(Function<String, String> env)
            throws IOException
    {
        List<String> missing = new ArrayList<>();
        String dbUrl = required(env, "UQP_WORKSPACE_DB_URL", missing);
        String dbUser = required(env, "UQP_WORKSPACE_DB_USER", missing);
        String dbPassword = get(env, "UQP_WORKSPACE_DB_PASSWORD", null);
        if (dbPassword == null) {
            String pwdFile = get(env, "UQP_WORKSPACE_DB_PASSWORD_FILE", null);
            if (pwdFile != null && Files.isRegularFile(Path.of(pwdFile))) {
                dbPassword = Files.readString(Path.of(pwdFile), StandardCharsets.UTF_8).trim();
            }
            if (dbPassword == null || dbPassword.isEmpty()) {
                missing.add("UQP_WORKSPACE_DB_PASSWORD");
            }
        }
        String redisUri = required(env, "UQP_REDIS_URI", missing);
        String consoleUrl = required(env, "UQP_CONSOLE_URL", missing);
        String gatewayUrl = required(env, "UQP_GATEWAY_ANALYTIC_URL", missing);
        String ssoUrl = required(env, "UQP_SSO_INTROSPECT_URL", missing);
        if (!missing.isEmpty()) {
            throw new IllegalStateException("uqp-workspace is missing required settings: " + String.join(", ", missing));
        }

        String tokenCrypto = get(env, "UQP_TOKEN_CRYPTO_KEY_FILE", null);
        Path spillDir = Path.of(get(env, "UQP_SPILL_DIR", "/tmp/ws-results"));

        String sparkTokenPath = get(env, "UQP_SPARK_CONNECT_TOKEN_FILE", null);
        SparkConnectConfig sparkConnect = new SparkConnectConfig(
                get(env, "UQP_SPARK_CONNECT_URL", ""),
                sparkTokenPath == null ? null : Path.of(sparkTokenPath),
                Math.max(1, Integer.parseInt(get(env, "UQP_SPARK_CONNECT_MAX_CONCURRENCY", "4"))),
                Math.max(32, Integer.parseInt(get(env, "UQP_ARROW_MEMORY_MB", "128"))),
                SparkConnectConfig.catalogPermissions(get(env, "UQP_SPARK_CATALOG_PERMISSIONS", "")));

        String airflowUrl = trimSlash(get(env, "UQP_AIRFLOW_URL", ""));
        AirflowConfig airflow = new AirflowConfig(
                airflowUrl,
                get(env, "UQP_AIRFLOW_USER", "uqp_airflow"),
                get(env, "UQP_AIRFLOW_PASSWORD", ""),
                get(env, "UQP_AIRFLOW_DEFAULT_DAG_ID", "uqp_workspace_runner"),
                trimSlash(get(env, "UQP_AIRFLOW_PUBLIC_URL", airflowUrl)),
                Boolean.parseBoolean(get(env, "UQP_AIRFLOW_ALLOW_EXTERNAL_DAG_BINDING", "true")));

        String jupyterUrl = trimSlash(get(env, "UQP_JUPYTER_URL", ""));
        JupyterConfig jupyter = new JupyterConfig(
                jupyterUrl,
                trimSlash(get(env, "UQP_JUPYTER_PUBLIC_URL", jupyterUrl)),
                get(env, "UQP_JUPYTER_TOKEN", ""),
                get(env, "UQP_JUPYTER_MODE", "lab"));

        String oidcIssuer = trimSlash(get(env, "UQP_OIDC_ISSUER_URL", ""));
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

        SecurityConfig security = new SecurityConfig(
                Boolean.parseBoolean(get(env, "UQP_CSRF_ENFORCE_ORIGIN", "true")),
                Math.max(1, Integer.parseInt(get(env, "UQP_LOGIN_RATE_LIMIT_PER_MIN", "30"))),
                parseCsv(get(env, "UQP_OUTBOUND_ALLOWLIST", "")),
                Boolean.parseBoolean(get(env, "UQP_WORKSPACE_CLI_QUERIES_ENABLED", "false")),
                Boolean.parseBoolean(get(env, "UQP_TRUST_PROXY_HEADERS", "false")));

        SpillConfig spill = new SpillConfig(
                get(env, "UQP_SPILL_MODE", "local"),
                spillDir,
                trimSlash(get(env, "UQP_SPILL_S3_ENDPOINT", "")),
                get(env, "UQP_SPILL_S3_BUCKET", ""),
                get(env, "UQP_SPILL_S3_REGION", "us-east-1"),
                get(env, "UQP_SPILL_S3_PREFIX", "uqp-workspace/spills"),
                get(env, "UQP_SPILL_S3_ACCESS_KEY", ""),
                get(env, "UQP_SPILL_S3_SECRET_KEY", ""));

        QueryOpsConfig queryOps = new QueryOpsConfig(
                Math.max(0, Integer.parseInt(get(env, "UQP_RESULT_CACHE_TTL_SEC", "60"))),
                Math.max(1, Integer.parseInt(get(env, "UQP_RETENTION_DAYS", "90"))),
                Math.max(1, Integer.parseInt(get(env, "UQP_AUDIT_RETENTION_DAYS", "180"))));

        Set<String> sandboxPrefixes = parseCsv(get(env, "UQP_GOVERNANCE_SANDBOX_SCHEMAS", "sandbox,tmp,temp,dev"));
        String oaSecret = get(env, "UQP_GOVERNANCE_OA_WEBHOOK_SECRET", "");
        String oaSecretFile = get(env, "UQP_GOVERNANCE_OA_WEBHOOK_SECRET_FILE", null);
        if (oaSecret.isBlank() && oaSecretFile != null && Files.isRegularFile(Path.of(oaSecretFile))) {
            oaSecret = Files.readString(Path.of(oaSecretFile), StandardCharsets.UTF_8).trim();
        }
        GovernanceConfig governance = new GovernanceConfig(
                Boolean.parseBoolean(get(env, "UQP_GOVERNANCE_REQUIRE_DDL_APPROVAL", "true")),
                Boolean.parseBoolean(get(env, "UQP_GOVERNANCE_REQUIRE_ETL_APPROVAL", "true")),
                Math.max(0L, Long.parseLong(get(env, "UQP_GOVERNANCE_EXPORT_FREE_ROWS", "1000"))),
                Boolean.parseBoolean(get(env, "UQP_GOVERNANCE_ENFORCE_SOD", "true")),
                Math.max(1, Integer.parseInt(get(env, "UQP_GOVERNANCE_APPROVAL_TTL_HOURS", "24"))),
                sandboxPrefixes,
                trimSlash(get(env, "UQP_GOVERNANCE_OA_WEBHOOK_URL", "")),
                oaSecret);

        boolean tlsEnabled = Boolean.parseBoolean(get(env, "UQP_TLS_ENABLED", "true"));
        String tlsCertRaw = get(env, "UQP_TLS_CERT_FILE", tlsEnabled ? "/etc/uqp/tls/tls.crt" : null);
        String tlsKeyRaw = get(env, "UQP_TLS_KEY_FILE", tlsEnabled ? "/etc/uqp/tls/tls.key" : null);
        String caCertRaw = get(env, "UQP_CA_CERT_FILE", null);
        int defaultPort = (tlsEnabled && tlsCertRaw != null && tlsKeyRaw != null) ? 8443 : 8080;

        return new WorkspaceConfig(
                Integer.parseInt(get(env, "UQP_WORKSPACE_PORT", String.valueOf(defaultPort))),
                (tlsEnabled && tlsCertRaw != null) ? Path.of(tlsCertRaw) : null,
                (tlsEnabled && tlsKeyRaw != null) ? Path.of(tlsKeyRaw) : null,
                caCertRaw == null ? null : Path.of(caCertRaw),
                dbUrl,
                dbUser,
                dbPassword,
                redisUri,
                Path.of(get(env, "UQP_SESSION_KEY_FILE", "/etc/uqp/session/session-key")),
                tokenCrypto == null ? null : Path.of(tokenCrypto),
                trimSlash(consoleUrl),
                Path.of(get(env, "UQP_CONSOLE_WORKSPACE_TOKEN_FILE", "/etc/uqp/internal-tokens/workspace")),
                trimSlash(gatewayUrl),
                parseCsv(get(env, "UQP_DEDICATED_GATEWAY_ALLOWED_HOSTS", ".uqp.svc.cluster.local,uqp-gateway")),
                ssoUrl,
                get(env, "UQP_SSO_AUDIENCE", "uqp-gateway"),
                Math.max(100, Integer.parseInt(get(env, "UQP_PREVIEW_MAX_ROWS", "2000"))),
                Math.max(30, Integer.parseInt(get(env, "UQP_EXEC_IDLE_TIMEOUT_SEC", "300"))),
                spillDir,
                trimSlash(get(env, "UQP_GATEWAY_PUBLIC_URL", gatewayUrl)),
                trimSlash(get(env, "UQP_CONSOLE_PUBLIC_URL", "")),
                Boolean.parseBoolean(get(env, "UQP_CONSOLE_PROXY_ENABLED", "false")),
                get(env, "POD_NAME", "ws-local"),
                sparkConnect,
                airflow,
                jupyter,
                trimSlash(get(env, "UQP_AUTHZ_URL", "")),
                oidc,
                security,
                spill,
                queryOps,
                governance);
    }

    @Override
    public String toString()
    {
        return "WorkspaceConfig[pod=" + podName + ", port=" + port + ", dbUrl=" + dbUrl + ", dbUser=" + dbUser
                + ", consoleUrl=" + consoleUrl + ", gatewayAnalyticUrl=" + gatewayAnalyticUrl
                + ", sparkConnect=" + sparkConnect.enabled() + ", airflow=" + airflow.enabled()
                + ", jupyter=" + jupyter.enabled() + ", oidc=" + oidc.enabled() + ", spillMode=" + spill.mode()
                + ", ddlApproval=" + governance.requireDdlApproval() + ", etlApproval=" + governance.requireEtlApproval()
                + ", exportFreeRows=" + governance.exportFreeRowLimit() + "]";
    }

    private static Set<String> parseCsv(String raw)
    {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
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

    private static String trimSlash(String url)
    {
        return url == null ? "" : url.replaceAll("/+$", "");
    }
}
