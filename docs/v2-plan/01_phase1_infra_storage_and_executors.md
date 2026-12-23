# 01 · Phase 1：底层稳定性、隔离线程池、ASR/TTS 缓存与 MinIO 传输优化

**目标**：在不引入任何新中间件的前提下，先解决当前代码（`b23dec6`）里最致命的 **P0 稳定性隐患**、**算力重复消耗** 和 **大文件双倍中转带宽瓶颈**，同时产出第一批可用于简历的真实性能对比基线。

---

## 1. Phase 1 架构图

### 1.1 隔离线程池与并发防饥饿模型

当前 `application.properties` 中 `spring.task.scheduling.pool.size=4`，10 个 `@Scheduled` 任务共享 4 条线程。改造后彻底按 **轻量调度 / 重 CPU 转码 / 高 I/O AI 调用** 物理隔离：

```mermaid
flowchart TB
    subgraph Sched["触发入口 (轻调度层)"]
        FastSched["fastScheduler (2 threads): mail-dispatch · media-cleanup · artifact-cleanup"]
        DispatchSched["jobDispatcher (2 threads): 扫描/派发重任务 (Phase 2 替换为 RabbitMQ Listener)"]
    end

    subgraph Pools["执行隔离层 (Bounded ThreadPoolTaskExecutor)"]
        FFPool["ffmpegExecutor (core=2, max=2, queue=16) + Semaphore(2)"]
        AIPool["aiIoExecutor (core=4, max=8, queue=64) + 共享 HttpClient 连接池"]
    end

    subgraph Workers["重任务执行体"]
        Ingest["MediaIngestWorker (MinIO compose + ffprobe)"]
        HLExp["HighlightExportWorker (FFmpeg 切片 + zip)"]
        NarRen["NarrationRenderWorker (并行 TTS -> FFmpeg 混音)"]
        Ana["AnalysisWorker (ASR 字幕复用 + LLM)"]
        HLC["HighlightCandidateWorker (LLM)"]
        NarScr["NarrationScriptWorker (LLM)"]
        Pub["PublishWorker (Outbox 交付)"]
    end

    subgraph Guard["一致性与观测"]
        MDC["MDC traceId / jobId"]
        Stderr["BoundedStderrCapture (保留尾部 8KB)"]
        Lease["JobLeaseRenewer + fence_token"]
    end

    DispatchSched --> FFPool & AIPool
    FFPool --> Ingest & HLExp & NarRen
    AIPool --> Ana & HLC & NarScr & Pub
    NarRen -.子任务并行调用 TTS.-> AIPool
    FFPool & AIPool --> MDC & Lease
    FFPool --> Stderr
```

### 1.2 MinIO 服务端分片合并 + 预签名直链 + 并行 TTS 内容寻址缓存时序

```mermaid
sequenceDiagram
    actor C as 浏览器客户端
    participant API as VedioAI Server
    participant M as MinIO (S3)
    participant AI as SiliconFlow TTS

    Note over C,M: 1) 大文件上传与服务端合并 (消除 2x 应用机流量)
    C->>API: PUT /api/uploads/{id}/parts/{n} (带 X-Part-SHA256)
    API->>M: 流式校验 SHA-256 并写入 uploads/{id}/part-{n}
    C->>API: POST /api/uploads/{id}/complete
    API-->>C: 202 Accepted (mediaId, jobId)
    API->>M: composeObject(sources=parts, target=original) 服务端合并
    M-->>API: 合并完成 (0 字节经过 Java 堆与网卡)

    Note over C,M: 2) 短 TTL 预签名直链播放 (Range 流量直达 MinIO)
    C->>API: GET /api/media/{mediaId}/playback
    API->>API: 校验 Owner + SessionGuard + READY 状态
    API->>M: 生成 GET Presigned URL (TTL=3min)
    API-->>C: delivery=PRESIGNED_DIRECT, url=https://minio/...
    C->>M: GET Range: bytes=0-1048575 (直连 MinIO)

    Note over API,AI: 3) 并行 TTS 内容寻址缓存 (8 段并发合成)
    API->>API: 计算 key = sha256(model + voice + speed + text)
    par 并发 4 路检查与合成
        API->>M: 查 tts_audio_cache / MinIO
        alt 缓存命中
            M-->>API: 直接复用已合成音频 (0ms AI 耗时, 0 费用)
        else 缓存未命中
            API->>AI: 并行调用 SiliconFlow TTS
            AI-->>API: 返回 MP3
            API->>M: 写入 cache/tts/{sha256}.mp3 + 落库
        end
    end
```

