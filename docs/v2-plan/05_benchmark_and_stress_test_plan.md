# 05 · 压测方案、指标采集体系与简历数据验证手册

**核心原则**：简历上写的每一个百分比和毫秒数，**必须来自同一台机器、同一套测试数据、改造前（Baseline）与改造后（Optimized）的真实 A/B 对照压测**。面试官追问“你的测试环境、并发数、瓶颈定位过程是什么”时，你能直接给出完整证据链。

---

## 1. 压测与可观测采集架构图

```mermaid
flowchart LR
    K6["k6 压测引擎 (6 套场景脚本 -> JSON/HTML 报告)"] --> API["VedioAI Server (Spring Boot 4.1.3)"]
    API --> Act["/actuator/prometheus (Micrometer 指标)"]
    API --> DB[("MySQL 8 (Performance Schema / Row Lock / QPS)")]
    API --> Redis[("Redis Stack (INFO stats / keyspace hits)")]
    API --> MQ[("RabbitMQ (Queue Depth / Ack Rate / DLQ)")]
    API --> MinIO[("MinIO (Bandwidth / composeObject 耗时)")]

    Act & DB & Redis & MQ --> Prom["Prometheus + Grafana (可选) / 采集脚本"]
    Prom --> Report["A/B 对比基准报告 (填入简历 [XX]%)"]
```

---

## 2. 压测环境规范与控制变量

开始前把环境固定下来并记录到压测报告头部（面试时直接报这套参数会显得非常专业）：

- **硬件记录**：例如 `4C 8G / 8C 16G`、JVM 参数 `-Xms1g -Xmx2g -XX:+UseG1GC`。
- **外部 AI 仿真开关（仅用于吞吐与并发压测）**：
  - 增加 Spring Profile `bench`（`vedioai.bench.mock-ai=true`）：让 Mock TTS 固定 sleep `1200ms`（模拟真实 SiliconFlow TTS 延迟）、Mock LLM 固定 sleep `1500ms`，**这样压测 100 并发时不花一分钱，且能精确测出异步化、并行缓存、线程池隔离的真实收益**。
  - **Token 成本对比（场景 6）** 单独用 **1 节真实 45~60 分钟考研/考公公开课视频** 跑真实 SiliconFlow API 统计真实 Token 账单。
- **预热要求**：每轮正式压测前跑 30 秒低并发预热（触发 JVM JIT 编译和数据库连接池初始化），再采集 2~3 分钟稳态数据。
- **开启 Prometheus 指标端点**（仅压测/内网环境）：引入 `micrometer-registry-prometheus`，暴露 `/actuator/prometheus`。

---

## 3. 六大核心压测场景（与简历逐条 1:1 对应）

### 场景 1：核心写接口异步化延迟对比（验证“压缩至 50ms 以内”）

- **对比对象**：
  - **Baseline**：同步或未剥离阻塞逻辑的提交路径（或开启 DB 轮询 + 同步等待）；
  - **Optimized**：Phase 2 `Transactional Outbox + RabbitMQ` 异步提交（`POST /api/analysis`、`POST /api/narrations/{id}/renders`、`POST /api/highlights/exports`）。
- **压测条件**：`50 VU` 持续 2 分钟，每请求携带唯一 `Idempotency-Key`（同时穿插 10% 重复 Key 测幂等）。
- **采集指标**：HTTP `P50 / P95 / P99` 响应时间、吞吐量（RPS）、错误率、RabbitMQ 入队速率。
- **预期简历落点**：`POST /api/analysis` 等重任务触发接口 P99 响应时间控制在 **30~50ms** 内。

### 场景 2：高频鉴权去写锁 + 热点读缓存（验证“消除行锁竞争，P99 降低 XX%”）

- **对比对象**：
  - **Baseline（`b23dec6` 现状）**：`ActiveSessionFilter` 每次请求查 `auth_session_guard` + 更新 `last_seen_at`；`GET /api/media/{id}` & `GET /api/analysis/{id}` 直查 MySQL。
  - **Optimized（Phase 2）**：Redis `SessionGuard` 读缓存 + 60s 写节流 + 热点接口逻辑过期缓存。
- **压测条件**：**同一批 20 个已登录热点账号**（重点模拟同一账号多页面/轮询并发，最容易触发 `auth_session_guard` 单行写锁！），阶梯升压 `50 → 100 → 200 VU`，持续 3 分钟。
- **关键观测 SQL（MySQL 侧必采！）**：
  ```sql
  -- 压测前后各查一次，取差值证明“消除行锁竞争”
  SHOW GLOBAL STATUS WHERE Variable_name IN (
    'Innodb_row_lock_waits',
    'Innodb_row_lock_time',
    'Innodb_row_lock_time_avg',
    'Questions',
    'Com_update',
    'Com_select'
  );
  ```
