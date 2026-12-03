package io.trino.cli.bd;

import io.trino.cli.Console;
import io.trino.cli.Trino;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Runs bd-cli in-process exactly as main() does, with a given environment, capturing stdout and stderr. */
final class CliRun
{
    final int code;
    final String stdout;
    final String stderr;

    private CliRun(int code, String stdout, String stderr)
    {
        this.code = code;
        this.stdout = stdout;
        this.stderr = stderr;
    }

    static synchronized CliRun run(Map<String, String> environment, String... args)
    {
        BdEnv.override(environment);
        BdCli.reset();
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        int code;
        try {
            code = Trino.createCommandLine(new Console()).execute(args);
        }
        finally {
            System.out.flush();
            System.err.flush();
            System.setOut(originalOut);
            System.setErr(originalErr);
            BdEnv.override(null);
        }
        return new CliRun(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    /** Non-empty stdout lines. */
    List<String> lines()
    {
        return Arrays.stream(stdout.split("\\R")).filter(line -> !line.isBlank()).collect(Collectors.toList());
    }

    @Override
    public String toString()
    {
        return "exit " + code + "\n--- stdout\n" + stdout + "--- stderr\n" + stderr;
    }
}
