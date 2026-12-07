"""Project UQP engine completion events onto the historical usage ledger.

Quota units follow the online MeterEvent decoder. Resource observations can also
be archived for unmetered engines and serving traffic. Replay uses source time.
"""

import json
import re
from datetime import datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP, localcontext


NUMBER = re.compile(r"[0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")
UNIT_DURATION = re.compile(r"([0-9]+(?:\.[0-9]+)?)\s*(ns|us|ms|s|m|h|d)")
UNIT_MILLIS = {
    "ns": Decimal("0.000001"), "us": Decimal("0.001"), "ms": 1, "s": 1000,
    "m": 60000, "h": 3600000, "d": 86400000,
}
ISO_DURATION = re.compile(
    r"P(?:([+-]?[0-9]+)D)?(?:T(?:([+-]?[0-9]+)H)?"
    r"(?:([+-]?[0-9]+)M)?(?:([+-]?[0-9]+(?:[.,][0-9]{0,9})?)S)?)?", re.I,
)
ISO_FRACTION = re.compile(r"([Tt ]\d{2}:\d{2}:\d{2})[.,]([0-9]+)")
EPOCH = datetime(1970, 1, 1, tzinfo=timezone.utc)
MAX_BIGINT = (1 << 63) - 1

# Ledger name -> field in the native completion. The receipt writer shares these maps.
TRINO_COUNTS = {
    "physical_input_bytes": "physicalInputBytes", "physical_input_rows": "physicalInputRows",
    "processed_input_bytes": "processedInputBytes", "processed_input_rows": "processedInputRows",
    "output_bytes": "outputBytes", "output_rows": "outputRows",
    "written_bytes": "writtenBytes", "written_rows": "writtenRows",
    "peak_user_memory_bytes": "peakUserMemoryBytes", "spilled_bytes": "spilledBytes",
}
TRINO_DURATIONS = {
    "cpu_ms": "cpuTime", "wall_ms": "wallTime", "queued_ms": "queuedTime",
    "execution_ms": "executionTime",
}
SPARK_COUNTS = {
    "spark_scan_output_rows": "sparkScanOutputRows", "spark_scan_file_bytes": "sparkScanFileBytes",
    "spark_observed_stage_input_bytes": "sparkObservedStageInputBytes",
}
ADAPTER_COUNTS = {"adapter_result_rows": "rows", "adapter_result_bytes": "bytes", **SPARK_COUNTS}
ADAPTER_DURATIONS = {"wall_ms": "elapsedMs", "queued_ms": "queuedMs"}
# Task metrics are reconciled from Spark event logs, outside ordinary Adapter completions.
SPARK_TASK_FIELDS = ("spark_executor_cpu_ms", "spark_task_input_bytes", "spark_task_input_rows")
# Only the engines' matching audit/profile records can establish these source-side scan counts.
JDBC_PROFILE_FIELDS = ("doris_scan_rows", "doris_scan_bytes", "mysql_rows_examined")
RESOURCE_FIELDS = (*TRINO_COUNTS, *TRINO_DURATIONS, *ADAPTER_COUNTS, *SPARK_TASK_FIELDS, *JDBC_PROFILE_FIELDS)


def _text(payload, *names):
    for name in names:
        value = payload.get(name)
        if isinstance(value, (str, int, Decimal)) and not isinstance(value, bool):
            text = str(value).strip()
            if text:
                return text
    return None


def _required(payload, *names):
    text = _text(payload, *names)
    if text is None:
        raise ValueError(f"completion is missing {names[0]}")
    return text


def _milliseconds(value, factor=1):
    """Match MeterEvent's non-negative 18-digit check and HALF_UP conversion."""
    if not value.is_finite() or value < 0 or (value and value.adjusted() > 24):
        raise ValueError("duration out of range")
    if not value or value.adjusted() < -12:
        return 0
    with localcontext() as ctx:
        ctx.prec = max(28, len(value.as_tuple().digits) + 12)
        millis = value * factor
        if millis.adjusted() > 17:
            raise ValueError("duration out of range")
        return int(millis.to_integral_value(rounding=ROUND_HALF_UP))


def _trino_milliseconds(value, field):
    text = str(value).strip()
    try:
        if NUMBER.fullmatch(text):
            return _milliseconds(Decimal(text), 1000)
        unit = UNIT_DURATION.fullmatch(text)
        if unit:
            return _milliseconds(Decimal(unit[1]), UNIT_MILLIS[unit[2]])
        iso = ISO_DURATION.fullmatch(text)
        if iso and any(iso.groups()) and not text.upper().endswith("T"):
            days, hours, minutes, seconds = iso.groups()
            # Java Duration permits separately signed components, e.g. PT2M-3S.
            with localcontext() as ctx:
                ctx.prec = max(28, len(text) + 12)
                total = (Decimal(days or 0) * 86400 + Decimal(hours or 0) * 3600
                         + Decimal(minutes or 0) * 60 + Decimal((seconds or "0").replace(",", ".")))
                return _milliseconds(total, 1000)
    except (InvalidOperation, ValueError) as exc:
        raise ValueError(f"invalid statistics.{field}") from exc
    raise ValueError(f"invalid statistics.{field}")