- **预期简历落点**：200 并发下接口 P99 延迟降幅（如降低 **65%~85%**）、QPS 提升倍数、`Innodb_row_lock_waits` 与 `Com_update` 接近归零。

### 场景 3：缓存穿透 / 击穿防护 + Lua 滑动窗口限流与幂等验证

- **子场景 3A（穿透测试）**：100 VU 高频请求不存在的随机 `mediaId`（如 `med_not_exist_{1..1000}`），对比有无空值缓存时的 MySQL QPS 变化。
- **子场景 3B（击穿测试）**：将热点分析报告逻辑过期时间调为 `5s`，150 VU 持续压测 60s，验证过期瞬间 MySQL 查询并发数被锁在 `<= 1`（无 P99 毛刺）。
- **子场景 3C（限流与幂等）**：
  - 同一 IP 在 60s 内发 50 次登录/AI 提问，验证精确放行阈值次、剩余全部 `429 RATE_LIMITED`；
  - 30 并发携带**完全相同的 `Idempotency-Key`** 同时调 `POST /api/analysis`，验证数据库严格只产生 **1 条** 记录。

### 场景 4：ASR 复用 + TTS 并行内容寻址缓存（验证“渲染耗时缩短 XX%”）

- **对比对象（以 10 段、总计 ~1500 字的考研考点听背脚本为例，Mock TTS 每段 1.2s）**：
  - **Baseline**：`b23dec6` 串行 `for` 循环调 TTS（预计 `10 × 1.2s = 12s+` + FFmpeg 混音）；
  - **Optimized-Cold（首次渲染，4 并发并行 TTS）**：预计 `ceil(10/4) × 1.2s ≈ 3.6s` + FFmpeg（**TTS 阶段缩短 ~70%**）；
  - **Optimized-Warm（修改其中 2 段文字后二次重渲染，8 段命中 `tts_audio_cache`）**：预计仅 2 段并行合成 `≈ 1.2s`（**TTS 阶段缩短 ~90%，TTS API 费用省 80%**）。
- **ASR 复用测试**：对同一 30 分钟视频连续做「分析 + 抽高光 + 生成听背脚本」，对比重复调 ASR 3 次 vs 复用 `media_transcript_segment` 1 次（**ASR 耗时与费用直降 66.7%**）。

### 场景 5：大文件服务端合并 & Range 播放应用机流量对比

- **测试样本**：准备 1 个 **500MB** MP4 文件（分为 63 片 × 8MB，可用 `ffmpeg -f lavfi -i testsrc2=...` 快速生成本地测试大视频）。
- **对比对象**：
  - **5A（上传合并）**：对比 `MinioFileStore` 旧版 `SequenceInputStream`（拉回 JVM 再上传）vs 新版 `composeObject` 服务端合并；记录合并耗时、应用容器网络收发字节（`docker stats` / `/proc/net/dev`）与 JVM 堆峰值。
  - **5B（50 并发 Range 播放）**：用 `k6` 模拟 50 个浏览器循环拉取 `Range: bytes=0-2097151`（每次 2MB）；对比 `TICKET_PROXY`（全部 100MB/s 过 Java 进程）vs `PRESIGNED_DIRECT`（Java 仅返回 300B 票据 JSON，视频流量直达 MinIO）。
- **预期简历落点**：应用服务器大文件吞吐带宽降低 **95%+**，500MB 合并耗时从数十秒降至 **1~2 秒**。

### 场景 6：隔离线程池防饥饿 + LangChain4j 按需视觉看图成本对比

- **6A（防饥饿验证）**：同时提交 4 个耗时 60 秒的 FFmpeg 渲染任务，10 秒后立即触发 20 次注册验证码发信。
  - **Baseline（4 线程共享调度池）**：邮件全部阻塞 60 秒直至 FFmpeg 结束（明显饥饿）。
  - **Optimized（`fastScheduler` + `ffmpegExecutor` 隔离）**：邮件在 **< 2 秒**内全部发出，P99 零抖动。
- **6B（按需视觉看图 Token 成本对比）**：
  - 选取 1 节 **45 分钟真实网课（如考研数学/行测资料分析）**：
    - 传统方案估算：每 10 秒抽 1 帧送 VLM = `270 帧 × ~1200 visual tokens ≈ 324,000 tokens`；
    - 本项目方案实测：10 轮真实提问（其中 3 轮触发 `inspectVideoFrame` 共抽 4 帧，第 2 次问到同公式命中 `media_frame_caption` 缓存）= 仅 **4 帧 × ~1200 ≈ 4,800 visual tokens** → **视觉 Token 成本降低 > 95%**！（真实数字直接从 `ai_token_usage` 表 SQL 汇总得出！）

---

## 4. `k6` 压测脚本骨架（场景 2：鉴权 + 热点查询示例）

后续执行压测时可直接放入 `scripts/bench/hot_read_auth.js`：

