package io.trino.cli.bd;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.trino.cli.ClientOptions;
import io.trino.cli.ClientOptions.ExtraHeader;
import io.trino.cli.ClientOptions.OutputFormat;
import io.trino.cli.Console;
import io.trino.cli.QueryRunner;
import io.trino.cli.Theme;
import io.trino.cli.Trino;
import io.trino.client.ClientSession;
import io.trino.client.StatementClient;
import io.trino.client.uri.TrinoUri;
import picocli.CommandLine;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.ParameterException;

import javax.net.ssl.SSLException;

import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The hooks the five instrumented trino-cli files call. Everything bd-cli adds lives in this package;
 * upstream files only call into it.
 */
public final class BdCli
{
    static final String READ_ONLY_HEADER = "X-Uqp-Read-Only";
    static final String AGENT_SOURCE = "bd-cli-agent";
    static final int MAX_GUARDED_BUFFER = 1000;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern STATUS_CODE = Pattern.compile("statusCode=(\\d{3})");
    private static final Pattern RESPONSE_BODY = Pattern.compile("\\[Error: (.*)]\\s*$", Pattern.DOTALL);
    private static final Pattern RETRIED_STATUS = Pattern.compile("but got (\\d{3})\\s*(?:Response body was: (.*))?", Pattern.DOTALL);
    private static final Pattern HTTP_STATUS = Pattern.compile("returned HTTP (\\d{3})");
    private static final Pattern URL_AUTHORITY = Pattern.compile("(?i)\\b(https?|trino)://[^/\\s\"'\\]]+");
    private static final Pattern CLUSTER_HOST = Pattern.compile("(?i)\\b[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*\\.svc(\\.cluster\\.local)?(:\\d+)?\\b");
    private static final Pattern IPV4 = Pattern.compile("(?<![\\w.])(\\d{1,3}\\.){3}\\d{1,3}(:\\d+)?(?![\\w.])");
    private static final String HIDDEN_ADDRESS = "<内部地址>";

    private static volatile Context context;

    private static final class Context
    {
        private final BdSettings settings;
        private volatile TrinoUri uri;
        private volatile QueryRunner runner;

        Context(BdSettings settings)
        {
            this.settings = settings;
        }
    }

    private BdCli() {}

    // ---- Trino.java -------------------------------------------------------------------------------

    /** LLD 10.1: $BD_CLI_CONFIG, then $BD_CLI_HOME/config (default ~/.bd-cli/config), then ~/.trino_config; the first existing file wins. */
    public static Stream<Optional<String>> configSearchPaths()
    {
        String userHome = System.getProperty("user.home");
        return Stream.of(
                BdEnv.get(BdEnv.CONFIG),
                Optional.of(BdEnv.home().resolve("config").toString()),
                Optional.ofNullable(userHome).filter(home -> !home.isBlank()).map(home -> Path.of(home, ".trino_config").toString()));
    }

    /** Warns on stderr if a config file with credentials is readable/writable by group or others on POSIX. */
    public static void warnIfConfigReadableByOthers(File file)
    {
        if (file != null) {
            BdFiles.warnIfReadableByOthers(file.toPath());
        }
    }

    /**
     * catalogs, history (top, export, import), save, run, rerun. Registered after the config file defaults are
     * attached, so a query setting in the config file (for example output-format) never leaks into them.
     */
    public static void registerSubcommands(CommandLine root)
    {
        add(root, "catalogs", new BdHistoryCommand.Catalogs());
        add(root, "history", new BdHistoryCommand());
        add(root, "save", new BdHistoryCommand.Save());
        add(root, "run", new BdHistoryCommand.Run());
        add(root, "rerun", new BdHistoryCommand.Rerun());
        add(root, "workspace", new BdWorkspaceCommand());
    }

    private static void add(CommandLine root, String name, Object command)
    {
        CommandLine subcommand = new CommandLine(command)
                .setCaseInsensitiveEnumValuesAllowed(true)
                .setExecutionExceptionHandler(root.getExecutionExceptionHandler());
        root.addSubcommand(name, subcommand);
    }

