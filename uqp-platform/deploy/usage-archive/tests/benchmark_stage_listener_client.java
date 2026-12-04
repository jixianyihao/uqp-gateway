import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.spark.connect.proto.ExecutePlanRequest;
import org.apache.spark.connect.proto.Plan;
import org.apache.spark.connect.proto.Relation;
import org.apache.spark.connect.proto.ReleaseSessionRequest;
import org.apache.spark.connect.proto.SQL;
import org.apache.spark.connect.proto.SparkConnectServiceGrpc;
import org.apache.spark.connect.proto.UserContext;
import org.sparkproject.connect.grpc.ManagedChannelBuilder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Remote client in its own container. The harness shares the Driver PID namespace to read PID 1. */
class StageBenchmarkClient {
    private static final UserContext USER =
            UserContext.newBuilder().setUserId("bench-account").setUserName("bench-account").build();
    private static final String SQL_TEXT =
            "SELECT pmod(id, 16) AS bucket, sum(pmod(xxhash64(id), 1009)) AS total " +
            "FROM range(0, 250000, 1, 4) GROUP BY pmod(id, 16)";

    private static long cpuTicks() throws Exception {
        String stat = Files.readString(Path.of("/proc/1/stat"));
        String[] values = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
        return Long.parseLong(values[11]) + Long.parseLong(values[12]); // utime + stime, excluding children
    }

    private static double execute(SparkConnectServiceGrpc.SparkConnectServiceBlockingStub remote, String queryId) {
        String session = UUID.randomUUID().toString();
        var request = ExecutePlanRequest.newBuilder().setSessionId(session).setUserContext(USER)
                .setClientType("uqp-stage-benchmark").setOperationId(UUID.randomUUID().toString())
                .addTags("uqp-" + queryId)
                .setPlan(Plan.newBuilder().setRoot(Relation.newBuilder().setSql(SQL.newBuilder().setQuery(SQL_TEXT))))
                .build();
        long start = System.nanoTime();
        var responses = remote.withDeadlineAfter(90, TimeUnit.SECONDS).executePlan(request);
        long rows = 0;
        while (responses.hasNext()) {
            var response = responses.next();
            if (response.hasArrowBatch()) {
                rows += response.getArrowBatch().getRowCount();
            }
        }
        long finished = System.nanoTime();
        remote.withDeadlineAfter(15, TimeUnit.SECONDS).releaseSession(
                ReleaseSessionRequest.newBuilder().setSessionId(session).setUserContext(USER).build());
        if (rows != 16) {
            throw new IllegalStateException("Unexpected result row count: " + rows);
        }
        return (finished - start) / 1e6;
    }

    public static void main(String[] args) throws Exception {
        String driverCommand = Files.readString(Path.of("/proc/1/cmdline")).replace('\0', ' ');
        if (!driverCommand.contains("org.apache.spark.deploy.SparkSubmit") ||
                !driverCommand.contains("org.apache.spark.sql.connect.service.SparkConnectServer")) {
            throw new IllegalStateException("PID 1 must be the Spark Connect Driver JVM");
        }
        int block = Integer.parseInt(args[0]), warmup = Integer.parseInt(args[1]), count = Integer.parseInt(args[2]);
        long ticksPerSec = Long.parseLong(args[3]);
        var channel = ManagedChannelBuilder.forAddress("driver", 15002).usePlaintext().build();
        try {
            var remote = SparkConnectServiceGrpc.newBlockingStub(channel);
            var warmupMs = new ArrayList<Double>();
            var samples = new ArrayList<Double>();
            var ids = new ArrayList<String>();
            for (int i = 0; i < warmup; i++) {
                warmupMs.add(execute(remote, id(block, i)));
            }
            long startTicks = cpuTicks(), startNs = System.nanoTime();
            for (int i = 0; i < count; i++) {
                String queryId = id(block, warmup + i);
                samples.add(execute(remote, queryId));
                ids.add(queryId);
            }
            long elapsed = System.nanoTime() - startNs, usedTicks = cpuTicks() - startTicks;
            var result = new LinkedHashMap<String, Object>();
            result.put("sql", SQL_TEXT);
            result.put("resultRowsPerQuery", 16);
            result.put("driverTicksPerSecond", ticksPerSec);
            result.put("driverUserPlusSystemTicks", usedTicks);
            result.put("windowSeconds", elapsed / 1e9);
            result.put("warmupMs", warmupMs);
            result.put("queryMs", samples);
            result.put("queryIds", ids);
            System.out.println("BENCHMARK_RESULT=" + new ObjectMapper().writeValueAsString(result));
        }
        finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static String id(int block, int index) {
        return String.format(Locale.ROOT, "20261204_0000%02d_%05d_bench", block, index);
    }
}