def _counter(value, field):
    if type(value) is int and 0 <= value <= MAX_BIGINT:
        return value
    # A decimal JSON number can represent an exact integer (e.g. 5.0).
    if isinstance(value, Decimal) and value.is_finite() and 0 <= value <= MAX_BIGINT and value == value.to_integral_value():
        return int(value)
    if isinstance(value, str):
        digits = value.strip().lstrip("0")
        if value.strip() and re.fullmatch(r"[0-9]{0,19}", digits):
            number = int(digits or "0")
            if number <= MAX_BIGINT:
                return number
    raise ValueError(f"invalid non-negative BIGINT {field}")


def _adapter_milliseconds(value, field):
    text = str(value).strip()
    if NUMBER.fullmatch(text):
        try:
            return _milliseconds(Decimal(text))
        except (ValueError, InvalidOperation):
            pass
    raise ValueError(f"invalid adapter duration {field}")


def _resources(payload, counts, durations, duration_parser):
    # Identical keys for Kafka and receipts; absence is never a measured zero.
    values = dict.fromkeys(RESOURCE_FIELDS)
    for fields, parse in ((counts, _counter), (durations, duration_parser)):
        for column, field in fields.items():
            value = payload.get(field)
            if value is not None:
                values[column] = parse(value, field)
    return values


def _spark_milliseconds(payload):
    zero_measured = False
    for name in ("usageMs", "sparkExecTimeMs", "elapsedMs", "wallTimeMs"):
        value = _text(payload, name)
        if value and NUMBER.fullmatch(value):
            try:
                millis = _milliseconds(Decimal(value))
            except (ValueError, InvalidOperation):
                continue
            if millis > 0:
                return millis
            zero_measured = True
    if zero_measured:
        return 0
    raise ValueError("no valid Spark duration in usageMs, sparkExecTimeMs, elapsedMs or wallTimeMs")


def _instant(value):
    if isinstance(value, datetime):
        return value.astimezone(timezone.utc) if value.tzinfo is not None else None
    if value is None:
        return None
    text = str(value).strip()
    try:
        if NUMBER.fullmatch(text):
            number = Decimal(text)
            factor = 1000 if number < 100_000_000_000 else 1
            millis = _milliseconds(number, factor)
            return EPOCH + timedelta(milliseconds=millis) if millis > 0 else None
        # Trino emits nanoseconds. Spark stores microseconds; Python 3.9/3.10
        # fromisoformat accepts only three or six fractional digits.
        text = ISO_FRACTION.sub(lambda m: m[1] + "." + m[2][:6].ljust(6, "0"), text)
        dt = datetime.fromisoformat(text.replace("Z", "+00:00"))
        return dt.astimezone(timezone.utc) if dt.tzinfo is not None else None
    except (InvalidOperation, ValueError, OverflowError):
        return None


def _ended_at(payload, fallback, *fields):
    for name in fields:
        timestamp = _instant(payload.get(name))
        if timestamp is not None:
            return timestamp
    # unix_millis(Kafka.timestamp) is always in milliseconds, including old backfills.
    if type(fallback) is int:
        if fallback >= 0:
            try:
                return EPOCH + timedelta(milliseconds=fallback)
            except OverflowError:
                pass
    else:
        timestamp = _instant(fallback)
        if timestamp is not None:
            return timestamp
    raise ValueError("completion has no valid end time or original source timestamp")


def parse_event(raw):
    """Parse a raw JSON completion payload once using exact Decimal numbers."""
    if not isinstance(raw, (str, bytes, bytearray)):
        raise ValueError("expected a JSON event")
    try:
        root = json.loads(raw, parse_float=Decimal)
    except (UnicodeError, ValueError, InvalidOperation) as exc:
        raise ValueError("invalid JSON event") from exc
    if not isinstance(root, dict):
        raise ValueError("expected an event object")
    return root


