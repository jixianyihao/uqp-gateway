package io.trino.cli.bd;

import picocli.CommandLine.Option;

import java.util.Optional;

/** The options bd-cli adds to trino-cli (LLD 10.1); a picocli mixin of ClientOptions. */
public class BdOptions
{
    @Option(names = "--cid", paramLabel = "<cid>", description = "数据源编号（如 48），自动换成它的 catalog；不能和 --catalog 同时用")
    public Optional<String> cid = Optional.empty();

    @Option(names = "--read-only", description = "只读：网关拒绝一切写语句")
    public boolean readOnly;

    @Option(names = "--agent", description = "Agent 模式：只读、JSON 输出、无进度条；默认最多 200 行、单元格 500 字符、共 64KB，"
            + "截断时完整结果写入 ~/.bd-cli/tmp/<queryId>.jsonl；每条查询的最后一行输出 JSON 摘要")
    public boolean agent;

    @Option(names = "--max-rows", paramLabel = "<n>", description = "最多输出多少行，0 表示不限（--agent 默认 200）")
    public Optional<Long> maxRows = Optional.empty();

    @Option(names = "--max-cell-chars", paramLabel = "<n>", description = "单元格最多输出多少字符，超出的以 ...[truncated] 结尾，0 表示不限（--agent 默认 500）")
    public Optional<Integer> maxCellChars = Optional.empty();

    @Option(names = "--max-output-bytes", paramLabel = "<n>", description = "标准输出最多多少字节，0 表示不限（--agent 默认 65536）")
    public Optional<Long> maxOutputBytes = Optional.empty();

    @Option(names = "--output-file", paramLabel = "<file>", description = "将完整结果另存为所选格式。一次运行内多个结果集按顺序写入同一文件，输出达到上限时继续读完")
    public Optional<String> outputFile = Optional.empty();

    @Option(names = "--session-id", paramLabel = "<id>", description = "会话标识：作为 X-Trino-Client-Info 发给网关，并记入本地历史")
    public Optional<String> sessionId = Optional.empty();
}
