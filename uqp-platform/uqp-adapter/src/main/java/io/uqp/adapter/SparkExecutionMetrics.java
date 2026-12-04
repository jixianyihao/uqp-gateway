package io.uqp.adapter;

import org.apache.spark.connect.proto.ExecutePlanResponse;
import org.apache.spark.connect.proto.ExecutePlanResponse.Metrics.MetricObject;
import org.apache.spark.connect.proto.ExecutePlanResponse.Metrics.MetricValue;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Each Connect response is a snapshot. Adding snapshots would count earlier work again. */
final class SparkExecutionMetrics
{
    private Long scanRows;
    private Long scanFileBytes;
    private Long observedStageInputBytes;

    void observe(ExecutePlanResponse response)
    {
        if (response.hasMetrics()) {
            readPlan(response.getMetrics());
        }
        if (response.hasExecutionProgress()) {
            Map<Long, Long> finished = new HashMap<>();
            for (var stage : response.getExecutionProgress().getStagesList()) {
                if (stage.getDone() && stage.getInputBytesRead() >= 0) {
                    finished.merge(stage.getStageId(), stage.getInputBytesRead(), Math::max);
                }
            }
            if (!finished.isEmpty()) {
                Long bytes = 0L;
                for (long value : finished.values()) {
                    bytes = sum(bytes, value);
                }
                observedStageInputBytes = bytes;
            }
        }
    }

    private void readPlan(ExecutePlanResponse.Metrics metrics)
    {
        Set<Long> seenScans = new HashSet<>();
        Long rows = 0L;
        Long bytes = 0L;
        for (MetricObject node : metrics.getMetricsList()) {
            Map<String, MetricValue> values = node.getExecutionMetricsMap();
            String name = node.getName();
            // V1 file scans carry numFiles; e.g. "Scan OneRowRelation" also emits rows but reads no table.
            boolean fileScan = name.startsWith("Scan ") && values.containsKey("numFiles");
            boolean batchScan = name.equals("BatchScan") || name.startsWith("BatchScan ");
            if ((!fileScan && !batchScan) || !seenScans.add(node.getPlanId())) {
                continue;
            }
            rows = sum(rows, counter(values.get("numOutputRows"), "sum"));
            Long fileBytes = fileScan ? counter(values.get("filesSize"), "size")
                    : counter(values.get("totalDataFileSize"), "v2Custom_org.apache.iceberg.spark.source.metrics.TotalDataFileSize");
            bytes = sum(bytes, fileBytes);
        }
        // A metric is known only if all identified scan nodes supplied it. No scan metrics means unknown.
        scanRows = seenScans.isEmpty() ? null : rows;
        scanFileBytes = seenScans.isEmpty() ? null : bytes;
    }

    private static Long counter(MetricValue metric, String type)
    {
        return metric != null && metric.getMetricType().equals(type) && metric.getValue() >= 0 ? metric.getValue() : null;
    }

    private static Long sum(Long total, Long value)
    {
        return total == null || value == null || value > Long.MAX_VALUE - total ? null : total + value;
    }

    QueryEngineDriver.SparkScanMetrics result()
    {
        return new QueryEngineDriver.SparkScanMetrics(scanRows, scanFileBytes, observedStageInputBytes);
    }
}
