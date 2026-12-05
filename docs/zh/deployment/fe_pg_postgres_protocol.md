---
sidebar_position: 90
displayed_sidebar: docs
description: "如何部署和配置 fe-pg，即作为 FE Observer 节点运行的 PostgreSQL 协议前端。"
keywords: ['postgresql', 'pg', 'fe-pg', 'observer', 'psql']
---

# fe-pg：PostgreSQL 协议前端

fe-pg 使 `psql`、pgJDBC、psycopg 和 SQLAlchemy 等 PostgreSQL 客户端可以连接 StarRocks。它是 FE 的一个模块（`fe-pg`），提供 PostgreSQL 线路协议监听器、PostgreSQL SQL 方言和 `pg_catalog` 层。PostgreSQL 语句会被编译为 StarRocks AST，并经过常规的分析器、优化器和调度器执行，因此 PostgreSQL 会话与 MySQL 会话共用审计日志、查询指标和连接数限制。

fe-pg 的 JAR 包随每个 FE 一起发布，但只有使用 PG 主类启动的节点才会打开 PostgreSQL 端口。该节点仍然通过 `query_port` 提供 MySQL 协议服务。

## 部署 PostgreSQL 节点

建议将 PG 节点部署为 Observer，使 PostgreSQL 负载不会影响 Leader 选举。也可以使用 Follower。

1. 在连接到 Leader 的任意 MySQL 会话中添加节点。`edit_log_port` 是该 FE 的 edit log 端口。

   ```sql
   ALTER SYSTEM ADD OBSERVER "<observer_host>:<edit_log_port>";
   ```