    /** The message shown for an error: the gateway's own reason, internal host names hidden, plus a hint. */
    public static String describe(Throwable throwable, boolean debug)
    {
        String message = throwable.getMessage() == null ? throwable.getClass().getSimpleName() : throwable.getMessage();
        if (debug) {
            return message;
        }
        Optional<String> gateway = gatewayMessage(throwable);
        // the gateway's own reason may name the caller's IP (source checks): only transport errors lose their IPs
        String text = gateway.isPresent() ? redactHosts(gateway.get()) : redactAddresses(message);
        return hint(throwable).map(value -> text + "\n" + value).orElse(text);
    }

    // ---- ClientOptions / Console.run ---------------------------------------------------------------

    /**
     * Applies bd-cli's settings to the parsed options before the Trino URI is built: --cid becomes the session
     * catalog, --read-only / --agent add the read-only header (it only ever tightens), --agent forces JSON
     * output without progress, color, suggestions or pager unless given explicitly, and --session-id becomes
     * the client info. Also fills the server and token from the environment and installs the built-in CA.
     */
    public static void prepare(ClientOptions options, CommandLine.ParseResult parseResult)
    {
        BdOptions bd = options.bd;
        if (bd.cid.isPresent() && parseResult.hasMatchedOption("--catalog")) {
            throw new IllegalArgumentException("--cid 与 --catalog 不能同时使用");
        }
        BdSettings settings = BdSettings.of(bd, options.debug);
        connectionDefaults(options);
        if (bd.agent) {
            if (!parseResult.hasMatchedOption("--output-format")) {
                options.outputFormat = OutputFormat.JSON;
            }
            if (!parseResult.hasMatchedOption("--output-format-interactive")) {
                options.outputFormatInteractive = OutputFormat.JSON;
            }
            if (!parseResult.hasMatchedOption("--progress")) {
                options.progress = Optional.of(false);
            }
            if (!parseResult.hasMatchedOption("--theme")) {
                options.theme = Theme.NONE;
            }
            if (!parseResult.hasMatchedOption("--pager")) {
                options.pager = Optional.of("");
            }
            if (!parseResult.hasMatchedOption("--source")) {
                options.source = Optional.of(AGENT_SOURCE);
            }
            options.disableAutoSuggestion = true;
        }
        if (settings.limited() && !parseResult.hasMatchedOption("--max-buffered-rows")) {
            // the printer sees rows only per buffer (default 10,000 rows or 3 s): keep it small so a cap cancels promptly
            int buffer = settings.maxRows() > 0 ? (int) Math.min(settings.maxRows() + 1, MAX_GUARDED_BUFFER) : MAX_GUARDED_BUFFER;
            options.maxBufferedRows = Math.min(options.maxBufferedRows, buffer);
        }
        if (bd.readOnly || bd.agent) {
            options.extraHeaders.removeIf(header -> READ_ONLY_HEADER.equalsIgnoreCase(header.getHeader()));
            options.extraHeaders.add(new ExtraHeader(READ_ONLY_HEADER, "true"));
        }
        if (bd.sessionId.isPresent() && isEmpty(options.clientInfo)) {
            options.clientInfo = bd.sessionId;
        }
        if (bd.cid.isPresent()) {
            options.catalog = Optional.of(BdCatalogClient.catalogFor(bd.cid.get(), options::getTrinoUri));
        }
        context = new Context(settings);
    }

    /** Server and token from the environment when neither the command line nor the config file set them; built-in CA. */
    static void connectionDefaults(ClientOptions options)
    {
        applyServerDefault(options);
        if (isEmpty(options.accessToken)) {
            BdEnv.get(BdEnv.TOKEN).ifPresent(token -> options.accessToken = Optional.of(token));
        }
        if (!options.insecure && isEmpty(options.truststorePath) && !options.useSystemTruststore) {
            BdTlsSupport.install();
        }
    }

    private static void applyServerDefault(ClientOptions options)
    {
        if (isEmpty(options.server) && isEmpty(options.url)) {
            BdEnv.get(BdEnv.SERVER).ifPresent(server -> options.server = Optional.of(server));
        }
    }

    /** Offline bookmark metadata uses this command's configured gateway without prompting for credentials. */
    static URI configuredCatalogServer()
    {
        try {
            ClientOptions options = clientOptions(List.of());
            applyServerDefault(options);
            options.password = false;
            return options.getTrinoUri().getHttpUri();
        }
        catch (RuntimeException unavailable) {
            return null;
        }
    }

    /** Console.run: the session every statement starts from. */
    public static void attach(TrinoUri uri, QueryRunner runner)
    {
        Context current = context;
        if (current != null) {
            current.uri = uri;
            current.runner = runner;
        }
    }

