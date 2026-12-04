package io.trino.cli.bd;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

import static java.util.Objects.requireNonNull;

/** What one bd-cli run applies to every query: output limits, full-result target and history labels. */
final class BdSettings
{
    static final long AGENT_MAX_ROWS = 200;
    static final int AGENT_MAX_CELL_CHARS = 500;
    static final long AGENT_MAX_OUTPUT_BYTES = 64 * 1024;

    /** No limits, no history: queries started outside a bd-cli run (tests of upstream code). */
    static final BdSettings DISABLED = new BdSettings(false, 0, 0, 0, Optional.empty(), Optional.empty(), false, false);

    private final boolean agent;
    private final long maxRows;
    private final int maxCellChars;
    private final long maxOutputBytes;
    private final Optional<Path> outputFile;
    private boolean outputStarted;
    private final Optional<String> sessionId;
    private final boolean debug;
    private final boolean history;

    BdSettings(boolean agent, long maxRows, int maxCellChars, long maxOutputBytes, Optional<Path> outputFile, Optional<String> sessionId, boolean debug, boolean history)
    {
        this.agent = agent;
        this.maxRows = maxRows;
        this.maxCellChars = maxCellChars;
        this.maxOutputBytes = maxOutputBytes;
        this.outputFile = requireNonNull(outputFile, "outputFile is null");
        this.sessionId = requireNonNull(sessionId, "sessionId is null");
        this.debug = debug;
        this.history = history;
    }

    static BdSettings of(BdOptions options, boolean debug)
    {
        long maxRows = options.maxRows.orElse(options.agent ? AGENT_MAX_ROWS : 0L);
        int maxCellChars = options.maxCellChars.orElse(options.agent ? AGENT_MAX_CELL_CHARS : 0);
        long maxOutputBytes = options.maxOutputBytes.orElse(options.agent ? AGENT_MAX_OUTPUT_BYTES : 0L);
        if (maxRows < 0 || maxCellChars < 0 || maxOutputBytes < 0) {
            throw new IllegalArgumentException("--max-rows、--max-cell-chars、--max-output-bytes 需要非负整数（0 表示不限）");
        }
        return new BdSettings(options.agent, maxRows, maxCellChars, maxOutputBytes,
                options.outputFile.map(Path::of), options.sessionId, debug, true);
    }

    boolean agent()
    {
        return agent;
    }

    long maxRows()
    {
        return maxRows;
    }

    int maxCellChars()
    {
        return maxCellChars;
    }

    long maxOutputBytes()
    {
        return maxOutputBytes;
    }

    boolean limited()
    {
        return maxRows > 0 || maxCellChars > 0 || maxOutputBytes > 0;
    }

    Optional<Path> outputFile()
    {
        return outputFile;
    }

    /** Replace pre-existing output once per invocation, then append each additional result set. */
    synchronized BufferedWriter openOutputFile()
            throws IOException
    {
        BufferedWriter writer = BdFiles.newWriter(outputFile.orElseThrow(), outputStarted);
        outputStarted = true;
        return writer;
    }

    Optional<String> sessionId()
    {
        return sessionId;
    }

    boolean debug()
    {
        return debug;
    }

    boolean history()
    {
        return history;
    }
}
