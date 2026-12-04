package io.uqp.adapter;

import org.apache.spark.connect.proto.ExecutePlanResponse;
import org.apache.spark.connect.proto.ExecutePlanResponse.ExecutionProgress;
import org.apache.spark.connect.proto.ExecutePlanResponse.Metrics;
import org.apache.spark.connect.proto.ExecutePlanResponse.Metrics.MetricObject;
import org.apache.spark.connect.proto.ExecutePlanResponse.Metrics.MetricValue;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SparkExecutionMetricsTest
{
    private static MetricValue value(String type, long value)
    {
        return MetricValue.newBuilder().setMetricType(type).setValue(value).build();
    }

    private static MetricObject.Builder scan(long id, long rows, long bytes)
    {
        return MetricObject.newBuilder().setName("Scan parquet").setPlanId(id)
                .putExecutionMetrics("numFiles", value("sum", 2))
                .putExecutionMetrics("numOutputRows", value("sum", rows))
                .putExecutionMetrics("filesSize", value("size", bytes));
    }

    @Test
    void snapshotsAndRepeatedPlanIdsAreNeverAddedTwice()
    {
        var a = scan(5, 8, 100);
        var b = scan(6, 0, 0);
        var unrelated = MetricObject.newBuilder().setPlanId(7).setName("Filter").putExecutionMetrics("numOutputRows", value("sum", 200));
        var plan = ExecutePlanResponse.newBuilder().setMetrics(Metrics.newBuilder()
                .addMetrics(a).addMetrics(a).addMetrics(b).addMetrics(unrelated)).build();
        var metrics = new SparkExecutionMetrics();
        metrics.observe(plan);
        metrics.observe(plan);
        var stage = ExecutionProgress.StageInfo.newBuilder().setStageId(3).setDone(true).setInputBytesRead(200);
        var active = ExecutionProgress.StageInfo.newBuilder().setStageId(4).setInputBytesRead(10000);
        var progress = ExecutePlanResponse.newBuilder().setExecutionProgress(ExecutionProgress.newBuilder()
                .addStages(stage).addStages(stage).addStages(active)).build();
        metrics.observe(progress);
        metrics.observe(progress);
        assertEquals(new QueryEngineDriver.SparkScanMetrics(8L, 100L, 200L), metrics.result());
    }

    @Test
    void preservesUnknownOnNonFileScansIncompleteMetricsAndOverflow()
    {
        var metrics = new SparkExecutionMetrics();
        var local = MetricObject.newBuilder().setName("Scan OneRowRelation").putExecutionMetrics("numOutputRows", value("sum", 1));
        metrics.observe(ExecutePlanResponse.newBuilder().setMetrics(Metrics.newBuilder().addMetrics(local)).build());
        assertEquals(new QueryEngineDriver.SparkScanMetrics(null, null, null), metrics.result());
        var v2 = MetricObject.newBuilder().setPlanId(2).setName("BatchScan iceberg").putExecutionMetrics("numOutputRows", value("sum", 0));
        metrics.observe(ExecutePlanResponse.newBuilder().setMetrics(Metrics.newBuilder().addMetrics(scan(1, 2, 5)).addMetrics(v2)).build());
        assertEquals(new QueryEngineDriver.SparkScanMetrics(2L, null, null), metrics.result());
        v2.putExecutionMetrics("totalDataFileSize", value("v2Custom_org.apache.iceberg.spark.source.metrics.TotalDataFileSize", 949));
        metrics.observe(ExecutePlanResponse.newBuilder().setMetrics(Metrics.newBuilder().addMetrics(v2)).build());
        assertEquals(new QueryEngineDriver.SparkScanMetrics(0L, 949L, null), metrics.result());
        metrics.observe(ExecutePlanResponse.newBuilder().setMetrics(Metrics.newBuilder()
                .addMetrics(scan(1, 10, Long.MAX_VALUE)).addMetrics(scan(2, 15, 10))).build());
        assertNull(metrics.result().scanFileBytes());
        assertEquals(25L, metrics.result().scanOutputRows());
    }
}