    // ---- Query / Console.process ---------------------------------------------------------------------

    /** Query's constructor: the guard of this statement, labelled with the session it runs in. */
    public static BdAgentGuard newGuard(StatementClient client)
    {
        Context current = context;
        if (current == null || current.runner == null) {
            return new BdAgentGuard(BdSettings.DISABLED, client, client.getQuery(), null, Optional.empty(), Optional.empty());
        }
        ClientSession session = current.runner.getSession();
        return new BdAgentGuard(current.settings, client, client.getQuery(), session.getServer(), session.getCatalog(), session.getSchema());
    }

    /** Console.process: a statement threw; the guard is null when the submission itself failed. */
    public static void failed(BdAgentGuard guard, String sql, RuntimeException exception)
    {
        BdAgentGuard target = guard;
        if (target == null) {
            Context current = context;
            if (current == null || current.runner == null) {
                return;
            }
            ClientSession session = current.runner.getSession();
            target = new BdAgentGuard(current.settings, null, sql, session.getServer(), session.getCatalog(), session.getSchema());
        }
        target.failed(exception);
    }

    // ---- TableNameCompleter ----------------------------------------------------------------------------

    /** No Trino metadata probes (SHOW FUNCTIONS, information_schema) while the session is on another engine. */
    public static boolean skipCompletion(ClientSession session)
    {
        Optional<String> catalog = session.getCatalog();
        if (catalog.isEmpty()) {
            return false;
        }
        if (catalog.get().matches("[cC]\\d+")) {
            return true;
        }
        return BdCatalogClient.cidOf(session.getServer(), catalog)
                .flatMap(cid -> BdCatalogClient.engineOf(session.getServer(), cid))
                .map(engine -> !"TRINO".equalsIgnoreCase(engine))
                .orElse(false);
    }

    // ---- shared by the bd package ----------------------------------------------------------------------

    static Optional<QueryRunner> runner()
    {
        Context current = context;
        return current == null ? Optional.empty() : Optional.ofNullable(current.runner);
    }

    static Optional<TrinoUri> uri()
    {
        Context current = context;
        return current == null ? Optional.empty() : Optional.ofNullable(current.uri);
    }

    static boolean debug()
    {
        Context current = context;
        return current != null && current.settings.debug();
    }

    /** Best effort: a history problem only warns and never fails or delays a query. */
    static void recordHistory(BdHistoryStore.Entry entry)
    {
        try (BdHistoryStore store = BdHistoryStore.open(BdEnv.historyDatabase())) {
            store.record(entry);
        }
        catch (Exception | LinkageError e) {
            System.err.println("警告：本地查询历史没有保存（" + e.getMessage() + "）");
        }
    }

    /**
     * Subcommands take their options after their own name: "bd-cli run daily --agent", not "bd-cli --agent run daily",
     * and "bd-cli history top --cid 30", not "bd-cli history --cid 30 top" (an option before the name would be ignored).
     */
    static void requireOptionsAfterSubcommand(CommandSpec spec)
    {
        for (CommandSpec parent = spec.parent(); parent != null; parent = parent.parent()) {
            CommandLine.ParseResult parsed = parent.commandLine().getParseResult();
            if (parsed != null && (!parsed.matchedOptions().isEmpty() || !parsed.matchedPositionals().isEmpty())) {
                throw new ParameterException(spec.commandLine(), "选项要写在子命令后面，例如 " + spec.qualifiedName(" ") + " ... --agent");
            }
        }
    }

    /** Parses query and connection options exactly like the main command (config file defaults included). */
    static ClientOptions clientOptions(List<String> args)
    {
        Console console = new Console();
        Trino.createCommandLine(console).parseArgs(args.toArray(new String[0]));
        return console.clientOptions;
    }

