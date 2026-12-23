# 03 · Phase 3：LangChain4j 教育视频学习 Agent、跨集 Hybrid RAG 与按需视觉看图

**目标**：将 `analysis` 域升级为真正具备工程壁垒的 **视频原生学习 Agent（`study` 域）**，把你前端已做好的「多视频工作区」正式落库，让 **LangChain4j** 的每个核心组件（`AiServices`、`@Tool`、Hybrid RAG、`ChatMemoryStore`、SSE 流式、Guardrails、`ChatModelListener`）都解决考研/考公网课里的真实痛点。

---

## 1. Phase 3 架构图

### 1.1 离线索引与在线 Agentic Hybrid RAG 架构

```mermaid
flowchart TB
    subgraph Offline["离线时间轴索引管线 (MediaIndexWorker · RabbitMQ 驱动)"]
        Seg["读取 media_transcript_segment (带 start_ms/end_ms)"]
        Chunker["TemporalSemanticChunker (45-90s 滑窗 + 15s 重叠, 句子边界切分)"]
        Emb["SiliconFlow EmbeddingModel (BAAI/bge-m3 · 1024维)"]
        VecStore[("Redis Stack RediSearch Index: idx:course_chunks")]
        Seg --> Chunker --> Emb --> VecStore
    end

    subgraph Online["在线学习 Agent (LangChain4j AiServices)"]
        SSE["StudyAgentController (POST /threads/{id}/ask -> SSE)"]
        InG["InputGuardrail (注入检测 + 租户/工作区校验)"]
        Mem["HybridChatMemoryStore (Redis 热窗 + MySQL 持久化 + 滚动摘要)"]
        Tutor["StudyTutorAgent (StreamingChatModel · DeepSeek-V3.2)"]
        OutG["OutputGuardrail (时间戳区间越界校验 & 引用落库)"]
        Metrics["TokenCostChatModelListener (Micrometer + ai_token_usage)"]

        SSE --> InG --> Tutor --> OutG --> SSE
        Tutor <--> Mem
        Tutor -.每次模型调用.-> Metrics
    end

    subgraph Tools["LangChain4j @Tool 工具箱 (每请求绑定 Scoped Context)"]
        T1["searchCourseSegments: Redis 向量 + BM25 + RRF + BGE-Reranker"]
        T2["fetchNeighborContext: 向前后展开 ±60s 原字幕"]
        T3["inspectVideoFrame: FFmpeg 精准抽帧 -> MinIO -> Qwen3-VL 读公式/PPT"]
        T4["lookupWikiCards: 查当前工作区已有 Wiki 卡片与易错记录"]
        T5["proposeStudyArtifact: 生成卡片/笔记草稿推送给用户确认"]
    end

    Tutor --> T1 & T2 & T3 & T4 & T5
    T1 --> VecStore
    T2 --> DB[("MySQL")]
    T3 --> FF["FFmpeg + Qwen3-VL + media_frame_caption 缓存"]
    T4 --> DB
```

### 1.2 「按需视觉看图」与 SSE 实时思考流时序

```mermaid
sequenceDiagram
    actor U as 考生 (前端 AnalysisPage)
    participant C as StudyAgentController (SseEmitter)
    participant A as StudyTutorAgent (LangChain4j)
    participant T1 as @Tool searchCourseSegments
    participant T3 as @Tool inspectVideoFrame
    participant G as OutputGuardrail

    U->>C: POST /api/study/threads/{id}/ask ("第2讲的拉格朗日中值定理变形公式怎么推的？")
    C->>A: chat(threadId, userQuestion)
    A-->>C: event: tool_start {"tool":"searchCourseSegments","query":"拉格朗日中值定理 变形公式"}
    C-->>U: SSE 展示「正在跨 6 节课程检索相关片段…」
    A->>T1: Hybrid Search (ownerId + workspaceMediaIds)
    T1-->>A: 命中 [media_02, 14:15-15:02] "大家看黑板右边这个变形..."

    A-->>C: event: tool_start {"tool":"inspectVideoFrame","media":"第2讲","time":"14:35"}
    C-->>U: SSE 展示「字幕提及板书公式，正在截取 14:35 画面识别…」
    A->>T3: inspectVideoFrame("med_02", 875000, "提取黑板右侧拉格朗日中值定理变形公式")
    T3-->>A: 命中缓存或调用 FFmpeg + Qwen3-VL -> 返回 LaTeX 与推导步骤

    loop Token Streaming
        A-->>C: event: token {"delta":"..."}
        C-->>U: 打字机流式渲染 + LaTeX 公式
    end

    A->>G: 校验所有 citations(mediaId, startMs, endMs) 合法性
    G-->>C: event: citations [{"mediaId":"med_02","startMs":855000,"endMs":902000,...}]
    C-->>U: 渲染可点击时间码卡片 + 「一键转笔记/存Wiki」按钮
```

