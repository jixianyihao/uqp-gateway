package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.engineering.JobAssets;
import io.uqp.workspace.domain.engineering.JobBusinessDate;
import io.uqp.workspace.domain.engineering.JobGraph;
import io.uqp.workspace.domain.engineering.JobParameters;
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
        boolean customConcurrency = payload.has("maxConcurrentRuns");
        if (customConcurrency) {
            release.put("maxConcurrentRuns", integer(payload, "maxConcurrentRuns", 1, 20));
        }
        java.util.Map<String, String> parameters = payload.has("parameters")
                ? JobParameters.normalize(payload.get("parameters")) : java.util.Map.of();
        if (!parameters.isEmpty()) {
            JobParameters.validateTasks(payload.get("tasks"), parameters);
            release.set("parameters", WorkspaceJson.MAPPER.valueToTree(parameters));
        }
        JobAssets.Spec assets = payload.has("triggerConfig")
                ? JobAssets.parse(payload.get("triggerConfig")) : JobAssets.Spec.EMPTY;
        if (assets.hasAssets()) {
            JobAssets.validateWithSchedule(assets, cron);
            String tenant = release.get("tenant").textValue();
            if (!assets.inputs().isEmpty()) {
                release.set("assetInputUris", WorkspaceJson.MAPPER.valueToTree(assets.inputUris(tenant)));
                release.put("assetLogic", assets.logic());
            }
            if (!assets.outputs().isEmpty()) {
                release.set("assetOutputUris", WorkspaceJson.MAPPER.valueToTree(assets.outputUris(tenant)));
            }
        }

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
        boolean hasAssetInputs = !assets.inputs().isEmpty();
        boolean hasAssetOutputs = !assets.outputs().isEmpty();
        boolean hasHybridSchedule = hasAssetInputs && !cron.isEmpty();
        String sdkImport = assets.hasAssets() ? "from airflow.sdk import Asset, DAG" : "from airflow.sdk import DAG";
        String extraImports = "";
        if (hasAssetInputs) {
            extraImports += "from functools import reduce\nimport operator as _op\n";
        }
        if (hasHybridSchedule) {
            extraImports += "from airflow.timetables.assets import AssetOrTimeSchedule\n"
                    + "from airflow.timetables.trigger import CronTriggerTimetable\n";
        }
        if (hasAssetOutputs) {
            extraImports += "from airflow.providers.standard.operators.empty import EmptyOperator\n";
        }
        String assetScheduleDecl = "";
        if (hasAssetInputs) {
            assetScheduleDecl = "_INPUT_ASSETS = [Asset(u) for u in _RELEASE[\"assetInputUris\"]]\n"
                    + "_ASSET_SCHED = reduce(_op.and_ if _RELEASE[\"assetLogic\"] == \"ALL\" else _op.or_, _INPUT_ASSETS)\n"
                    + (hasHybridSchedule
                    ? "_SCHEDULE = AssetOrTimeSchedule(timetable=CronTriggerTimetable(_RELEASE[\"scheduleCron\"], timezone=_RELEASE[\"timezone\"]), assets=_ASSET_SCHED)\n"
                    : "_SCHEDULE = _ASSET_SCHED\n");
        }
        String header = """
                # Generated by UQP from an approved ETL release.
                import json
                from base64 import b64decode
                from datetime import timedelta
                from hashlib import sha256

                import pendulum
                %s
                from airflow.providers.standard.operators.trigger_dagrun import TriggerDagRunOperator
                %s
                _RELEASE = json.loads(b64decode("%s"))
                _TIMEOUT = timedelta(seconds=_RELEASE["timeoutSec"])
                %s""".formatted(sdkImport, extraImports, encoded, assetScheduleDecl);
        String scheduleExpr = hasAssetInputs ? "_SCHEDULE" : "_RELEASE[\"scheduleCron\"] or None";
        String maxActiveRunsExpr = customConcurrency ? "_RELEASE[\"maxConcurrentRuns\"]" : "1";
        String paramsLine = parameters.isEmpty() ? "" : "                    params=_RELEASE[\"parameters\"],\n";
        String dag = """
                with DAG(
                    dag_id=_RELEASE["dagId"],
                    schedule=%s,
                    start_date=pendulum.datetime(2020, 1, 1, tz=_RELEASE["timezone"]),
                    catchup=False,
                    max_active_runs=%s,
                    dagrun_timeout=_TIMEOUT,
                    is_paused_upon_creation=False,
                %s    tags=["uqp", "uqp-sha256:%s"],
                ) as dag:
                """.formatted(scheduleExpr, maxActiveRunsExpr, paramsLine.replace("                    ", "    "), digest);
        // Historical approvals are verified by rendering their DAG again, byte for byte.
        String taskFields = graph.explicit() ? "\"tasks\": [node], " : "";
        String selected = graph.explicit() ? "[node]" : "_RELEASE[\"tasks\"]";
        if (dateOffset != null) {
            header += DATE_BINDING;
            taskFields = "**_bind_date(context, requested, " + selected + "), ";
        }
        if (!parameters.isEmpty()) {
            header += PARAM_BINDING;
            if (dateOffset != null) {
                taskFields = "**_bind_params(context, requested, _bind_date(context, requested, " + selected + ")), ";
            }
            else {
                taskFields = "**_bind_params(context, requested, {\"tasks\": " + selected + "}), ";
            }
        }
        if (graph.explicit()) return renderGraph(header, dag, taskFields, repair, hasAssetOutputs);
        String seqOp = hasAssetOutputs
                ? """
                    _run = TriggerDagRunOperator(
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
                    _emit = EmptyOperator(
                        task_id="emit_uqp_assets",
                        trigger_rule="all_success",
                        outlets=[Asset(u) for u in _RELEASE["assetOutputUris"]],
                    )
                    _emit.set_upstream(_run)
                """
                : """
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
        return header + """


                def _trigger_run_id(context, jinja_env):
                    key = _RELEASE["dagId"] + ":" + context["run_id"]
                    return "uqp_" + sha256(key.encode("utf-8")).hexdigest()


                def _approved_conf(context, jinja_env):
                    requested = context["dag_run"].conf or {}
                    if "payloadSha256" in requested and requested["payloadSha256"] != _RELEASE["payloadSha256"]:
                        raise ValueError("UQP release digest mismatch")
                    return {**_RELEASE, %s"runId": _trigger_run_id(context, jinja_env), "sourceRunId": context["run_id"]}


                """.formatted(taskFields) + dag + seqOp;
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
                    if end is None and getattr(run_type, "value", run_type) == "asset_triggered":
                        end = context.get("logical_date") or getattr(context["dag_run"], "start_date", None)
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

    // Only approved keys may be overridden on manual runs; values undergo strict literal/numeric SQL binding.
    private static final String PARAM_BINDING = """


            def _bind_sql_params(sql, params):
                import re
                if "${" not in sql:
                    return sql
                var_re = re.compile(r"\\$\\{([a-zA-Z][a-zA-Z0-9_]{0,63})\\}")
                num_re = re.compile(r"^[+-]?[0-9]+(?:\\.[0-9]+)?$")
                out, i, n = [], 0, len(sql)
                while i < n:
                    c = sql[i]
                    if c == "-" and i + 1 < n and sql[i + 1] == "-":
                        end = i + 2
                        while end < n and sql[end] not in ("\\n", "\\r"):
                            end += 1
                        out.append(sql[i:end])
                        i = end
                    elif c == "/" and i + 1 < n and sql[i + 1] == "*":
                        end = sql.find("*/", i + 2)
                        stop = n if end < 0 else end + 2
                        out.append(sql[i:stop])
                        i = stop
                    elif c in ('"', "`"):
                        end = i + 1
                        while end < n:
                            if sql[end] == c:
                                if end + 1 < n and sql[end + 1] == c:
                                    end += 2
                                    continue
                                end += 1
                                break
                            end += 1
                        ident = sql[i:end]
                        if any(m.group(1) in params for m in var_re.finditer(ident)):
                            raise ValueError("Parameter placeholder forbidden inside SQL identifier")
                        out.append(ident)
                        i = end
                    elif c == "'":
                        end = i + 1
                        closed = False
                        while end < n:
                            if sql[end] == "'":
                                if end + 1 < n and sql[end + 1] == "'":
                                    end += 2
                                    continue
                                closed = True
                                end += 1
                                break
                            end += 1
                        lit = sql[i:end]
                        if closed:
                            inner = lit[1:-1]
                            full = var_re.fullmatch(inner)
                            if full and full.group(1) in params:
                                out.append("'" + params[full.group(1)].replace("'", "''") + "'")
                                i = end
                                continue
                            if any(m.group(1) in params for m in var_re.finditer(inner)):
                                raise ValueError("String parameter must occupy an entire single-quoted literal")
                        out.append(lit)
                        i = end
                    elif c == "$" and i + 1 < n and sql[i + 1] == "{":
                        m = var_re.match(sql, i)
                        if m and m.group(1) in params:
                            val = params[m.group(1)]
                            if not num_re.fullmatch(val):
                                raise ValueError("Unquoted parameter must be strictly numeric")
                            out.append(" " + val + " ")
                            i = m.end()
                            continue
                        out.append(c)
                        i += 1
                    else:
                        out.append(c)
                        i += 1
                return "".join(out)


            def _bind_params(context, requested, payload):
                declared = _RELEASE["parameters"]
                run_type = context["dag_run"].run_type
                params = dict(declared)
                if getattr(run_type, "value", run_type) == "manual":
                    overrides = requested.get("parameters")
                    if overrides is not None:
                        if not isinstance(overrides, dict):
                            raise ValueError("Invalid UQP parameters override")
                        for k, v in overrides.items():
                            if k not in declared or not isinstance(v, str) or len(v) > 256:
                                raise ValueError("Undeclared or invalid UQP parameter")
                            if any(ord(ch) < 0x20 or ord(ch) == 0x7f for ch in v):
                                raise ValueError("Control character in UQP parameter")
                            if any(tok in v for tok in ("{{", "{%", "{#", "${")):
                                raise ValueError("Template marker forbidden in UQP parameter")
                            params[k] = v
                elif "parameters" in requested:
                    raise ValueError("Cannot override scheduled UQP parameters")
                return {**payload, "parameters": params, "tasks": [
                    {**task, "sql": _bind_sql_params(task["sql"], params)} for task in payload["tasks"]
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

    private static String renderGraph(String header, String dag, String taskFields, boolean repair, boolean hasAssetOutputs)
    {
        String assetEmitBlock = hasAssetOutputs
                ? """
                    _parents = {parent for node in _NODES.values() for parent in node["dependsOn"]}
                    _emit = EmptyOperator(
                        task_id="emit_uqp_assets",
                        trigger_rule="all_success",
                        outlets=[Asset(u) for u in _RELEASE["assetOutputUris"]],
                    )
                    for task_id, node in _NODES.items():
                        if node["taskKey"] not in _parents:
                            _emit.set_upstream(operators[task_id])
                """
                : "";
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
                """.formatted(repair ? "UqpRepairTriggerDagRunOperator" : "TriggerDagRunOperator") + assetEmitBlock;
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
