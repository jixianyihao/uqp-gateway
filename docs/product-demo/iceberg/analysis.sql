-- Trino 只读查询。分别执行各条语句，日报节点按查询时的前一自然日取数。

-- 1. 最新上市批次的激活量
SELECT model, count(DISTINCT device_key) AS activated
FROM datalake.terminal_ops.device_activation
WHERE launch_date = (SELECT max(launch_date) FROM datalake.terminal_ops.device_activation)
  AND dt BETWEEN DATE '2026-12-07' AND DATE '2026-12-13'
GROUP BY model ORDER BY activated DESC;

-- 2. 折叠屏指纹解锁周报
SELECT model, os_build, sum(attempts) AS attempts,
       sum(successes) AS successes,
       round(100e0 * sum(successes) / nullif(sum(attempts), 0), 2) AS pct
FROM datalake.terminal_ops.fold_fingerprint
WHERE dt BETWEEN DATE '2026-12-07' AND DATE '2026-12-13'
GROUP BY model, os_build
ORDER BY pct, model, os_build;

-- 3. 前五名应用的覆盖与时长
SELECT app, count(DISTINCT device_key) AS active,
       sum(starts) AS launches, round(sum(minutes_used) / 60e0) AS hours_used
FROM datalake.terminal_ops.app_weekly
WHERE week_end = DATE '2026-12-13'
GROUP BY app ORDER BY active DESC LIMIT 5;

-- 4. APR 按版本统计受影响设备占比
SELECT os_build, count(DISTINCT device_key) AS active,
       sum(crashes) AS crashes, sum(anrs) AS anrs,
       round(100e0 * count(DISTINCT IF(crashes + anrs > 0, device_key))
             / count(DISTINCT device_key), 2) AS affected_pct
FROM datalake.terminal_ops.app_weekly
WHERE week_end = DATE '2026-12-13'
GROUP BY os_build ORDER BY os_build;

-- 5. 日报节点一，统计异常行数
SELECT count(*) AS invalid_rows
FROM datalake.terminal_ops.fold_fingerprint
WHERE dt = current_date - INTERVAL '1' DAY
  AND (attempts IS NULL OR successes IS NULL OR attempts <= 0
       OR successes < 0 OR successes > attempts);

-- 6. 日报节点二，汇总全部记录
SELECT model, os_build,
       sum(attempts) AS attempts, sum(successes) AS successes,
       round(100e0 * sum(successes) / nullif(sum(attempts), 0), 2) AS pct
FROM datalake.terminal_ops.fold_fingerprint
WHERE dt = current_date - INTERVAL '1' DAY
GROUP BY model, os_build
ORDER BY pct, model, os_build;
