package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.engineering.JobBusinessDate;
import io.uqp.workspace.domain.engineering.JobGraph;
import io.uqp.workspace.domain.engineering.QualityBinding;

import java.nio.charset.StandardCharsets;
import java.time.Month;
import java.time.ZoneId;
import java.util.Base64;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Renders a verified approval as a single Airflow 3 DAG for the protected Git branch. */
public final class GitDagFile
{
    private static final Pattern DAG_ID = Pattern.compile("[a-zA-Z0-9_.-]{1,250}");
    private static final Set<String> PRESETS = Set.of("@once", "@continuous", "@hourly", "@daily", "@weekly", "@monthly", "@quarterly", "@yearly");
    private static final List<String> MONTHS = List.of("JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC");
    private static final List<String> WEEKDAYS = List.of("SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT");
    private static final Pattern CRON_PART = Pattern.compile("(\\*|[0-9]{1,2}|[A-Z]{3})(?:-([0-9]{1,2}|[A-Z]{3}))?(?:/([0-9]{1,2}))?");

    private GitDagFile() {}

    public static String render(JsonNode payload, String digest, String approvalId)
    {
        if (payload == null || !payload.isObject() || digest == null || !digest.matches("[0-9a-f]{64}") ||
                approvalId == null || approvalId.isBlank()) {
            throw invalid("缺少可验证的 ETL 审批版本");
        }
        // Project only the runner contract, even if the approval later gains additional fields.
        ObjectNode release = WorkspaceJson.MAPPER.createObjectNode();
        release.put("approvalId", approvalId);
        release.put("payloadSha256", digest);
        for (String field : List.of("dagId", "runnerDagId", "jobId", "tenant", "servicePrincipalId", "servicePrincipalClientId", "timezone")) {
            release.put(field, required(payload, field));
        }
        for (String field : List.of("projectId", "version", "definitionSha256")) {
            if (payload.hasNonNull(field)) release.put(field, required(payload, field));
        }
        String dagId = release.get("dagId").textValue();
        String runner = release.get("runnerDagId").textValue();
        if (!DAG_ID.matcher(dagId).matches() || !DAG_ID.matcher(runner).matches() || dagId.equals(runner)) {
            throw invalid("作业 DAG 与企业执行 DAG 必须使用不同的有效 ID");
        }
        if (!payload.path("scheduleCron").isTextual()) throw invalid("调度表达式必须是字符串，留空可手动触发");
        String cron = payload.get("scheduleCron").textValue().strip();
        validateSchedule(cron, release.get("timezone").textValue());
        release.put("scheduleCron", cron);
        release.put("maxRetries", integer(payload, "maxRetries", 0, 5));
        release.put("timeoutSec", integer(payload, "timeoutSec", 10, 3600));

        if (!payload.path("tasks").isArray() || payload.path("tasks").isEmpty()) throw invalid("作业缺少已解析的任务");
        JobGraph graph = JobGraph.parse(payload.get("tasks"));
        boolean repair = payload.has("repairProtocol");
        if (repair) {
            if (!graph.explicit() || !GitReleaseService.REPAIR_PROTOCOL.equals(payload.get("repairProtocol").textValue())) {
                throw invalid("只有显式依赖图可以启用受支持的节点修复协议");
            }
            release.put("repairProtocol", GitReleaseService.REPAIR_PROTOCOL);
        }
        Integer dateOffset = JobBusinessDate.offset(payload.get("tasks"));
        var tasks = release.putArray("tasks");
        for (JsonNode task : payload.get("tasks")) {
            int index = tasks.size();
            ObjectNode resolved = tasks.addObject();
            resolved.put("name", required(task, "name"));
            resolved.put("sql", required(task, "sql"));
            String engine = required(task, "engine");
            if (!Set.of("SPARK", "TRINO").contains(engine) || !task.path("readOnly").isBoolean()) {
                throw invalid("任务引擎或只读设置无效");
            }
            resolved.put("engine", engine);
            resolved.put("readOnly", task.get("readOnly").booleanValue());
            for (String field : List.of("cid", "catalog", "schema", "queryId")) {
                if (!task.path(field).isTextual()) throw invalid("任务字段无效 " + field);
                resolved.put(field, task.get(field).textValue());
            }
            if (graph.explicit()) {
                resolved.put("taskKey", graph.key(index));
                var parents = resolved.putArray("dependsOn");
                graph.parents(index).forEach(parents::add);
            }
            if (dateOffset != null) resolved.put("businessDateOffsetDays", dateOffset);
            if (task.has("qualitySource")) throw invalid("发布任务不得携带可变的数据准备流程引用");
            if (task.has("quality")) {
                // Check the signed task before projecting only the three runner fields.
                QualityBinding.countSql(task);
                var quality = task.get("quality");
                resolved.putObject("quality")
                        .put("ruleKey", quality.get("ruleKey").textValue())
                        .put("ruleSha256", quality.get("ruleSha256").textValue())
                        .put("policy", quality.get("policy").textValue());
            }
        }

        // Only Base64 and validated hex enter Python source. Airflow renders callable template
        // fields once, leaving the returned SQL (including Jinja syntax) entirely literal.
        String encoded = Base64.getEncoder().encodeToString(WorkspaceJson.write(release).getBytes(StandardCharsets.UTF_8));
        String header = """
                # Generated by UQP from an approved ETL release.
                import json
                from base64 import b64decode
                from datetime import timedelta
                from hashlib import sha256

                import pendulum
                from airflow.sdk import DAG
                from airflow.providers.standard.operators.trigger_dagrun import TriggerDagRunOperator

                _RELEASE = json.loads(b64decode("%s"))
                _TIMEOUT = timedelta(seconds=_RELEASE["timeoutSec"])
                """.formatted(encoded);
        String dag = """
                with DAG(
                    dag_id=_RELEASE["dagId"],
                    schedule=_RELEASE["scheduleCron"] or None,
                    start_date=pendulum.datetime(2020, 1, 1, tz=_RELEASE["timezone"]),
                    catchup=False,
                    max_active_runs=1,
                    dagrun_timeout=_TIMEOUT,
                    is_paused_upon_creation=False,
                    tags=["uqp", "uqp-sha256:%s"],
                ) as dag:
                """.formatted(digest);
        // Historical approvals are verified by rendering their DAG again, byte for byte.
        String taskFields = graph.explicit() ? "\"tasks\": [node], " : "";
        if (dateOffset != null) {
            header += DATE_BINDING;
            String selected = graph.explicit() ? "[node]" : "_RELEASE[\"tasks\"]";
            taskFields = "**_bind_date(context, requested, " + selected + "), ";
        }
        if (graph.explicit()) return renderGraph(header, dag, taskFields, repair);
        return header + """


                def _trigger_run_id(context, jinja_env):
                    key = _RELEASE["dagId"] + ":" + context["run_id"]
                    return "uqp_" + sha256(key.encode("utf-8")).hexdigest()


                def _approved_conf(context, jinja_env):
                    requested = context["dag_run"].conf or {}
                    if "payloadSha256" in requested and requested["payloadSha256"] != _RELEASE["payloadSha256"]:
                        raise ValueError("UQP release digest mismatch")
                    return {**_RELEASE, %s"runId": _trigger_run_id(context, jinja_env), "sourceRunId": context["run_id"]}


                """.formatted(taskFields) + dag + """
                    TriggerDagRunOperator(
                        task_id="run_approved_etl",
                        trigger_dag_id=_RELEASE["runnerDagId"],
                        trigger_run_id=_trigger_run_id,
                        conf=_approved_conf,
                        wait_for_completion=True,
                        reset_dag_run=False,
                        skip_when_already_exists=False,
                        poke_interval=5,
                        retries=_RELEASE["maxRetries"],
                        execution_timeout=_TIMEOUT,
                    )
                """;
    }