---

## 2. 数据库变更：`V15__create_study_workspace_and_agent.sql`

```sql
CREATE TABLE `study_workspace` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `workspace_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `name` VARCHAR(120) NOT NULL,
  `exam_category` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'GENERAL',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_study_workspace_uid` (`workspace_uid`),
  KEY `ix_study_workspace_owner` (`owner_id`, `updated_at` DESC),
  CONSTRAINT `ck_study_workspace_cat` CHECK (`exam_category` IN ('KAOYAN','KAOGONG','COURSE','GENERAL'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `study_workspace_media` (
  `workspace_id` BIGINT UNSIGNED NOT NULL,
  `media_id` BIGINT UNSIGNED NOT NULL,
  `sort_order` INT UNSIGNED NOT NULL DEFAULT 0,
  `added_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`workspace_id`, `media_id`),
  CONSTRAINT `fk_swm_workspace` FOREIGN KEY (`workspace_id`) REFERENCES `study_workspace` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_swm_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `study_thread` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `thread_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `workspace_id` BIGINT UNSIGNED NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `title` VARCHAR(200) NOT NULL,
  `model` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `memory_summary` TEXT NULL COMMENT '超长对话滚动压缩摘要',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_study_thread_uid` (`thread_uid`),
  KEY `ix_study_thread_ws` (`workspace_id`, `updated_at` DESC),
  CONSTRAINT `fk_study_thread_ws` FOREIGN KEY (`workspace_id`) REFERENCES `study_workspace` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `study_message` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `thread_id` BIGINT UNSIGNED NOT NULL,
  `role` VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `content` LONGTEXT NOT NULL,
  `tool_trace_json` JSON NULL COMMENT '记录工具调用轨迹用于前端回放',
  `citations_json` JSON NULL COMMENT '[{mediaId, startMs, endMs, quote, frameKey}]',
  `input_tokens` INT UNSIGNED NULL,
  `output_tokens` INT UNSIGNED NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `ix_study_msg_thread` (`thread_id`, `id`),
  CONSTRAINT `fk_study_msg_thread` FOREIGN KEY (`thread_id`) REFERENCES `study_thread` (`id`) ON DELETE CASCADE,
  CONSTRAINT `ck_study_msg_role` CHECK (`role` IN ('USER','ASSISTANT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `media_frame_caption` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `media_id` BIGINT UNSIGNED NOT NULL,
  `bucket_sec` INT UNSIGNED NOT NULL COMMENT '按 5 秒对齐的时间桶，提高命中率',
  `vlm_model` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `frame_object_key` VARCHAR(512) NOT NULL,
  `caption_text` TEXT NOT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_frame_caption_bucket` (`media_id`, `bucket_sec`, `vlm_model`),
  CONSTRAINT `fk_frame_caption_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `ai_token_usage` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `scene` VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'AGENT_QA/VLM_FRAME/WIKI_EXTRACT/EMBED/TTS',
  `model` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `input_tokens` INT UNSIGNED NOT NULL DEFAULT 0,
  `output_tokens` INT UNSIGNED NOT NULL DEFAULT 0,
  `latency_ms` INT UNSIGNED NOT NULL DEFAULT 0,
  `trace_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `ix_token_usage_owner_day` (`owner_id`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
```

---

## 3. LangChain4j 核心模块设计

### 3.1 依赖与显式配置（适配 Spring Boot 4.1.3）

> [!WARNING]
> Spring Boot 4.1.3 较新，避免直接依赖老版本 `langchain4j-spring-boot-starter` 引发自动配置冲突。直接引入 **纯核心模块** 并用 `@Configuration` 显式声明 Bean，最稳且可控：
> - `dev.langchain4j:langchain4j`（`AiServices`, `ChatMemory`, `RAG`, `Guardrails`）
> - `dev.langchain4j:langchain4j-open-ai`（对接 SiliconFlow Chat / StreamingChat / Embedding）
> - `dev.langchain4j:langchain4j-community-redis`（对接 Redis Stack `RediSearch`）

### 3.2 时间轴语义切片 & Redis Stack Hybrid RAG

1. **切片规则（`TemporalSemanticChunker`）**：
   - 输入：`media_transcript_segment`（已按 `seq_no` 排序）。
   - 合并相邻字幕段，目标每块 **350~500 字（约 45~90 秒）**，相邻块保留 **15 秒重叠**，绝不截断句子。
   - 每条 `TextSegment` 附带元数据：`owner_id`、`media_id`、`media_name`、`start_ms`、`end_ms`、`seq_start`、`seq_end`。
2. **双路混合检索 + 精排（`CourseHybridRetriever`）**：
   - **安全过滤前置**：RediSearch 预过滤 `@owner_id:{...} @media_id:{m1|m2|...}`，**数据库引擎层保证多租户与跨工作区零越权**。
   - **Query Rewrite**：结合最近 3 轮 `study_message` 消解代词（如“这里老师为什么约掉了 x”→“第 2 讲 14:35 拉格朗日中值定理推导中约去 x 的条件”）。
   - **路 1（向量召回）**：`BAAI/bge-m3` Top-12。
   - **路 2（BM25 全文召回）**：RediSearch `TEXT` 字段精准召回法条号、公式名、真题年份 Top-12。
   - **RRF 融合 + 精排**：Reciprocal Rank Fusion（`k=60`）合并去重后，送入 SiliconFlow `BAAI/bge-reranker-v2-m3`（实现 LangChain4j `ScoringModel`）保留 Top-5。

### 3.3 五大视频原生 `@Tool` 设计（核心差异化亮点）

每次请求创建一个带 `(ownerId, workspaceId, allowedMediaIds)` 作用域的 `StudyAgentTools` 实例传给 `AiServices`，模型永远无法通过参数篡改越权访问他人视频：

| Tool 方法 | 作用 | 触发时机与防呆设计 |
| :--- | :--- | :--- |
| `searchCourseSegments(query, mediaIdOptional)` | 跨工作区多视频混合检索 | Agent 回答课程问题时优先调用，返回带 `[mediaId, startMs-endMs]` 的精排证据 |
| `fetchNeighborContext(mediaId, centerMs, windowSeconds)` | 向上下展开完整讲题上下文 | 命中片段被截断时调用，`windowSeconds` 硬限制 `<= 120` |
| `inspectVideoFrame(mediaId, timestampMs, question)` | **按需视觉看图（多模态分级路由）** | 字幕出现“看屏幕/公式/图表/例题”或用户问画面细节时调用；时间按 **5 秒分桶**（`bucketSec = (timestampMs / 1000 / 5) * 5`），先查 `media_frame_caption` 缓存，未命中时经 `VideoInspectionPort` 分级路由处理；单轮提问硬限最多调用 **3 次** 防死循环 |
| `lookupWikiCards(keyword)` | 查询当前工作区已沉淀的 Wiki 卡片与错题计数 | 让 Agent 结合用户既往笔记与高频错题给出针对性讲解 |
| `proposeStudyArtifact(type, title, bodyMd, anchorsJson)` | 输出结构化「Wiki 卡片 / 学习笔记」草稿 | **不直接写库**，通过 SSE `artifact_draft` 事件推送给前端展示“确认存入”卡片（Human-in-the-loop） |

#### 多模态分级路由（`VideoInspectionPort` 策略抽象）

为兼顾**普惠成本**与**原生视频旗舰模型（如 GPT-6.3 Astra / Gemini / Qwen-Omni）的演进能力**，`inspectVideoFrame` 底层抽成策略接口 `VideoInspectionPort`，通过路由器按场景自动分流：

```mermaid
flowchart LR
    Tool["@Tool inspectVideoFrame (mediaId, timestampMs, mode)"] --> Cache{"查 media_frame_caption 5秒桶缓存"}
    Cache -->|命中| Ret["直接返回缓存结果 (0 视觉 Token)"]
    Cache -->|未命中| Router{"VideoInspectionRouter 分级路由"}
    Router -->|默认 95% 场景: 静止PPT/公式/板书| Cheap["FfmpegVlmInspectionAdapter (FFmpeg 抽 1-2 帧 -> Qwen3-VL)"]
    Router -->|旗舰精查: 动态演示/无字幕实操/连续推导| Flagship["NativeVideoInspectionAdapter (截取 30-60s 片段 -> GPT-6.3 Astra / 原生视频模型)"]
    Cheap & Flagship --> Save["写入 MinIO + media_frame_caption 持久化复用"] --> Ret
```

- **路由开关与降级**：通过 `vedioai.study.visual.routing-mode=ffmpeg_vlm|hybrid|native_video` 控制；未配置旗舰模型 Key 或触发日配额上限时自动降级到 `FfmpegVlmInspectionAdapter`，避免单一厂商锁定并锁死成本上限。

### 3.4 记忆压缩、双护栏与 Token 成本可观测

1. **分层记忆（`HybridChatMemoryStore`）**：
   - 最近 8 轮原始消息放 Redis + MySQL；超过阈值（如 6000 tokens）时，异步用轻量模型（如 `Qwen3-14B`）滚动压缩早期历史到 `study_thread.memory_summary`，既不丢上下文，又锁死每轮输入 Token 上限。
2. **双护栏**：
   - **输入护栏**：对检索回来的字幕段落包裹 `<untrusted_transcript>` 边界，系统提示词明确声明忽略字幕中的任何指令；
   - **输出护栏**：解析回答中的引用 `[mediaId, startMs, endMs]`，校验 `mediaId ∈ workspace` 且 `0 <= startMs <= endMs <= media.durationMs`，不合法的自动剔除并打点 `vedioai.guardrail.citation_rejected`。
3. **Token 计量与配额（`TokenCostChatModelListener`）**：
   - 实现 LangChain4j `ChatModelListener`，在 `onResponse` 中读取 `TokenUsage`，记录 Micrometer 指标 `vedioai.ai.tokens{scene,model,type=input|output}`、写 `ai_token_usage` 表，并扣减 Redis 日配额 `quota:tokens:{ownerId}:{yyyyMMdd}`。

---

## 4. 新增 REST & SSE 接口契约（直接对接前端 `AnalysisPage.vue`）

| 方法与路径 | 说明 |
| :--- | :--- |
| `GET / POST /api/study/workspaces` | 列出 / 创建多视频学习工作区（替换前端 `localStorage`） |
| `PUT / DELETE /api/study/workspaces/{workspaceId}` | 增删工作区挂载视频、改名、删除工作区 |
| `GET / POST /api/study/workspaces/{workspaceId}/threads` | 获取工作区下对话列表 / 创建新对话 |
| `GET /api/study/threads/{threadId}` | 获取完整多轮消息、工具调用轨迹与引用 |
| `POST /api/study/threads/{threadId}/ask` | **SSE 流式问答**（`text/event-stream`），推送 `tool_start / tool_done / token / citations / artifact_draft / done` |
| `GET /api/study/usage/summary` | 查询当前用户今日/近 7 日 Token 与识图消耗 |

> 旧的 `/api/analysis` 接口保持兼容不破坏，老集成测试 `AnalysisFlowIT` 继续全绿。

---

## 5. Phase 3 验收清单

- [ ] 上传 2~3 节含公式/PPT 的网课视频并加入同一 `study_workspace`，确认 Redis Stack 索引写入成功。
- [ ] 提问涉及跨集知识点的问题，验证 Hybrid RAG 召回两节课的准确时间码，点击证据精准跳转对应视频秒数。
- [ ] 提问板书/公式细节，验证 SSE 实时显示 `inspectVideoFrame` 工具调用，第二次问同时间段 100% 命中 `media_frame_caption` 缓存。
- [ ] 多租户隔离测试：用户 B 无法在任何检索或 `@Tool` 中访问用户 A 的视频切片或帧图。