    /** Fail fast before contacting Workspace when the caller attempts to override a saved query's target. */
    static void rejectWorkspaceTargetOverrides(CommandSpec spec, List<String> clientArgs)
    {
        Console console = new Console();
        CommandLine command = Trino.createCommandLine(console);
        CommandLine.ParseResult parsed = command.parseArgs(clientArgs.toArray(new String[0]));
        ClientOptions options = console.clientOptions;
        boolean targetHeader = options.extraHeaders.stream().map(ExtraHeader::getHeader).anyMatch(header ->
                "X-Uqp-Data-Source".equalsIgnoreCase(header) || "X-Trino-Catalog".equalsIgnoreCase(header)
                        || "X-Trino-Schema".equalsIgnoreCase(header));
        if (parsed.hasMatchedOption("--cid") || parsed.hasMatchedOption("--catalog")
                || parsed.hasMatchedOption("--schema") || targetHeader) {
            throw new ParameterException(spec.commandLine(), "工作台查询不能覆盖已保存的 cid、catalog 或 schema");
        }
    }

    /** run / rerun: runs one statement through the normal query path, on its datasource and schema unless overridden. */
    static int runStatement(String sql, String cid, String catalog, String schema, List<String> clientArgs, boolean dryRun)
    {
        return runStatement(sql, cid, catalog, schema, clientArgs, dryRun, false);
    }

    static int runStatement(String sql, String cid, String catalog, String schema, List<String> clientArgs, boolean dryRun, boolean workspace)
    {
        Console console = new Console();
        CommandLine command = Trino.createCommandLine(console);
        CommandLine.IExecutionStrategy execute = command.getExecutionStrategy();
        command.setExecutionStrategy(parsed -> {
            ClientOptions options = console.clientOptions;
            boolean explicitCid = parsed.hasMatchedOption("--cid");
            boolean explicitCatalog = parsed.hasMatchedOption("--catalog");
            if (workspace) {
                boolean targetHeader = options.extraHeaders.stream().map(ExtraHeader::getHeader).anyMatch(header ->
                        "X-Uqp-Data-Source".equalsIgnoreCase(header) || "X-Trino-Catalog".equalsIgnoreCase(header)
                                || "X-Trino-Schema".equalsIgnoreCase(header));
                if (explicitCid || explicitCatalog || parsed.hasMatchedOption("--schema") || targetHeader) {
                    throw new ParameterException(command, "工作台查询不能覆盖已保存的 cid、catalog 或 schema");
                }
                // Send both so that moving a catalog to a different datasource cannot silently change the target.
                options.extraHeaders.add(new ExtraHeader("X-Uqp-Data-Source", cid));
                options.bd.readOnly = true;
            }
            // Repeating the old CID still leaves its original catalog unknown.
            boolean sameLegacyCid = catalog == null && explicitCid
                    && options.bd.cid.map(BdHistoryStore::normalizeCid).orElse("").equals(BdHistoryStore.normalizeCid(cid));
            if (!explicitCatalog && (!explicitCid || sameLegacyCid) && (catalog != null || !cid.isEmpty())) {
                options.bd.cid = Optional.empty();
                String resolved = BdCatalogClient.replayCatalog(cid, catalog, () -> {
                    connectionDefaults(options);
                    return options.getTrinoUri();
                });
                options.catalog = Optional.of(resolved).filter(name -> !name.isEmpty());
            }
            if (explicitCatalog && !explicitCid) {
                options.bd.cid = Optional.empty();
            }
            if (!parsed.hasMatchedOption("--schema") && (schema != null || catalog != null)) {
                options.schema = Optional.ofNullable(schema);
            }
            if (dryRun) {
                BdHistoryCommand.printTarget(explicitCatalog ? "" : options.bd.cid.orElse(cid), options.catalog.orElse(null),
                        options.schema.orElse(null), sql);
                return 0;
            }
            return execute.execute(parsed);
        });
        List<String> args = new ArrayList<>(clientArgs);
        args.add("--execute=" + sql);
        return command.execute(args.toArray(new String[0]));
    }

    /** "认证失败（HTTP 401 TOKEN_INVALID）：..." from a gateway JSON error ({"code": ..., "message": ...}) or plain text. */
    static String gatewayRejection(int status, String body)
    {
        String code = null;
        String message = body == null ? "" : body.strip();
        try {
            JsonNode json = MAPPER.readTree(message);
            if (json != null && json.isObject()) {
                code = text(json, "code").or(() -> text(json, "errorCode")).orElse(null);
                message = text(json, "message").orElse(message);
            }
        }
        catch (IOException | RuntimeException notJson) {
            // plain-text reason
        }
        if (message.length() > 1000) {
            message = message.substring(0, 1000) + "…";
        }
        String what = status == 401 ? "认证失败" : (status >= 500 ? "网关暂时不可用" : "网关拒绝了请求");
        return what + "（HTTP " + status + (code == null ? "" : " " + code) + "）" + (message.isEmpty() ? "" : "：" + message);
    }