    // JobBusinessDate has already checked every occurrence in the approved SQL. Only a
    // canonical date may enter the literal. Never render the surrounding SQL as Jinja.
    private static final String DATE_BINDING = """


            def _bind_date(context, requested, tasks):
                from datetime import date
                run_type = context["dag_run"].run_type
                if getattr(run_type, "value", run_type) == "manual":
                    value = requested.get("businessDate")
                    if not isinstance(value, str) or len(value) != 10:
                        raise ValueError("Missing or invalid UQP business date")
                    day = date.fromisoformat(value)
                    if day.isoformat() != value:
                        raise ValueError("Expected YYYY-MM-DD")
                else:
                    if "businessDate" in requested:
                        raise ValueError("Cannot override scheduled UQP business date")
                    end = context.get("data_interval_end")
                    if end is None or end.utcoffset() is None:
                        raise ValueError("Missing timezone-aware UQP data interval end")
                    local_day = pendulum.instance(end).in_timezone(_RELEASE["timezone"]).date()
                    day = local_day + timedelta(days=tasks[0]["businessDateOffsetDays"])
                if not 1900 <= day.year <= 9999:
                    raise ValueError("UQP business date out of range")
                value = day.isoformat()
                return {"businessDate": value, "tasks": [
                    {**task, "sql": task["sql"].replace("${business_date}", value)} for task in tasks
                ]}


            """;

