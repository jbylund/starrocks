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
| `pg_server_version` | `14.0` | 作为 `server_version` 报告给客户端的版本字符串。 |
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
