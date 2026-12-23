# 00 · VedioAI 2.0 总体架构与分阶段研发路线图

> [!IMPORTANT]
> **基线说明**：本方案基于远程最新 `origin/main`（commit `b23dec6`，共 233 个 Java 主文件、Flyway `V1–V12`）设计。动手落代码前，建议先以 `origin/main` 为基线创建功能开发分支（如 `feat/v2-study-platform`），保持主干干净。

---

## 1. 产品定位升级（保留底座，聚焦考研 / 考公 / 网课深度学习）

本方案采取**方案 A**：**保留并盘活现有 8 个后端业务域**，在产品表达与 AI 能力上全面收口为面向**考研 / 考公 / 专业网课**的「智能视频学习与知识库平台」：

| 现有模块（`b23dec6`） | 2.0 定位升级 | 核心改造点 |
| :--- | :--- | :--- |
| `auth`（认证与会话） | 账号安全与多租户边界 | Redis 读缓存 + 写节流消除 `auth_session_guard` 写锁；Lua 滑动窗口限流落地 |
| `media`（素材库与播放） | 课程视频库 + **字幕真源** | MinIO 服务端 `composeObject` 合并 + 短 TTL 预签名直链；抽取独立 `media_transcript_segment` |
| `analysis`（单视频分析） | **多视频学习 Agent 工作台** | 引入 **LangChain4j**（`AiServices` + `@Tool` + Hybrid RAG + SSE + Guardrails）与按需 FFmpeg+VLM 看公式/PPT |
| **新增 `wiki` 域** | **课程 Wiki 知识卡片 & 笔记** | 概念/公式/易错点/例题 4 类结构化卡片、视频时间锚点、双向链接、向量去重合并、自测刷题 |
| `highlight`（高光打点） | **考点切片 / 真题精华** | 复用时间戳字幕真源；接入 RabbitMQ 与隔离线程池 |
| `narration`（AI 解说） | **通勤听背 / 考点精讲**（对标 NotebookLM） | 保留脚本/审批/TTS/混音底座；新增基于 Wiki 卡片生成 3~5 分钟纯音频（MP3）听背模式 + **TTS 并行内容寻址缓存** |
| `artifact`（成果库） | 统一学习成果归档 | 新增 `AUDIO_MP3`、`STUDY_NOTE_MD` 类型；补齐 `ArtifactCleanupWorker` 的 `fence_token` |
| `publish`（发布） | 学习包导出 / 本地归档（低优先级） | 接入 RabbitMQ 异步消费与隔离线程池，不做外部平台过度开发 |

---

## 2. 目标总体架构图