    // No additional imports or network calls during DAG discovery or an ordinary run. The
    // worker adapter is loaded only on an authenticated repair, after Airflow rendered the node.
    private static final String REPAIR_OPERATOR = """
            class UqpRepairTriggerDagRunOperator(TriggerDagRunOperator):
                def execute(self, context):
                    source = context["run_id"]
                    if not source.startswith("uqp_run-fix"):
                        return super().execute(context)

                    import re
                    run = context["dag_run"]
                    if (not re.fullmatch(r"uqp_run-fix-[0-9a-f]{12}", source)
                            or run.run_id != source or run.dag_id != _RELEASE["dagId"]
                            or getattr(run.run_type, "value", run.run_type) != "manual"
                            or (run.conf or {}).get("payloadSha256") != _RELEASE["payloadSha256"]
                            or context["task"].task_id != self.task_id
                            or self.trigger_dag_id != _RELEASE["runnerDagId"]
                            or self.trigger_run_id != _trigger_run_id(context, None)
                            or self.conf != _approved_conf(context, None)):
                        raise ValueError("Invalid UQP repair binding")

                    from uqp_repair import repair_decision
                    decision = repair_decision({
                        "tenant": _RELEASE["tenant"],
                        "jobId": _RELEASE["jobId"],
                        "approvalId": _RELEASE["approvalId"],
                        "payloadSha256": _RELEASE["payloadSha256"],
                        "servicePrincipalClientId": _RELEASE["servicePrincipalClientId"],
                        "taskKey": _NODES[self.task_id]["taskKey"],
                        "sourceRunId": source,
                        "businessDate": self.conf.get("businessDate", ""),
                    })
                    if decision in ("INHERIT", "EXCLUDE"):
                        return None
                    if decision != "EXECUTE":
                        raise ValueError("Invalid UQP repair decision")
                    return super().execute(context)


            """;

