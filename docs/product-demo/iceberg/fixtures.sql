-- 2026-12-07 至 2026-12-13 的合成维测数据。仅在空白演示目录首次创建三张表。
CREATE TABLE IF NOT EXISTS datalake.terminal_ops.device_activation
COMMENT '终端维测演示 · 首次激活事件（含重传）'
WITH (format = 'PARQUET', partitioning = ARRAY['dt'])
AS
WITH products(model, launch_date, quantity, device_prefix) AS (
    VALUES
        ('OPPO Find X10',         DATE '2026-09-22', 34820, 'X'),
        ('OPPO Find X10 Pro',     DATE '2026-09-22', 21640, 'XP'),
        ('OPPO Find X10 Pro Max', DATE '2026-09-22', 13780, 'XM'),
        ('OPPO Find N6',          DATE '2026-03-17',  8260, 'N6'),
        ('OPPO Find N5',          DATE '2025-02-20',  2550, 'N5')
),
devices AS (
    -- 分批生成设备序号，避免单个序列超过一万个元素。
    SELECT model, launch_date, quantity, device_prefix, batch_no * 1000 + idx AS k
    FROM products
    CROSS JOIN UNNEST(sequence(0, (quantity - 1) / 1000)) AS b(batch_no)
    CROSS JOIN UNNEST(sequence(0, 999)) AS i(idx)
)
SELECT date_add('day', CAST(floor(7 * power(CAST(k AS double) / quantity, 1.16)) AS bigint),
                DATE '2026-12-07') AS dt,
       model, launch_date,
       concat(device_prefix, '-', lpad(CAST(k AS varchar), 7, '0')) AS device_key
FROM devices
CROSS JOIN (VALUES 0, 1) AS r(retry_no)
WHERE k < quantity AND (retry_no = 0 OR mod(k, 17) = 0);

CREATE TABLE IF NOT EXISTS datalake.terminal_ops.fold_fingerprint
COMMENT '终端维测演示 · 折叠屏指纹解锁日报'
WITH (format = 'PARQUET', partitioning = ARRAY['dt'])
AS
WITH metrics(model, os_build, volume, ok_count) AS (
    VALUES
        ('OPPO Find N6', 'B.31', 48000, 47400),
        ('OPPO Find N6', 'B.32', 32000, 31120),
        ('OPPO Find N5', 'B.31', 24000, 23640),
        ('OPPO Find N5', 'B.32', 16000, 15760)
)
SELECT date_add('day', d, DATE '2026-12-07') AS dt,
       model, os_build,
       CAST(volume + (d - 3) * 800 AS integer) AS attempts,
       CAST(ok_count + (d - 3) * 790 + IF(d = 3, 0, IF(mod(d, 2) = 0, 9, -18)) AS integer) AS successes
FROM metrics
CROSS JOIN UNNEST(sequence(0, 6)) AS days(d);

CREATE TABLE IF NOT EXISTS datalake.terminal_ops.app_weekly
COMMENT '终端维测演示 · 应用周活跃与稳定性'
WITH (format = 'PARQUET', partitioning = ARRAY['week_end'])
AS
WITH apps(app, qty, uses_w, mins, freq) AS (
    VALUES
        ('相机',   9632, 16,  3, 237),
        ('相册',   9180, 23,  4, 408),
        ('浏览器', 8876, 27,  6, 376),
        ('音乐',   6835,  9, 21, 507),
        ('便签',   4350, 10,  3, 381),
        ('天气',   6198, 19,  1, 639),
        ('录音',   1981,  7,  4, 417)
)
SELECT DATE '2026-12-13' AS week_end,
       IF(mod(k, 2) = 0, 'B.31', 'B.32') AS os_build,
       app, concat('M-', lpad(CAST(k AS varchar), 6, '0')) AS device_key,
       CAST(uses_w + mod(k, 11) AS integer) AS starts,
       CAST((uses_w + mod(k, 11)) * mins + mod(k, 17) AS integer) AS minutes_used,
       IF(mod(k + qty, IF(mod(k, 2) = 0, freq + 5, 2 * freq + 1)) = 0, 1, 0) AS crashes,
       IF(mod(k + qty, 3 * freq + 1) = 0, 1, 0) AS anrs
FROM apps
CROSS JOIN UNNEST(sequence(0, qty - 1)) AS devices(k);
