# 调用日志压测工具（第 4 批）

用于[调用日志存储方案](../../../docs/设计/2026-10-22-调用日志存储方案.md)第 11 节的压测与故障演练，结果见[第 4 批验收](../../../docs/改造/2026-10-24-调用日志写库第四批验收.md)。只在隔离的压测库与压测后端上使用，**不要对现用元库或正式服务执行**。

| 文件 | 用途 |
| --- | --- |
| `fill-history.sql` | 在 `call_log` 模式里建函数 `b4_partitions`（补齐保留期内的分区）与 `b4_fill`（按天、按小时段灌入模拟日志；摘要按真实规模，报文可选真实大小或几百字节占位） |
| `CallLogLoad.java` | 压测发起器：按固定到达速率调用已发布接口（开环），每秒记录状态码、延迟分位、日志写库状态与本地缓冲目录大小；JDK 21 单文件直接运行 |
| `query-bench.py` | 经后端 HTTP 接口测日志查询耗时：按接口 / 应用 / 状态码列表、跨分区、深分页、requestId / errorId 定位、报文关键词检索、详情、大报文统计 |

## 步骤

1. 起一个临时 PostgreSQL 12（独立数据目录与端口），建空库。
2. 起一个压测后端：`LINGYE_CATALOG_MODE=file`、独立 `LINGYE_DATA`、`LINGYE_CALL_LOG_STORE=postgres`、`LINGYE_CALL_LOG_DB_URL` 指向临时库。启动后 Flyway 建好 `call_log`。
3. 在压测后端上建一个“仅 Groovy”接口并发布：按请求里的 `items`（12 段随机字符）逐行回显，使请求约 1.1 KB、响应压缩后约 1.6 KB。脚本见验收记录。
4. 灌数：
   ```bash
   psql "$URL" -f fill-history.sql
   psql "$URL" -c "SELECT call_log.b4_partitions(current_date - 60, current_date + 7)"
   # 每天拆成 4 段并行，例如：
   psql "$URL" -c "SELECT call_log.b4_fill('2026-10-23', 0, 6, 1250000, true)"
   psql "$URL" -c "ANALYZE call_log.invocation" -c "ANALYZE call_log.payload"
   ```
5. 查询：`python3 -I query-bench.py --base http://127.0.0.1:28081 --day <小报文的整天> --payload-day <真实报文那天> --out query.json`
6. 写入：`java CallLogLoad.java --url=<接口地址> --status=<后端>/api/admin/call-logs --spool=<LINGYE_DATA>/call-log-spool --phases=600x600,2000x600,600x300 --run=burst --out=<目录>`。
   事后按 `user_agent = 'calllog-b4/<run>'` 在日志库里核对条数与重复。
7. SQL 接口压测：加 `--body=phone`（只发 `{"phone":"138xxxxxxxx"}`，号码在 `--phones` 个内随机），结果见 [SQL 接口并发压测](../../../docs/改造/2026-10-24-SQL接口并发压测验收.md)。

压测发起器和后端在同一台机器上时会争 CPU，延迟数字偏保守；结论只说明这台机器上的表现，不能直接当作生产容量。