    private static Optional<String> text(JsonNode json, String field)
    {
        JsonNode value = json.get(field);
        return value == null || value.isNull() ? Optional.empty() : Optional.of(value.asText());
    }

    /** The gateway's reason behind trino-client's "returned an invalid response" and retry messages. */
    private static Optional<String> gatewayMessage(Throwable throwable)
    {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message == null) {
                continue;
            }
            if (message.startsWith("Authentication failed")) {
                String body = message.startsWith("Authentication failed: ") ? message.substring("Authentication failed: ".length()) : "";
                return Optional.of(gatewayRejection(401, body));
            }
            Matcher status = STATUS_CODE.matcher(message);
            if (status.find()) {
                Matcher body = RESPONSE_BODY.matcher(message);
                return Optional.of(gatewayRejection(Integer.parseInt(status.group(1)), body.find() ? body.group(1) : ""));
            }
            Matcher retried = RETRIED_STATUS.matcher(message);
            if (retried.find()) {
                return Optional.of(gatewayRejection(Integer.parseInt(retried.group(1)), retried.group(2) == null ? "" : retried.group(2)));
            }
            Matcher http = HTTP_STATUS.matcher(message);
            if (http.find()) {
                return Optional.of(gatewayRejection(Integer.parseInt(http.group(1)), ""));
            }
        }
        return Optional.empty();
    }

    /** Hides URLs, the gateway's host and cluster host names (LLD 10.1); --debug shows everything. */
    static String redactHosts(String message)
    {
        String text = URL_AUTHORITY.matcher(message).replaceAll("$1://" + HIDDEN_ADDRESS);
        Optional<String> host = uri().map(TrinoUri::getHttpUri).map(URI::getHost);
        if (host.isPresent() && !host.get().isBlank()) {
            text = text.replace(host.get(), HIDDEN_ADDRESS);
        }
        return CLUSTER_HOST.matcher(text).replaceAll(HIDDEN_ADDRESS);
    }

    /** Also hides IP addresses, as in "Failed to connect to host/10.96.0.7:8443". */
    static String redactAddresses(String message)
    {
        return IPV4.matcher(redactHosts(message)).replaceAll(HIDDEN_ADDRESS);
    }

    private static Optional<String> hint(Throwable throwable)
    {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause()) {
            if (cause instanceof SSLException || cause instanceof CertificateException) {
                return Optional.of("提示：无法与网关建立可信的 HTTPS 连接，请检查内部 CA 证书（jar 内置，或环境变量 "
                        + BdEnv.CA_FILE + " / " + BdTlsSupport.DEFAULT_CA_FILE + " 指向的文件）");
            }
            if (cause instanceof ConnectException || cause instanceof UnknownHostException || cause instanceof NoRouteToHostException) {
                return Optional.of("提示：连不上网关，请检查网关地址（配置文件里的 server=，或环境变量 " + BdEnv.SERVER + "）");
            }
            if (cause instanceof SocketTimeoutException) {
                return Optional.of("提示：网关响应超时，请稍后重试，或调大 --client-request-timeout");
            }
        }
        return Optional.empty();
    }

    /** Short code for the history: the gateway's code, HTTP_<status>, or the kind of failure. */
    static String errorCode(Throwable throwable)
    {
        Optional<String> message = gatewayMessage(throwable);
        if (message.isPresent()) {
            Matcher matcher = Pattern.compile("（HTTP (\\d{3})(?: ([A-Z0-9_]+))?）").matcher(message.get());
            if (matcher.find()) {
                return matcher.group(2) != null ? matcher.group(2) : "HTTP_" + matcher.group(1);
            }
        }
        for (Throwable cause = throwable; cause != null; cause = cause.getCause()) {
            if (cause instanceof SSLException || cause instanceof CertificateException) {
                return "TLS_ERROR";
            }
            if (cause instanceof ConnectException || cause instanceof UnknownHostException || cause instanceof NoRouteToHostException) {
                return "CONNECT_ERROR";
            }
        }
        return throwable.getClass().getSimpleName();
    }

    private static boolean isEmpty(Optional<?> value)
    {
        return value == null || value.isEmpty();
    }

    /** Tests only. */
    static void reset()
    {
        context = null;
    }
}