```mermaid
flowchart TB
    subgraph Client["前端与客户端 (Vue 3 + TypeScript)"]
        Web["VedioAI Web (素材库 · 学习Agent · 课程Wiki · 考点切片 · 通勤听背 · 成果库)"]
        Player["浏览器 HTML5 播放器 (直连 MinIO 预签名 Range)"]
    end

    subgraph Edge["HTTP 接入、安全与高并发防线"]
        Trace["TraceIdFilter (X-Request-Id + MDC 日志贯穿)"]
        Rate["Redis + Lua 滑动窗口限流 & Idempotency-Key 幂等"]
        Sec["SecurityFilterChain (JDBC Session + CSRF)"]
        Guard["ActiveSessionFilter (Redis SessionGuard 读缓存 + 写节流)"]
        Err["统一 GlobalExceptionHandler (含兜底 500 规范错误体)"]
    end

    subgraph Domain["Spring Boot 4.1.3 模块化单体业务域"]
        Auth["auth / admin"]
        Media["media (上传 · 合并 · 预签名播放 · ASR 字幕真源)"]
        Study["study / analysis (LangChain4j Agent · Hybrid RAG · SSE)"]
        Wiki["wiki (知识卡片 · 双向链接 · 去重合并 · 笔记 · 自测)"]
        HL["highlight (考点切片 · 版本 · 导出)"]
        Nar["narration (通勤听背 · 审批 · 并行 TTS 缓存 · 混音)"]
        Art["artifact (统一成果库 · 引用保留 · 清理)"]
        Pub["publish (导出批次 · 对账)"]
    end

    subgraph Async["异步解耦与隔离执行层"]
        Outbox["Transactional Outbox (mq_outbox)"]
        MQ[("RabbitMQ (直连交换机 + 10s/60s/300s 阶梯重试 + DLQ)")]
        P1["fastScheduler (邮件 · 清理 · Outbox 中继 · 写回刷盘)"]
        P2["ffmpegExecutor (重 CPU/IO 有界池 + Semaphore 并发控制)"]
        P3["aiIoExecutor (外部 LLM/VLM/ASR/TTS 并发 I/O 池)"]
        Lease["JobLeaseRenewer + MySQL fence_token 状态机"]
    end

    subgraph Infra["基础设施与模型服务"]
        MySQL[("MySQL 8 (Flyway V1-V16 业务真源 + 状态机)")]
        Redis[("Redis Stack (RediSearch 向量+BM25 · 限流 · 幂等 · 热点缓存)")]
        MinIO[("MinIO (composeObject 服务端合并 · 预签名直链 · TTS/关键帧缓存)")]
        FFmpeg["本地 FFmpeg / FFprobe (带尾部 stderr 诊断日志)"]
        AI["SiliconFlow (DeepSeek-V3.2 · Qwen3-VL · BGE-M3 · Reranker · ASR · TTS)"]
    end

    Web --> Trace --> Rate --> Sec --> Guard --> Domain
    Player -.Range 直链.-> MinIO
    Domain -.异常收敛.-> Err
    Domain --> MySQL
    Domain --> Redis
    Domain --> MinIO
    Domain --> Outbox --> MQ

    MQ --> P1 & P2 & P3
    P2 & P3 --> Lease --> MySQL
    P2 --> FFmpeg
    P2 --> MinIO
    P3 --> AI
    P3 --> Redis
    P3 --> MinIO
```

---

## 3. 教育场景端到端学习闭环

```mermaid
flowchart LR
    U["上传整套网课 MP4 (分片 SHA-256)"] --> M["MinIO composeObject 合并 + ffprobe 入库"]
    M --> ASR["异步 ASR 转写 (media_transcript_segment 一次提取全站复用)"]
    ASR --> IDX["时间轴切块 + BGE-M3 写入 Redis Stack"]

    IDX --> AGENT["LangChain4j 学习 Agent (跨集 Hybrid RAG + SSE)"]
    M -.板书/公式触发.-> VLM["@Tool inspectVideoFrame (FFmpeg 抽帧 + Qwen3-VL)"]
    VLM --> AGENT

    ASR --> WIKI["异步 WikiExtractor (抽取 4 类考点卡片 + 向量去重合并)"]
    AGENT -.一键沉淀.-> WIKI
    WIKI --> NOTE["学习笔记 (Markdown + 视频时间锚点) & 自测刷题"]
    NOTE -.错题掌握度反馈.-> AGENT

    WIKI --> POD["通勤听背 / 考点精讲 (并行 TTS 缓存 -> MP3 / 视频)"]
    ASR --> CLIP["考点切片打包 (highlight ZIP)"]
    POD & CLIP & NOTE --> ART["统一成果库 (Artifact)"]
```

---

## 4. 本地基础设施拓扑（单机 Docker Compose 即可跑全栈）

为了开发与压测完全可复现，新增根目录 `docker-compose.yml` 统一编排 4 个中间件（不额外引入独立向量数据库，使用 **Redis Stack** 一机两用）：

| 组件 | 推荐镜像 | 端口 | 职责 |
| :--- | :--- | :--- | :--- |
| MySQL 8 | `mysql:8.4` | `3307`（与现有测试配置对齐） | 业务真源、状态机、Spring Session、Outbox |
| Redis Stack | `redis/redis-stack:7.4.0-v3` | `6379` / `8001`（Insight） | 限流、幂等、热点缓存、SessionGuard 缓存、**RediSearch 向量+BM25** |
| RabbitMQ | `rabbitmq:3.13-management` | `5672` / `15672`（控制台） | 任务异步解耦、TTL+DLX 阶梯退避重试、死信观测 |
| MinIO | `minio/minio:latest` | `9000` / `9001`（控制台） | 分片服务端合并、预签名直链播放、TTS/关键帧/成果存储 |