def normalize_parsed_event(root, fallback_timestamp=None):
    """Project an already-parsed JSON event object onto the historical usage ledger."""
    if not isinstance(root, dict):
        raise ValueError("expected an event object")
    payload = root.get("eventPayload", root)
    if not isinstance(payload, dict):
        raise ValueError("expected an event payload object")
    if "metadata" in payload:
        if payload.get("jdbcTraceId") is not None:
            raise ValueError("jdbcTraceId is only valid for MySQL and Doris completions")
        metadata = payload["metadata"]
        context = payload.get("context")
        if not isinstance(metadata, dict) or not isinstance(context, dict):
            raise ValueError("invalid Trino metadata or context")
        query_id = _required(metadata, "queryId")
        state = _text(metadata, "queryState")
        if "statistics" not in payload:
            # Trino's optional QueryCreatedEvent shares metadata and context.
            if "createTime" in payload and "endTime" not in payload and state not in ("FINISHED", "FAILED"):
                return None
            raise ValueError("Trino completion missing statistics")
        tags = context.get("clientTags", [])
        if not isinstance(tags, list):
            raise ValueError("invalid Trino clientTags")
        governed = {}
        for tag in tags:
            if isinstance(tag, str) and tag.startswith("uqp.") and "=" in tag:
                name, value = tag.split("=", 1)
                governed[name] = value.strip() or None
        group = governed.get("uqp.rg")
        serving = (governed.get("uqp.wl") or "").upper() == "SERVING"
        if (serving and not governed.get("uqp.ds")) or (not serving and not group):
            return None
        stats = payload["statistics"]
        if not isinstance(stats, dict):
            raise ValueError("invalid Trino completion statistics")
        resources = _resources(stats, TRINO_COUNTS, TRINO_DURATIONS, _trino_milliseconds)
        if not serving and resources["cpu_ms"] is None:
            raise ValueError("missing statistics.cpuTime")
        return {
            "query_id": query_id, "backend_query_id": None, "engine": "TRINO", "account": _required(context, "user"),
            "jdbc_trace_id": None,
            "tenant": governed.get("uqp.tenant"), "cid": governed.get("uqp.ds"),
            "resource_group": group, "spark_pool": governed.get("uqp.pool"),
            "entry": "SERVING" if serving else "ANALYTIC", "state": state,
            "meter": None if serving else "cpu", "usage_ms": None if serving else resources["cpu_ms"],
            "ended_at": _ended_at(payload, fallback_timestamp, "endTime"),
            **resources,
        }

    kind = (_text(payload, "recordType", "eventType") or "").upper()
    if kind in ("SUBMITTED", "REJECTED"):
        return None
    if kind and kind != "COMPLETED":
        raise ValueError("unrecognized adapter event type")
    query_id = _required(payload, "queryId")
    engine = _required(payload, "engine").upper()
    if engine not in ("SPARK", "MYSQL", "DORIS", "CLICKHOUSE"):
        raise ValueError("unrecognized adapter completion engine")
    trace = payload.get("jdbcTraceId")
    if trace is not None:
        if engine not in ("MYSQL", "DORIS"):
            raise ValueError("jdbcTraceId is only valid for MySQL and Doris completions")
        if not isinstance(trace, str) or not trace.strip():
            raise ValueError("invalid jdbcTraceId")
    group = _text(payload, "resourceGroup")
    labels = {(_text(payload, field) or "").upper() for field in ("usage", "entry", "workload")}
    if "SERVING" in labels:
        entry = "SERVING"
    else:
        entry = "ANALYTIC" if group or "ANALYTIC" in labels else None
    billed = bool(engine == "SPARK" and group and entry == "ANALYTIC")
    usage_ms = _spark_milliseconds(payload) if billed else None
    resources = _resources(payload, ADAPTER_COUNTS, ADAPTER_DURATIONS, _adapter_milliseconds)
    if engine != "SPARK" and any(resources[field] is not None for field in SPARK_COUNTS):
        raise ValueError("non-Spark completion contains Spark scan metrics")
    return {
        "query_id": query_id, "backend_query_id": _text(payload, "backendQueryId"),
        "jdbc_trace_id": trace,
        "engine": engine, "account": _required(payload, "account", "user"),
        "tenant": _text(payload, "tenant"), "cid": _text(payload, "cid", "dataSource"),
        "resource_group": group, "spark_pool": _text(payload, "sparkPool"),
        "entry": entry, "state": _text(payload, "state"),
        "meter": "spark" if billed else None, "usage_ms": usage_ms,
        "ended_at": _ended_at(payload, fallback_timestamp, "endTime", "timestamp", "recordTime"),
        **resources,
    }


def normalize_event(raw, fallback_timestamp=None):
    """Return one platform engine completion, None for unrelated events.

    raw is a Kafka value or a line of an engine completion export. Kafka record
    time may supply a missing end time. Malformed inputs raise ValueError with
    no event body; no age limit applies to retained history.
    """
    return normalize_parsed_event(parse_event(raw), fallback_timestamp)
