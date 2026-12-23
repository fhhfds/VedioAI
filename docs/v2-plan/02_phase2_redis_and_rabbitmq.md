# 02 · Phase 2：Redis 高并发治理与 RabbitMQ 全链路异步解耦

**目标**：接入 **Redis Stack** 与 **RabbitMQ**，彻底消除高频已登录接口的 MySQL 写锁竞争、补齐全站防刷与幂等能力、为热点视频与报告提供防穿透/防击穿缓存，并将所有长耗时任务升级为 **Outbox + RabbitMQ + 指数退避死信队列** 异步驱动。

---

## 1. Phase 2 架构图

### 1.1 Redis 高并发防护与多级缓存架构

```mermaid
flowchart TB
    Req["HTTP 请求"] --> RL["RateLimitInterceptor (Redis ZSET + Lua 滑动窗口)"]
    RL -->|超限| R429["429 RATE_LIMITED (带 Retry-After)"]
    RL -->|放行| AuthF["ActiveSessionFilter"]

    subgraph AuthCache["鉴权减压 (消除每次请求写 MySQL 行锁)"]
        AuthF --> SGRead["1. 查 Redis: sg:{userId}:{sessionUid}"]
        SGRead -->|未命中| DBRead["回源查 auth_session_guard + auth_user 并写 Redis (TTL 60s)"]
        SGRead -->|命中| Active["校验 status=ACTIVE & authVersion 一致"]
        Active --> Throttle["2. 写节流: SET sg:seen:{guardId} 1 NX EX 60"]
        Throttle -->|仅每 60s 命中一次| AsyncFlush["加入 Redis Dirty Set -> 后台批量回写 last_seen_at"]
    end

    Active --> Idem["IdempotencyAspect (写接口 Idempotency-Key Redis+Lua 状态机)"]
    Idem --> Biz["业务 Controller / Service"]

    subgraph HotCache["热点视频详情 & 分析报告缓存"]
        Biz --> CacheGet["查 Redis (LogicalExpireWrapper)"]
        CacheGet -->|空值哨兵 __NULL__| NullRet["直接返回 404 (防缓存穿透)"]
        CacheGet -->|逻辑未过期| FastRet["直接返回 JSON"]
        CacheGet -->|逻辑已过期| TryLock["SET lock:rebuild:{key} NX EX 15"]
        TryLock -->|抢锁成功| AsyncRebuild["异步线程池查 MySQL 重建缓存"]
        TryLock -->|抢锁失败| StaleRet["立即返回旧值 (防缓存击穿/雪崩)"]
        AsyncRebuild --> StaleRet
    end
```

### 1.2 Transactional Outbox + RabbitMQ 阶梯退避重试拓扑

```mermaid
flowchart LR
    API["业务 API (上传完成/分析/高光/听背/Wiki/发布)"] -->|同一本地事务| DB[("MySQL: 业务任务表 + mq_outbox")]
    API -.响应时间 < 50ms.-> Client["返回 202 Accepted"]

    Relay["OutboxRelay (afterCommit 即时发送 + 定时兜底扫描)"] -->|Publisher Confirms| Ex(("vedioai.jobs.exchange (Direct)"))

    Ex -->|rk: media.ingest| Q1["q.media.ingest"]
    Ex -->|rk: ai.analysis| Q2["q.ai.analysis"]
    Ex -->|rk: ai.wiki| Q3["q.ai.wiki"]
    Ex -->|rk: media.export| Q4["q.media.export (高光导出/听背渲染)"]
    Ex -->|rk: publish.batch| Q5["q.publish.batch"]

    Q1 & Q2 & Q3 & Q4 & Q5 --> Consumer["Worker 消费者 (Manual ACK + fence_token 幂等)"]

    Consumer -->|成功| Ack["basicAck"]
    Consumer -->|可重试异常 attempt=1| R1["q.retry.10s (TTL=10s -> DLX 回到主交换机)"]
    Consumer -->|attempt=2| R2["q.retry.60s (TTL=60s -> DLX 回到主交换机)"]
    Consumer -->|attempt=3| R3["q.retry.300s (TTL=300s -> DLX 回到主交换机)"]
    Consumer -->|超过上限 / 不可重试业务错| DLQ["q.jobs.dlq (死信队列 + 告警落库)"]
```

---

## 2. 数据库变更：`V14__create_mq_outbox.sql`

> [!TIP]
> **为什么需要 `mq_outbox`？**
> 直接在事务里 `rabbitTemplate.convertAndSend()` 存在“DB 事务回滚但消息已发出”或“DB 已提交但进程崩溃消息丢失”的双写不一致问题。Transactional Outbox 保证 **At-Least-Once 投递**，再配合消费端已有的 `fence_token` 与状态机实现 **端到端 Exactly-Once 业务效果**。