---

## 5. 分阶段开发文档索引与时间规划

整套改造拆分为 **4 个开发阶段 + 1 套压测验证体系**，每个阶段都能独立编译、测试、交付可运行版本：

| 文档 | 阶段主题 | 涉及 Flyway 迁移 | 状态 | 建议工期 | 核心验收标准 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| [01_phase1_infra_storage_and_executors.md](./01_phase1_infra_storage_and_executors.md) | **Phase 1**：隔离线程池、稳定性修复、ASR 复用、TTS 并行内容寻址缓存、MinIO 服务端合并与预签名直链 | `V13__create_transcript_and_tts_cache.sql` | ✅ 已实现（`feat/v2-phase1-infra`） | 2 天 | 4 个重任务满载时邮件不饥饿；8 段 TTS 渲染显著提速且二次命中缓存；MinIO 合并与播放零应用机中转 |
| [02_phase2_redis_and_rabbitmq.md](./02_phase2_redis_and_rabbitmq.md) | **Phase 2**：Redis+Lua 限流/幂等/缓存/鉴权去写锁 + RabbitMQ Outbox 异步化与 DLX 指数退避重试 | `V14__create_mq_outbox.sql` | 待开发 | 2~3 天 | 异步提交接口 P99 < 50ms；高频已登录接口消除 `auth_session_guard` 每次写锁；模拟失败自动按 10s→60s→300s→DLQ 流转 |
| [03_phase3_langchain4j_study_agent.md](./03_phase3_langchain4j_study_agent.md) | **Phase 3**：LangChain4j 学习 Agent、多视频工作区落库、Redis Stack Hybrid RAG、多模态分级路由（`VideoInspectionPort`：默认 FFmpeg+VLM / 可选原生视频模型）与 SSE 流式 | `V15__create_study_workspace_and_agent.sql` | 待开发 | 3~4 天 | 3 节网课同工作区跨集问答；触发 `inspectVideoFrame` 自动识板书公式；SSE 实时推送工具步骤与校验后的时间码 |
| [04_phase4_course_wiki_and_commute_audio.md](./04_phase4_course_wiki_and_commute_audio.md) | **Phase 4**：课程 Wiki 知识卡片（4 类型+去重合并+双链）、Markdown 笔记、考点自测、通勤听背 MP3 升级 | `V16__create_wiki_note_and_quiz.sql` | 待开发 | 3~4 天 | 自动抽取并去重合并跨集考点卡片；对话一键转笔记/卡片；基于 Wiki 卡片生成 3 分钟通勤听背 MP3 |
| [05_benchmark_and_stress_test_plan.md](./05_benchmark_and_stress_test_plan.md) | **Phase 5**：6 大压测场景、`k6` 压测脚本、Prometheus 观测、A/B 对比指标表与面试深挖应答 | — | 待执行 | 1~2 天 | 产出真实可复现的 P99、QPS、带宽、耗时与 Token 成本对比数据，直接填入简历 |

---

## 6. 实施前需确认的 3 个决策点

1. **分支基线**：本地仓库 `main`（`44fbf40`）与远程强推后的 `origin/main`（`b23dec6`）已分叉，建议先备份本地旧分支并直接从 `origin/main` 切出新分支开发。
2. **依赖兼容验证**：当前后端使用 **Spring Boot 4.1.3 + Jackson 2.21.8 + Java 21**，引入 `langchain4j`、`spring-boot-starter-data-redis`、`spring-boot-starter-amqp` 时需在 Phase 1/2 优先验证与 Boot 4 的装配兼容性（避免 starter 自动装配冲突，优先使用官方纯核心包 + 显式 `@Configuration` Bean 装配）。
3. **压测用 AI Mock 开关**：压测「接口吞吐 / 队列异步 / 鉴权缓存 / TTS 并行加速」时，通过测试配置启用**带可控延迟的仿真 Provider**（例如模拟 TTS 每次 1.5s、LLM 每次 2s），既不烧真实 API 费用，又能准确测出并发框架和缓存的真实收益；Token 成本对比单独用 1 小时真实网课样本实测。