```javascript
import http from 'k6/http';
import { check, sleep } from 'k6';

export const options = {
  stages: [
    { duration: '30s', target: 50 },   // 预热
    { duration: '1m',  target: 100 },  // 中并发
    { duration: '2m',  target: 200 },  // 高并发峰值
    { duration: '30s', target: 0 },
  ],
  thresholds: {
    http_req_failed: ['rate<0.005'],
    http_req_duration: ['p(95)<80', 'p(99)<150'],
  },
};

const BASE = __ENV.BASE_URL || 'http://127.0.0.1:8080';
const COOKIE = __ENV.SESSION_COOKIE;   // 预先登录好的热点账号 Session Cookie
const MEDIA_ID = __ENV.MEDIA_ID;       // 热点视频 ID

export default function () {
  const params = {
    headers: { Cookie: COOKIE },
  };
  const res = http.get(`${BASE}/api/media/${MEDIA_ID}`, params);
  check(res, {
    'status is 200': (r) => r.status === 200,
    'has mediaId': (r) => r.body && r.body.includes(MEDIA_ID),
  });
  sleep(0.05);
}
```

运行命令示例：
```bash
k6 run --summary-export=bench-after-hot-read.json \
  -e BASE_URL=http://127.0.0.1:8080 \
  -e SESSION_COOKIE="VEDIOAI_SESSION=..." \
  -e MEDIA_ID="med_xxx" \
  scripts/bench/hot_read_auth.js
```

---

## 5. 压测结果记录表（跑完直接填，无缝回填简历）

| 压测项 | 并发 / 样本规格 | 改造前（Baseline） | 改造后（Optimized） | 实际提升 | 对应简历句 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| 异步任务提交接口 P99 | 50 VU, 2min | `___ ms` | `___ ms` | `-___%` | 接口响应压缩至 50ms 以内 |
| 热点视频/报告读取 + 鉴权 P99 | 200 VU, 20 账号 | `___ ms` | `___ ms` | `-___%` | 消除鉴权写锁，P99 降低 XX% |
| MySQL `Innodb_row_lock_waits` | 200 VU, 3min | `___ 次` | `___ 次` | `-___%` | 消除高频写锁竞争 |
| 10 段听背渲染（冷 / 热缓存） | 10 段 × 1.2s TTS | `___ s` | `___ s / ___ s` | `-___% / -___%` | 渲染耗时缩短 XX% |
| 500MB 合并耗时 & 应用机流量 | 63×8MB 分片 | `___ s / 1000MB` | `___ s / 0MB` | `-___%` | 消除应用服务器多倍流量瓶颈 |
| 4 个重任务下验证码发信延迟 | 4 FFmpeg + 20 邮件 | `___ s`（阻塞） | `___ s` | 零饥饿 | 防止长任务阻塞全站服务 |
| 45 分钟网课视觉 Token 消耗 | 10 轮真实提问 | `~324k tokens` | `___ tokens` | `-___%` | 按需看图降低 90%+ 视觉成本 |

---

## 6. 面试高频追问预案（提前想透，问不倒）

1. **Q：SessionGuard 缓存在 Redis 里，用户改密码或管理员禁用账号后，这 60 秒内还能继续请求吗？**
   - **答**：不会。所有安全状态变更（改密、登出、踢设备、禁用）在 DB 提交后主动 `INCR sg:user_ver:{userId}`，校验时比对版本号，实现**毫秒级强制吊销**；只对无安全风险的 `last_seen_at` 活跃时间做 60s 写节流。
2. **Q：预签名直链把 MinIO 地址直接给了浏览器，用户退出登录后链接在 3 分钟内岂不是还能播？**
   - **答**：这是典型的**吞吐与即时吊销的工程权衡**。大视频流走应用机代理会直接打满带宽，因此 MinIO 模式采用短 TTL（3 分钟）预签名直链，且到期时间严格取 `min(now+3min, session.absoluteExpiresAt)`；高敏感私有模式也可通过配置一键切回 `TICKET_PROXY`。
3. **Q：用了 RabbitMQ 为什么还要保留 MySQL `fence_token` 和 `JobLeaseRenewer`？**
   - **答**：RabbitMQ 本身只能保证 At-Least-Once 投递（网络抖动、消费者假死重投都会导致重复消费）；MySQL 状态机 + 单调递增 `fence_token` 是最终防线，确保哪怕同一任务被投递两次，旧执行者回写也会因 `WHERE fence_token = ?` 影响 0 行而被拒绝，彻底防止数据脑裂。
4. **Q：为什么不用把视频全量抽帧进向量库，而要做 LangChain4j `@Tool inspectVideoFrame`？**
   - **答**：网课里 80% 时间 PPT 画面静止或只有老师头像，全量抽帧跑 VLM 成本极高且噪音大；以带时间戳的 ASR 字幕做廉价主索引，只在 Agent 发现字幕出现公式/板书指代时再精准抽帧 + 按 5 秒桶缓存，兼顾了**准确率、延迟和 Token 成本**。