---

## 2. 数据库变更：`V13__create_transcript_and_tts_cache.sql`

> [!NOTE]
> 核心原则：**ASR 字幕按 `media_id` 独立建表永久复用**，不再把无时间戳的扁平大文本冗余塞在每次 `analysis_run` 里；**TTS 音频按内容哈希去重缓存**，改一句话只重算那一段。

```sql
-- V13: 媒体时间戳字幕真源 + TTS 内容寻址缓存 + ArtifactCleanup 栅栏令牌

CREATE TABLE `media_transcript` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `media_id` BIGINT UNSIGNED NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `asr_model` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `language` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NULL,
  `status` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING',
  `full_text` MEDIUMTEXT NULL,
  `segment_count` INT UNSIGNED NOT NULL DEFAULT 0,
  `duration_ms` BIGINT UNSIGNED NULL,
  `failure_message` VARCHAR(512) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_media_transcript_media` (`media_id`),
  KEY `ix_media_transcript_owner` (`owner_id`, `status`),
  CONSTRAINT `fk_media_transcript_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT,
  CONSTRAINT `ck_media_transcript_status` CHECK (`status` IN ('PENDING','RUNNING','READY','FAILED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `media_transcript_segment` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `media_id` BIGINT UNSIGNED NOT NULL,
  `seq_no` INT UNSIGNED NOT NULL,
  `start_ms` BIGINT UNSIGNED NOT NULL,
  `end_ms` BIGINT UNSIGNED NOT NULL,
  `text` TEXT NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_transcript_seg_media_seq` (`media_id`, `seq_no`),
  KEY `ix_transcript_seg_time` (`media_id`, `start_ms`, `end_ms`),
  CONSTRAINT `fk_transcript_seg_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT,
  CONSTRAINT `ck_transcript_seg_time` CHECK (`start_ms` <= `end_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `tts_audio_cache` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `content_sha256` CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `tts_model` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `voice` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `speed` DECIMAL(4,2) NOT NULL,
  `object_key` VARCHAR(512) NOT NULL,
  `size_bytes` BIGINT UNSIGNED NOT NULL,
  `duration_ms` BIGINT UNSIGNED NULL,
  `hit_count` BIGINT UNSIGNED NOT NULL DEFAULT 0,
  `last_hit_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_tts_cache_hash` (`content_sha256`),
  KEY `ix_tts_cache_lru` (`last_hit_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 补齐 ArtifactCleanupWorker 缺失的 fence_token 并发保护
ALTER TABLE `artifact`
  ADD COLUMN `cleanup_fence_token` BIGINT UNSIGNED NOT NULL DEFAULT 0 AFTER `cleanup_attempt_no`;
```

---

## 3. 逐项详细开发设计

### 3.1 隔离线程池与工程止血（`common` 包）

| 改动点 | 目标文件（`origin/main`） | 具体实现细节 |
| :--- | :--- | :--- |
| **线程池配置** | 新增 `common/async/ExecutorConfig.java` | 定义 3 个显式 Bean：<br>1. `fastTaskScheduler`（`ThreadPoolTaskScheduler`, pool=2，专跑邮件/清理/Outbox）；<br>2. `ffmpegExecutor`（`ThreadPoolTaskExecutor`, core=2, max=2, queue=16, `CallerRunsPolicy` 或拒绝回退入队）；<br>3. `aiIoExecutor`（`ThreadPoolTaskExecutor`, core=4, max=8, queue=64，供 ASR/LLM/TTS 并行调用）。<br>所有 Executor 装配 `TaskDecorator` 透传 `MDC` 上下文。 |
| **共享 HttpClient** | 新增 `common/http/SharedHttpClientConfig.java` | 替换 5 个外部调用类里各自 `HttpClient.newBuilder()`，统一配置连接超时 10s、HTTP/2、自定义命名线程池，并记录外部调用耗时指标 `vedioai.external.http.duration`。 |
| **FFmpeg 诊断工具** | 新增 `common/media/ProcessRunner.java` | 封装 `ProcessBuilder` 执行逻辑：<br>- 异步消费合并后的 stderr 流，保留尾部 **8KB** 环形缓冲（防止管道缓冲区满导致死锁）；<br>- 超时强制 `destroyForcibly()` 并记录脱敏错误摘要；<br>- 接入 `Semaphore` 限制进程内 FFmpeg 最大并发数（可配 `vedioai.ffmpeg.max-concurrency=2`）。 |
| **MDC 全链路追踪** | 修改 `common/web/TraceIdFilter.java`、`common/async/WorkerRunner.java` | HTTP 请求进入时 `MDC.put("traceId", traceId)`，`finally` 清理；Worker 执行时写入 `MDC.put("traceId", worker + "-" + shortUuid)`。 |
| **修复 4 个历史缺陷** | `MailOutboxDispatcher.java`、`ArtifactRepository.java`、`GlobalExceptionHandler.java`、`pom.xml` | 1. `MailOutboxDispatcher` 异常时重新抛出给 `WorkerRunner`（让 Micrometer 正确计入 `error`）；<br>2. `ArtifactRepository.claimNext/markCleanupDone/markCleanupFailed` 补齐 `cleanup_fence_token` CAS 更新；<br>3. `GlobalExceptionHandler` 增加 `@ExceptionHandler(Exception.class)` 兜底返回规范 500 `ApiErrorResponse`；<br>4. `pom.xml` 移除未使用的 `mybatis-plus-spring-boot4-starter`。 |

### 3.2 时间戳级 ASR 字幕复用（`media` + `analysis`）

1. **升级 `AudioTranscriptionService`**：
   - 请求 SiliconFlow ASR 时追加表单字段 `response_format=verbose_json`（及 `timestamp_granularities[]=segment`，若上游模型不支持分段 JSON，自动降级为单段 `[0, durationMs]` 并标明精度，保持 100% 兼容）。
   - 提取结果封装为 `TranscriptResult(fullText, List<TranscriptSegment> segments)`。
2. **新增 `MediaTranscriptService`（位于 `media` 域，对外暴露只读查询）**：
   - `getOrTranscribe(mediaId)`：先查 `media_transcript`，若为 `READY` 直接返回缓存段落（**0 次 FFmpeg + 0 次 ASR**）；若不存在则原子占位 `RUNNING` 后执行抽音频+ASR，成功后批量写入 `media_transcript_segment`。
   - **顺带解耦模块边界**：`HighlightCandidateWorker` 和 `NarrationScriptWorker` 改为调用 `MediaTranscriptService`，不再直接用 SQL 查 `analysis_run` 表！

### 3.3 TTS 并行内容寻址缓存（`narration`）

1. **内容寻址键计算**：
   ```text
   contentSha256 = SHA-256(ttsModel + "|" + voice + "|" + format("%.2f", speed) + "|" + normalizedText)
   ```
2. **新增 `CachedNarrationTts`（装饰器模式包装 `SiliconFlowNarrationTts`）**：
   - 先查 `tts_audio_cache`，命中则从 `FileStore` 直接流式下载至临时文件，并递增 `hit_count` + 上报 Micrometer 指标 `vedioai.tts.cache{result=hit|miss}`。
   - 未命中则调用真实 TTS，上传至 MinIO `cache/tts/{sha256}.mp3`，`INSERT IGNORE` 写回 `tts_audio_cache`（处理并发同文本竞争）。
3. **并行合成改造（`NarrationRenderWorker.synthesize`）**：
   - 将原本的串行 `for` 循环改为在 `aiIoExecutor` 上提交 `CompletableFuture`，用 `Semaphore(4)` 控制单任务并发度（防止触发 SiliconFlow RPM 限流）；任意一段失败立即取消其余未开始任务。

### 3.4 MinIO 服务端合并与短 TTL 预签名直链（`media`）

1. **服务端分片合并（`MinioFileStore.storeOriginal`）**：
   - 现有实现把每个分片下载回 JVM 再 `SequenceInputStream` 上传回去（**2 倍流量 + 极高内存/句柄消耗**）。
   - 改造为使用 MinIO SDK `client.composeObject(ComposeObjectArgs)`，让 MinIO 在对象存储内部直接完成拼接。
   - **S3/MinIO 边界陷阱处理（面试必加分细节）**：S3 协议规定 `composeObject` 中除最后一片外，每个源分片必须 `>= 5 MiB`。
     - 在 `MediaProperties` 中保持默认 `chunkSizeBytes >= 5 * 1024 * 1024`（5MB/8MB）；
     - 若遇到极小分片（例如单测或自定义小分片 `< 5 MiB`），在 `MinioFileStore` 内自动检测 `partSize < 5MiB` 并降级为流式合并，保证测试与生产双向兼容！
   - **SHA-256 策略**：分片上传阶段已经对每个分片做过端到端 SHA-256 校验，合并后不再把几 GB 成品重新拉回 JVM 算全文哈希，改为记录分片哈希树根 `SHA-256(part0_sha256 + ... + partN_sha256)`（或读取 MinIO ETag），彻底实现**零字节回流应用服务器**！
2. **短 TTL 预签名直链播放（`MediaPlaybackService`）**：
   - 新增配置 `vedioai.media.playback-mode=auto|proxy|presigned`（MinIO 模式下默认 `presigned`，Local 模式自动回落 `proxy`）。
   - `PRESIGNED_DIRECT` 模式下，`PlaybackTicketView` 返回 `delivery="PRESIGNED_DIRECT"` 和 MinIO 预签名 GET URL（TTL 设短，如 **180 秒**，且不超过 `guard.absoluteExpiresAt()`），前端 `<video :src>` 直接向 MinIO 发起 `Range` 请求。
   - 前端 [`MediaLibraryPage.vue`](../../src/web/src/pages/MediaLibraryPage.vue)、[`AnalysisPage.vue`](../../src/web/src/pages/AnalysisPage.vue)、[`HighlightReviewPage.vue`](../../src/web/src/pages/HighlightReviewPage.vue) 和 [`NarrationStudioPage.vue`](../../src/web/src/pages/NarrationStudioPage.vue) 无需改播放逻辑（只把 `PlaybackTicket.delivery` 类型扩展为 `'TICKET_PROXY' | 'PRESIGNED_DIRECT'`，并在预签名过期触发 `error` 时自动静默续签一次 ticket）。
   - MinIO 控制台/初始化配置允许浏览器源站 CORS（`GET, HEAD`, `Range` header）。

---

## 4. Phase 1 验收清单（已在 `feat/v2-phase1-infra` 落地验证）

- [x] 单元测试：`ProcessRunner` 8KB 尾部日志截断与超时强杀测试、`CachedNarrationTts` 命中/未命中与自愈测试、`NarrationRenderWorker` 并行合成提速与保序测试、`MinioFileStore` 大分片走 `composeObject` / 小分片自动降级测试（Surefire 36/36 通过）。
- [x] 集成测试：全部现有 `*IT.java` + 新增 `Phase1InfraIT`（V13 迁移、ASR 字幕复用、TTS 缓存表、Artifact `cleanup_fence_token` 栅栏、Spring 线程池隔离验证）共 39/39 通过。
- [x] 指标与日志验证：已接入 `vedioai.tts.cache`、`vedioai.asr.cache`、`vedioai.process.duration`、`vedioai.external.http.duration`、`vedioai.worker.runs`、`vedioai.worker.duration`，并配置全链路 MDC `traceId` 日志输出。
