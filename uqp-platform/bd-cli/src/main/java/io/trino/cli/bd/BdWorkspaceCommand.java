package io.trino.cli.bd;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.trino.cli.Trino.VersionProvider;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;
import picocli.CommandLine.Unmatched;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

@Command(name = "workspace", description = "查看工作台中可访问的查询（需要 BD_CLI_WORKSPACE_URL 和个人登录凭证）",
        subcommands = {BdWorkspaceCommand.ListQueries.class, BdWorkspaceCommand.Get.class},
        mixinStandardHelpOptions = true, versionProvider = VersionProvider.class)
final class BdWorkspaceCommand
{
    static final class Target
    {
        @Option(names = "--local", description = "仅使用本地书签，忽略工作台配置")
        boolean local;

        @Option(names = "--workspace", description = "仅使用工作台查询（配置 BD_CLI_WORKSPACE_URL 时为默认值）")
        boolean workspace;

        boolean remote(CommandSpec spec)
        {
            if (local && workspace) {
                throw new ParameterException(spec.commandLine(), "--local 与 --workspace 不能同时使用");
            }
            return workspace || (!local && BdEnv.get(BdEnv.WORKSPACE_URL).isPresent());
        }
    }

    private abstract static class Read
            implements Callable<Integer>
    {
        @Spec
        CommandSpec spec;

        @Option(names = "--agent", description = "输出单行 JSON")
        boolean agent;

        @Unmatched
        List<String> connectionOptions = new ArrayList<>();

        abstract ObjectNode read(BdWorkspaceClient client)
                throws IOException;

        @Override
        public Integer call()
                throws IOException
        {
            BdCli.requireOptionsAfterSubcommand(spec);
            try (BdWorkspaceClient client = new BdWorkspaceClient(connectionOptions)) {
                ObjectNode result = read(client);
                if (agent) {
                    System.out.println(result);
                }
                else {
                    BdHistoryCommand.printJson(result);
                }
            }
            return 0;
        }
    }

    @Command(name = "list", description = "列出可访问的工作台查询和链接，不包含 SQL",
            mixinStandardHelpOptions = true, versionProvider = VersionProvider.class)
    static final class ListQueries extends Read
    {
        @Override
        ObjectNode read(BdWorkspaceClient client)
                throws IOException
        {
            return client.list();
        }
    }

    @Command(name = "get", description = "按 ID 查看工作台查询的最新版本",
            mixinStandardHelpOptions = true, versionProvider = VersionProvider.class)
    static final class Get extends Read
    {
        @Parameters(index = "0", paramLabel = "<id>", description = "工作台查询 ID")
        String id;

        @Option(names = "--sql", description = "在 JSON 中包含当前 SQL 正文")
        boolean includeSql;

        @Override
        ObjectNode read(BdWorkspaceClient client)
                throws IOException
        {
            return client.get(id, includeSql);
        }
    }
}