    private static String renderGraph(String header, String dag, String taskFields, boolean repair)
    {
        return header + """
                _NODES = {"node_" + task["taskKey"]: task for task in _RELEASE.pop("tasks")}


                def _trigger_run_id(context, jinja_env):
                    key = _RELEASE["dagId"] + ":" + context["run_id"] + ":" + context["task"].task_id
                    return "uqp_" + sha256(key.encode("utf-8")).hexdigest()


                def _approved_conf(context, jinja_env):
                    requested = context["dag_run"].conf or {}
                    if "payloadSha256" in requested and requested["payloadSha256"] != _RELEASE["payloadSha256"]:
                        raise ValueError("UQP release digest mismatch")
                    node = _NODES[context["task"].task_id]
                    return {**_RELEASE, %s"runId": _trigger_run_id(context, jinja_env),
                            "sourceRunId": context["run_id"]}


                """.formatted(taskFields) + (repair ? REPAIR_OPERATOR : "") + dag + """
                    operators = {}
                    for task_id in _NODES:
                        operators[task_id] = %s(
                            task_id=task_id,
                            trigger_dag_id=_RELEASE["runnerDagId"],
                            trigger_run_id=_trigger_run_id,
                            conf=_approved_conf,
                            trigger_rule="all_success",
                            wait_for_completion=True,
                            reset_dag_run=False,
                            skip_when_already_exists=False,
                            poke_interval=5,
                            retries=_RELEASE["maxRetries"],
                            execution_timeout=_TIMEOUT,
                        )
                    for task_id, node in _NODES.items():
                        for parent in node["dependsOn"]:
                            operators[task_id].set_upstream(operators["node_" + parent])
                """.formatted(repair ? "UqpRepairTriggerDagRunOperator" : "TriggerDagRunOperator");
    }

    private static String required(JsonNode source, String field)
    {
        String value = source.path(field).textValue();
        if (value == null || value.isBlank()) throw invalid("缺少发布字段 " + field);
        return value;
    }

    private static int integer(JsonNode source, String field, int min, int max)
    {
        JsonNode value = source.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < min || value.intValue() > max) {
            throw invalid("作业设置超出范围 " + field);
        }
        return value.intValue();
    }

    /** Drafts and published DAGs must accept exactly the same timezone and cron syntax. */
    public static void validateSchedule(String cron, String timezone)
    {
        if (!ZoneId.getAvailableZoneIds().contains(timezone) || timezone.startsWith("SystemV/")) {
            throw invalid("不支持的作业时区，请使用 IANA 时区名称");
        }
        if (cron.isEmpty() || PRESETS.contains(cron)) return;
        String[] fields = cron.toUpperCase(Locale.ROOT).split("[ \\t]+");
        if (fields.length != 5) throw invalid("仅支持五段 Cron 表达式或 Airflow 调度预设");
        cronValues(fields[0], 0, 59, List.of());
        cronValues(fields[1], 0, 23, List.of());
        BitSet days = cronValues(fields[2], 1, 31, List.of());
        BitSet months = cronValues(fields[3], 1, 12, MONTHS);
        cronValues(fields[4], 0, 7, WEEKDAYS);
        if (fields[4].equals("*") && months.stream().noneMatch(m -> Month.of(m).maxLength() >= days.nextSetBit(1))) {
            throw invalid("Cron 表达式中的日期不存在");
        }
    }

    private static BitSet cronValues(String field, int min, int max, List<String> names)
    {
        BitSet values = new BitSet();
        for (String part : field.split(",", -1)) {
            var match = CRON_PART.matcher(part);
            if (!match.matches()) throw invalid("不支持的 Cron 表达式");
            boolean wildcard = match.group(1).equals("*");
            int start = wildcard ? min : cronValue(match.group(1), names, min);
            int end = match.group(2) == null ? (wildcard || match.group(3) != null ? max : start) : cronValue(match.group(2), names, min);
            int step = match.group(3) == null ? 1 : Integer.parseInt(match.group(3));
            if ((wildcard && match.group(2) != null) || start < min || end > max || end < start || step == 0) {
                throw invalid("Cron 表达式的范围或步长无效");
            }
            for (int value = start; value <= end; value += step) values.set(value);
        }
        return values;
    }

    private static int cronValue(String value, List<String> names, int min)
    {
        return Character.isDigit(value.charAt(0)) ? Integer.parseInt(value) : min + names.indexOf(value);
    }

    private static WorkspaceApiException invalid(String message)
    {
        return WorkspaceApiException.badRequest("INVALID_GIT_DAG", message);
    }
}