2. 可选：在新节点上创建 `conf/pg.conf`，参见[配置](#配置)。没有该文件时，所有配置项使用默认值。

3. 使用 PG 主类启动节点，并指向 Leader：

   ```bash
   STARROCKS_FE_MAIN_CLASS=com.starrocks.pg.StarRocksFE bin/start_fe.sh --helper "<leader_host>:<edit_log_port>" --daemon
   ```

   PG 主类接受与默认主类相同的选项。仍可使用 `bin/stop_fe.sh` 停止节点。

4. 确认节点已加入集群，然后连接：

   ```sql
   SHOW FRONTENDS;
   ```

   ```bash
   psql -h <observer_host> -p 5432 -U <starrocks_user>
   ```

其他所有 FE 使用同一构建和默认主类，因为 PG 会话转发的语句由 Leader 解析。PG 监听器在 FE 就绪（即已回放完元数据日志）之后才会启动。如果监听器无法启动（例如端口被占用），FE 会记录错误日志并继续提供 MySQL 服务。

## 配置

fe-pg 读取 `$STARROCKS_HOME` 下的 `conf/pg.conf`。格式与 `fe.conf` 相同，每行一个 `key = value`。文件不存在时全部使用默认值。这些配置项不在 `fe.conf` 中配置。生效的配置会在启动时写入 `fe.out` 和 FE 日志。

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `pg_port` | `5432` | PostgreSQL 监听端口。`-1` 表示禁用监听器。 |
| `pg_require_tls` | `true` | 对未使用 TLS 加密的连接，拒绝明文密码认证。 |
| `pg_ssl_cert` | 未设置 | TLS 使用的 PEM 证书文件。`pg_ssl_cert` 和 `pg_ssl_key` 均未设置时，fe-pg 复用 FE 的 SSL keystore。 |
| `pg_ssl_key` | 未设置 | TLS 使用的 PEM 私钥文件。 |
| `pg_io_threads` | `4` | 监听器的 I/O 工作线程数。 |
| `pg_server_version` | `18.4` | 作为 `server_version` 报告给客户端的版本字符串。 |
| `pg_portal_buffer_bytes` | `67108864`（64 MiB） | 客户端分批获取结果时，单个 portal 结果缓冲区的最大大小。 |
| `pg_max_statement_bytes` | `16777216`（16 MiB） | 单条语句的最大大小。 |
| `pg_catalog_cache_ttl_ms` | `5000` | 会话缓存 `pg_catalog` 列表的时间，单位为毫秒。 |
| `pg_catalog_max_rows` | `100000` | 单个 `pg_catalog` 关系返回的最大行数。 |

认证方式为对 StarRocks 用户的明文密码校验，因此请使用 TLS。连接数限制为 FE 全局限制，MySQL 会话和 PostgreSQL 会话合并计数。

## 监控指标

该节点在 FE 的 `/metrics` 接口上，除原有 FE 指标外，还提供以下指标：

| 指标 | 类型 | 说明 |
| --- | --- | --- |
| `pg_connections_current` | gauge | 当前打开的 PostgreSQL 连接数。 |
| `pg_connections_total` | counter | 自启动以来接受的 PostgreSQL 连接总数。 |
| `pg_startup_failures_total` | counter | 在会话启动前失败的连接数，例如 TLS 握手或登录失败。 |
| `pg_auth_failures_total` | counter | 被拒绝的 PostgreSQL 登录数。 |
| `pg_protocol_errors_total` | counter | 违反 PostgreSQL 协议、导致连接被关闭的消息数。 |
| `pg_cancel_requests_total` | counter | 收到的 PostgreSQL 取消请求数。 |
| `pg_adapter_rows_total` | counter | 从内部 MySQL 文本格式重新编码为 PostgreSQL 消息的结果行数。 |
| `pg_catalog_truncations_total` | counter | 因达到 `pg_catalog_max_rows` 行而被截断的 `pg_catalog` 关系数。该值持续增长表示客户端看到的目录列表不完整。 |

PostgreSQL 查询同样计入原有的查询指标和审计日志。

## JSON 函数

fe-pg 将 PostgreSQL 的 JSON 运算符和函数转换为 StarRocks 的 `JSON` 类型。`json` 和 `jsonb` 都映射为 `JSON`。

- 支持：带常量键或整数下标的 `->` 和 `->>`（负下标从末尾计数）、带常量路径的 `#>` 和 `#>>`、`json(b)_extract_path(_text)`、`?`、`?|`、`?&`、`@>`、`<@`、`json(b)_array_elements(_text)`（含 `WITH ORDINALITY`）、`json(b)_array_length`、`json(b)_each(_text)`、`json(b)_object_keys`、`json(b)_typeof`、带列定义列表的 `json(b)_to_record` 和 `json(b)_to_recordset`、标量的 `to_json(b)`、`json(b)_build_array`、`json(b)_agg` 和 `json(b)_object_agg`。另外，`date - date` 返回整数天数。
- `json(b)_to_record` 和 `json(b)_to_recordset` 转换为一个 `CAST(<json> AS STRUCT<...>)`，因此无论读取多少个字段，文档只解析一次。相比对同一文档多次使用 `->>`，建议使用这两个函数。`DECIMAL`、`DATE` 和 `TIMESTAMP` 字段先按文本读取，再在 STRUCT 之后转换。
- 与 PostgreSQL 的差异：
  - 路径中不支持包含双引号的键。
  - 用 `->` 读取的 JSON `null` 是 SQL `NULL`，其 `json(b)_typeof` 也是 `NULL`。`->>` 与 PostgreSQL 相同。
  - 对标量文档使用下标（`'5'::jsonb -> 0`）返回该标量，而 PostgreSQL 返回 `NULL`。
  - 对类型不符的文档使用 record、`json(b)_array_elements` 和 `json(b)_each`（record 的输入是标量，或 elements 的输入不是数组）时，返回 `NULL` 或无行，而 PostgreSQL 会报错。无法转换为列类型的字段为 `NULL`。
  - 键按大小写精确匹配。文档中同一个键出现两次时，取第一个值，而 PostgreSQL 保留最后一个。
  - `json(b)_typeof` 会把文本为 `null`、`true` 或数字的 JSON 字符串读作相应类型。
  - JSON 上的 `@>` 和 `<@` 匹配顶层键和数组；嵌套在对象内的对象必须相等，而不是子集。
  - `#>`、`?|` 和 `?&` 的路径和键列表必须是常量。不支持 `jsonb_set`、`jsonb_insert`、`jsonb_strip_nulls`、`jsonb || jsonb`、`jsonb - key`、`#-`、`JSON_VALUE`、`JSON_QUERY` 和 `JSON_EXISTS`。
  - SQL/JSON（PostgreSQL 16 和 17）：支持 `JSON_OBJECT`、`JSON_ARRAY`、`JSON_OBJECTAGG`、`JSON_ARRAYAGG`（`NULL` 或 `ABSENT ON NULL`、`RETURNING json`、`jsonb`、`text`）、`IS [NOT] JSON [VALUE | OBJECT | ARRAY | SCALAR]`、`JSON_EXISTS`、`JSON_VALUE` 和 `JSON_QUERY`。路径支持 `$`、成员名、非负下标和 `[*]`；过滤器、`last`、范围、方法、`PASSING` 变量、`WITH UNIQUE KEYS`、`ERROR ON EMPTY` 和 `ERROR ON ERROR`、`JSON_TABLE` 以及带 `CONDITIONAL WRAPPER` 的 `JSON_QUERY` 会被拒绝。`lax` 和 `strict` 路径的转换结果相同，因此 `lax` 不会展开数组。`JSON_OBJECT` 会把形如 JSON 对象或数组的字符串值作为 JSON 嵌入。对以大括号或中括号开头的文本使用 `IS JSON` 时，文本必须能被解析；对 `json` 列使用 `IS JSON` 时按其文本判断。
  - 另外映射了 PostgreSQL 16 到 18 的 `any_value`、`random(min, max)`、`to_bin` 和 `to_oct`（非负值）、`array_reverse`、`array_sort`（不带方向选项）和 `casefold`（等同于 `lower`）。不支持 `uuidv7` 和 `uuid_extract_timestamp`。
  - 不支持在横向 record 旁使用 `SELECT *`，也不支持在选择列表中使用 `json(b)_each`。

## 当前版本的限制

- 事务：`BEGIN`、`START TRANSACTION`、`COMMIT` 和 `ROLLBACK` 被当作空操作接受，并返回一条通知。实际遵循 StarRocks 的事务行为。
- 未指定精度的 `numeric` 映射为 `DECIMAL(38, 9)`。
- `timestamptz` 在转换为会话 `TimeZone` 后映射为 `DATETIME`，值会丢失时区偏移。
- 除以零不会返回 PostgreSQL 错误 `22012`，因为这需要修改 BE。
- 认证方式为基于 TLS 的明文密码。不支持 MD5 和 SCRAM-SHA-256，因为 StarRocks 不存储与之兼容的密码哈希。
- 标量类型的数组以文本格式的 PostgreSQL 数组返回。不支持二进制格式的数组，`MAP` 或 `STRUCT` 的数组以文本返回。
- 游标只能向前移动。不支持 `SCROLL` 以及向后的 `FETCH` 或 `MOVE`。
- 不支持：`uuid`、`bytea`、范围类型和用户自定义类型；`INSERT ... RETURNING`、临时表、`LEFT JOIN LATERAL`、`COPY`、`LISTEN` 和 `NOTIFY`、逻辑复制、存储过程和触发器。
- 不带限定符的名称只在当前数据库和 `pg_catalog` 中解析。不支持包含多个用户 schema 的 `search_path`。
