package io.uqp.spark;

import org.apache.spark.SparkConf;
import org.apache.spark.scheduler.JobSucceeded$;
import org.apache.spark.scheduler.SparkListener;
import org.apache.spark.scheduler.SparkListenerApplicationEnd;
import org.apache.spark.scheduler.SparkListenerEvent;
import org.apache.spark.scheduler.SparkListenerJobEnd;
import org.apache.spark.scheduler.SparkListenerJobStart;
import org.apache.spark.scheduler.SparkListenerStageCompleted;
import org.apache.spark.scheduler.SparkListenerStageSubmitted;
import org.apache.spark.scheduler.StageInfo;
import org.apache.spark.sql.connect.service.SparkListenerConnectOperationCanceled;
import org.apache.spark.sql.connect.service.SparkListenerConnectOperationClosed;
import org.apache.spark.sql.connect.service.SparkListenerConnectOperationFailed;
import org.apache.spark.sql.connect.service.SparkListenerConnectOperationFinished;
import org.apache.spark.sql.connect.service.SparkListenerConnectOperationStarted;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Properties;

/** Optional Spark Connect Driver listener. No network or per-task processing on this event thread. */
public final class StageCpuListener extends SparkListener {
    private static final Logger LOG = LoggerFactory.getLogger(StageCpuListener.class);
    private final StageCpuPublisher publisher;
    private final StageCpuTracker tracker;

    public StageCpuListener(SparkConf conf) {
        publisher = new StageCpuPublisher(conf);
        tracker = new StageCpuTracker(publisher::offer, System::nanoTime);
    }

    @Override
    public void onOtherEvent(SparkListenerEvent event) {
        if (event instanceof SparkListenerConnectOperationStarted started) {
            String queryId = null;
            var sessionTags = started.sparkSessionTags();
            if (sessionTags == null) return;
            var tags = sessionTags.iterator();
            while (tags.hasNext()) {
                String tag = tags.next();
                if (tag != null && tag.startsWith("uqp-")) {
                    if (queryId != null || tag.length() <= 4 || tag.length() > 132) return;
                    queryId = tag.substring(4);
                }
            }
            String jobTag = started.jobTag();
            if (queryId != null && jobTag != null && !jobTag.isBlank()
                    && started.userId() != null && !started.userId().isBlank()) {
                tracker.start(jobTag, started.userId(), queryId);
            }
        } else if (event instanceof SparkListenerConnectOperationFinished finished) {
            String jobTag = finished.jobTag();
            if (jobTag != null && !jobTag.isBlank()) tracker.finished(jobTag);
        } else if (event instanceof SparkListenerConnectOperationCanceled cancelled) {
            String jobTag = cancelled.jobTag();
            if (jobTag != null && !jobTag.isBlank()) tracker.abandon(jobTag);
        } else if (event instanceof SparkListenerConnectOperationFailed failed) {
            String jobTag = failed.jobTag();
            if (jobTag != null && !jobTag.isBlank()) tracker.abandon(jobTag);
        } else if (event instanceof SparkListenerConnectOperationClosed closed) {
            String jobTag = closed.jobTag();
            if (jobTag != null && !jobTag.isBlank()) tracker.closed(jobTag);
        }
    }

    private static String operationTag(Properties props) {
        if (props == null) return null;
        String op = null;
        for (String tag : props.getProperty("spark.job.tags", "").split(",")) {
            if (tag.startsWith("SparkConnect_OperationTag_")) {
                if (op != null) return null;
                op = tag;
            }
        }
        return op;
    }

    @Override
    public void onJobStart(SparkListenerJobStart event) {
        String tag = operationTag(event.properties());
        tracker.jobStarted(tag, event.jobId());
        var stages = event.stageInfos().iterator();
        while (stages.hasNext()) tracker.reference(tag, stages.next().stageId());
    }

    @Override
    public void onJobEnd(SparkListenerJobEnd event) {
        tracker.jobEnded(event.jobId(), event.jobResult() == JobSucceeded$.MODULE$);
    }

    @Override
    public void onStageSubmitted(SparkListenerStageSubmitted event) {
        StageInfo info = event.stageInfo();
        tracker.submitted(operationTag(event.properties()), info.stageId(), info.attemptNumber());
    }

    @Override
    public void onStageCompleted(SparkListenerStageCompleted event) {
        StageInfo info = event.stageInfo();
        if (info == null) return;
        long nanos = -1L;
        if (info.failureReason().isEmpty()) {
            if (info.numTasks() == 0) {
                nanos = 0L;
            } else if (info.taskMetrics() != null) {
                nanos = info.taskMetrics().executorCpuTime();
            }
        } else {
            nanos = info.taskMetrics() != null ? Math.max(0L, info.taskMetrics().executorCpuTime()) : 0L;
        }
        tracker.completed(info.stageId(), info.attemptNumber(), nanos);
    }

    @Override
    public void onApplicationEnd(SparkListenerApplicationEnd event) {
        publisher.close();
        LOG.info("UQP stage CPU listener stopped: skippedOperations={}, droppedMessages={}",
                tracker.skipped, publisher.dropped());
    }
}