```sql
CREATE TABLE `mq_outbox` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `event_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `exchange_name` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `routing_key` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `payload_json` JSON NOT NULL,
  `status` VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING',
  `attempt_no` INT UNSIGNED NOT NULL DEFAULT 0,
  `next_run_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `last_error` VARCHAR(512) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `sent_at` DATETIME(3) NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_mq_outbox_uid` (`event_uid`),
  KEY `ix_mq_outbox_pending` (`status`, `next_run_at`, `id`),
  CONSTRAINT `ck_mq_outbox_status` CHECK (`status` IN ('PENDING','SENT','DEAD'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
```

---

## 3. Redis 模块详细设计

### 3.1 滑动窗口限流（Redis ZSET + Lua 原子脚本）

新增 `@RateLimit(scope, windowSeconds, maxRequests, keyBy)` 注解与拦截器，**替换原本未启用的 `auth_rate_bucket` MySQL 方案**：

- **限流策略矩阵**：
  - `LOGIN_IP`：60s / 20 次；`LOGIN_EMAIL`：300s / 10 次
  - `OTP_SEND`（注册/重置验证码）：60s / 1 次、3600s / 5 次
  - `UPLOAD_INIT`：60s / 10 次
  - `AI_ASK` / `AI_ANALYSIS` / `TTS_PREVIEW`：60s / 15 次（防止恶意刷爆 SiliconFlow 余额）
- **核心 Lua 脚本（原子保证无竞态）**：
  ```lua
  -- KEYS[1]: rl:{scope}:{subject}
  -- ARGV[1]: nowMs, ARGV[2]: windowMs, ARGV[3]: limit, ARGV[4]: requestId
  local now = tonumber(ARGV[1])
  local window = tonumber(ARGV[2])
  local limit = tonumber(ARGV[3])
  redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, now - window)
  local count = redis.call('ZCARD', KEYS[1])
  if count >= limit then
      local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
      local retryAfterMs = (tonumber(oldest[2]) + window) - now
      return {0, count, math.max(1, retryAfterMs)}
  end
  redis.call('ZADD', KEYS[1], now, ARGV[4])
  redis.call('PEXPIRE', KEYS[1], window + 1000)
  return {1, count + 1, 0}
  ```
- **降级策略**：Redis 短暂不可用时，安全敏感接口（登录/OTP）按配置 Fail-Closed 或降级本地令牌桶，普通查询接口 Fail-Open 并打告警指标 `vedioai.ratelimit.fallback`。

### 3.2 统一 `Idempotency-Key` 幂等防重（Redis + Lua）

将原本仅在上传初始化手写的 MySQL 幂等，抽成通用 `@Idempotent(operation, ttlSeconds = 600)` 切面，覆盖 **上传初始化、发起分析、发起高光导出、发起听背渲染、发起 Wiki 抽取、发起发布批次**：

1. **Key 结构**：`idem:{ownerId}:{operation}:{idempotencyKey}`
2. **状态机（Lua 原子切换）**：
   - 不存在 → 写入 `{state: "PROCESSING", reqHash: sha256(body)}`（TTL 60s），放行执行；
   - 存在且 `reqHash` 不一致 → 返回 `409 IDEMPOTENCY_KEY_CONFLICT`；
   - 存在且 `state == "PROCESSING"` → 返回 `409 REQUEST_IN_PROGRESS`（提示客户端稍后重试）；
   - 存在且 `state == "COMPLETED"` → 直接返回缓存的响应快照（状态码 + JSON Body，TTL 10min）。
3. **异常回滚**：业务抛出非预期异常（5xx）时删除 `PROCESSING` 键允许安全重试。

### 3.3 鉴权减压：消除 `SessionGuardService` 高频写锁竞争

当前 `ActiveSessionFilter` 每次已登录请求都会查库并高频执行 `UPDATE auth_session_guard SET last_seen_at = ...`。改造方案：

1. **读路径（Redis 缓存）**：
   - Key：`sg:v1:{userId}:{sessionUid}`，存 `{guardId, sessionIdSha256, authVersion, userStatus, guardStatus, absoluteExpiresAt}`，TTL `60s`（加 0~10s 随机抖动防雪崩）。
   - 未命中时查 MySQL 一次并回填 Redis；命中后纯内存校验 `sessionIdSha256`、`authVersion`、`status == ACTIVE`、`now < absoluteExpiresAt`。
2. **强一致主动失效（零安全妥协）**：
   - 当发生 **登出、撤销会话、修改密码、重置密码、管理员停用账号或改角色** 时，在数据库事务提交后立即 `DEL` 对应缓存键（全量吊销时递增 `sg:user_ver:{userId}` 版本号，单次 `INCR` 瞬间让该用户所有设备缓存失效！）。
3. **写路径节流（解决 InnoDB 行锁争用）**：
   - 校验通过后执行 `SET sg:seen:{guardId} {epochMs} NX EX 60`；
   - 仅返回 `OK` 时将 `guardId` 加入 Redis Hash `sg:dirty_seen`，由 `fastScheduler` 每 **15 秒** 批量 `batchUpdate` 回写一次 `auth_session_guard.last_seen_at`。
   - **效果**：同一用户并发发出 50 个前端请求（视频列表+详情+状态轮询+Range 播放票据），对 `auth_session_guard` 表的写操作从 **50 次降为 1 次**！

### 3.4 热点查询缓存（逻辑过期 + 空值缓存）

覆盖两个高频读接口：`MediaQueryService.detail(ownerId, mediaId)` 与 `AnalysisService.get(ownerId, analysisId)`（及 Phase 4 的 `WikiCard` 详情）：

- **防穿透**：数据库查无记录时写入空值哨兵 `__NULL__`（短 TTL **60s**）。
- **防击穿（逻辑过期）**：
  - Redis Value 存 `{"data": ..., "logicalExpireAt": epochMs}`，物理 TTL 设为逻辑过期时间的 3 倍（如逻辑 5min、物理 15min）。
  - 读到逻辑已过期时，尝试 `SET lock:cache:{key} 1 NX EX 15`；抢到锁的线程在 `aiIoExecutor` 异步刷新缓存，所有并发请求**立即返回旧数据而不阻塞打穿 MySQL**。
- **写操作主动失效**：素材状态变更（`PROBE_PENDING → READY`）、删除素材、分析完成/新增追问消息时，事务提交后主动删除对应 Redis Key（Cache-Aside）。

---

## 4. RabbitMQ 异步解耦详细设计

### 4.1 队列划分与资源隔离

| 队列名 | Routing Key | 监听容器并发 / Prefetch | 绑定业务 |
| :--- | :--- | :--- | :--- |
| `q.media.ingest` | `media.ingest` | `concurrency=1-2, prefetch=1` | `MediaIngestWorker`（MinIO 合并 + ffprobe） |
| `q.media.export` | `media.export` | `concurrency=1-2, prefetch=1` | `HighlightExportWorker`、`NarrationRenderWorker`（重 FFmpeg） |
| `q.ai.analysis` | `ai.analysis` | `concurrency=2-4, prefetch=1` | `AnalysisWorker`（ASR + 索引 + 报告） |
| `q.ai.generate` | `ai.generate` | `concurrency=2-4, prefetch=1` | `HighlightCandidateWorker`、`NarrationScriptWorker`、`WikiExtractWorker` |
| `q.publish.batch` | `publish.batch` | `concurrency=1-2, prefetch=2` | `PublishWorker` |
| `q.retry.10s / 60s / 300s` | `retry.10s / 60s / 300s` | 无消费者（纯 TTL 队列） | 到期通过 DLX 路由回 `vedioai.jobs.exchange` + 原 `routingKey` |
| `q.jobs.dlq` | `jobs.dlq` | 独立死信监控/人工重放 | 超过最大重试次数的任务，落告警日志 + 更新 DB 状态为 `FAILED` |

### 4.2 投递与消费端幂等闭环

1. **投递（Fast Path + Safety Net）**：
   - 业务 Service 创建任务时，在**同一个 MySQL 事务**里插入任务表（如 `analysis_run`）和 `mq_outbox`。
   - 注册 `TransactionSynchronization.afterCommit()`，事务一提交立即异步发往 RabbitMQ（保证接口耗时 **< 50ms** 且消息秒级触达）；若发送失败或进程宕机，`OutboxRelay` 每 5 秒补发 `PENDING` 记录。
2. **消费端幂等与重试**：
   - 消费者收到 `{jobType, jobId, attempt}` 后，通过数据库原子 `claimById(jobId)` 领取（仅当 `status='QUEUED'` 或 `lease_until < NOW()` 才递增 `fence_token` 并切 `RUNNING`）。若发现已被处理完成或已被其他实例领走，直接 `basicAck` 跳过。
   - **区分异常类型**：
     - 业务不可重试错误（如 `MEDIA_NOT_READY`、编码损坏、脚本为空）→ 直接标记 DB `FAILED` 并 `basicAck`（不浪费重试）；
     - 瞬时外部错误（AI 接口 429/502/超时、MinIO 网络抖动）→ 释放租约并按 `attempt` 发送到 `q.retry.10s → 60s → 300s`，最后仍失败则入 `q.jobs.dlq` 并标记 DB `FAILED`。
3. **平滑兼容开关**：保留 `vedioai.mq.enabled=true|false` 配置；开启时关闭旧的 3 秒轮询（仅保留每 5 分钟一次的低频租约超时巡检），关闭时无缝退回旧 DB 轮询，**保证现有全部集成测试零破坏**！

---

## 5. Phase 2 验收清单

- [ ] Docker Compose 启动 `redis-stack` + `rabbitmq` + `mysql` + `minio`，后端一键连通。
- [ ] Lua 滑动窗口限流单测 & 集成测试：第 `N+1` 次请求精确返回 `429` 和 `Retry-After`。
- [ ] 幂等防重并发测试：20 线程携带同一 `Idempotency-Key` 并发提交分析，数据库严格只有 **1 条** `analysis_run`。
- [ ] SessionGuard 失效测试：修改密码 / 撤销设备后，下一个请求 100% 立即返回 `401 SESSION_EXPIRED`。
- [ ] RabbitMQ 死信退避测试：注入模拟异常，观测消息依次经过 `q.retry.10s → q.retry.60s → q.jobs.dlq`，最终 DB 状态一致。
