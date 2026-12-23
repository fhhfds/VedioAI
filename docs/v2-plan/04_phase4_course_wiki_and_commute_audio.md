# 04 · Phase 4：课程 Wiki 知识卡片、笔记自测与「通勤听背 / 考点精讲」升级

**目标**：打通考研/考公学习闭环的后半程——把零散的课程视频与问答沉淀为**可复习、可溯源、可持续演进的个人课程 Wiki 与学习笔记**，并将现有 23 个 Java 文件的 `narration` 模块升级为高契合度的**「通勤听背 / 考点精讲」**（对标 NotebookLM Audio Overview）。

---

## 1. Phase 4 架构图

### 1.1 课程 Wiki 自动抽取、向量去重合并（Upsert）与人机协同流程

```mermaid
flowchart LR
    Trigger["触发源: 课程转写完成 / 用户一键提取 / 对话草稿"] --> MQ["RabbitMQ: q.ai.generate (rk: ai.wiki)"]
    MQ --> Worker["WikiExtractWorker (LangChain4j Structured Output)"]

    Worker --> Drafts["输出强类型 List of WikiCardDraft (CONCEPT/FORMULA/TRAP/EXAMPLE)"]
    Drafts --> Recall["Redis Stack 向量召回同工作区已有卡片 (cosine >= 0.85)"]

    Recall -->|无相似卡片| Create["新建 wiki_card + 绑定 wiki_card_anchor + 写双向链接"]
    Recall -->|命中已有卡片| Decide["WikiMergeDecider (AiServices): CREATE / MERGE / SKIP"]

    Decide -->|CREATE| Create
    Decide -->|SKIP| Skip["仅追加新视频时间锚点 (若未存在)"]
    Decide -->|MERGE| CheckEdit{"原卡片 user_edited == true?"}

    CheckEdit -->|否 (纯 AI 卡片)| AutoMerge["直接乐观锁版本 +1 融合更新 + 追加新锚点"]
    CheckEdit -->|是 (用户手改过)| Suggest["写入 wiki_card_suggestion (待用户审核合并, 绝不覆盖心血)"]
```

### 1.2 「课程 Wiki ↔ 笔记 ↔ 自测 ↔ 通勤听背」学习闭环与底座复用

```mermaid
flowchart TB
    subgraph Knowledge["知识沉淀域 (wiki)"]
        Cards["Wiki 知识卡片 (概念 · 公式 · 易错点 · 例题)"]
        Anchors["多视频精准时间锚点 (点卡片秒跳原视频)"]
        Links["卡片双向链接图谱 (前置 · 对比 · 易混)"]
        Notes["Markdown 学习笔记 (一键导出 .md 至成果库)"]
        Quiz["考点自测题 (单选 · 判断 · 辨析 -> 错题回写掌握度)"]
    end

    subgraph Audio["通勤听背域 (复用 narration 现有 23 文件底座)"]
        Source{"脚本输入源"}
        S1["单节课程字幕 (已有)"]
        S2["勾选 1~N 张 Wiki 卡片 / 错题本 (新增)"]
        ScriptW["NarrationScriptWorker (升级考点精讲 Prompt + 审批快照)"]
        RenderW["NarrationRenderWorker (并行 TTS 内容寻址缓存)"]
        Out1["纯音频 MP3 (通勤/跑步/睡前听背, 新增)"]
        Out2["原视频+精讲混音 MP4 (已有)"]
    end

    Cards <--> Anchors
    Cards <--> Links
    Cards --> Notes
    Cards --> Quiz
    Quiz -.mistake_count 反馈.-> Cards

    Cards --> S2
    S1 & S2 --> Source --> ScriptW --> RenderW
    RenderW --> Out1 & Out2
    Out1 & Out2 & Notes --> Artifact[("统一成果库 Artifact")]
```

---

## 2. 数据库变更：`V16__create_wiki_note_and_quiz.sql`

```sql
CREATE TABLE `wiki_card` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `card_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `workspace_id` BIGINT UNSIGNED NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `kind` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `title` VARCHAR(160) NOT NULL,
  `summary` VARCHAR(500) NOT NULL,
  `body_md` MEDIUMTEXT NOT NULL,
  `tags_json` JSON NULL,
  `mastery_level` TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '0未掌握 1模糊 2已掌握',
  `mistake_count` INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '自测答错累计次数',
  `user_edited` BOOLEAN NOT NULL DEFAULT FALSE COMMENT '为TRUE时AI增量合并走建议表不强行覆盖',
  `version` BIGINT UNSIGNED NOT NULL DEFAULT 1,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_wiki_card_uid` (`card_uid`),
  KEY `ix_wiki_card_ws_kind` (`workspace_id`, `kind`, `updated_at` DESC),
  CONSTRAINT `fk_wiki_card_ws` FOREIGN KEY (`workspace_id`) REFERENCES `study_workspace` (`id`) ON DELETE CASCADE,
  CONSTRAINT `ck_wiki_card_kind` CHECK (`kind` IN ('CONCEPT','FORMULA','TRAP','EXAMPLE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `wiki_card_anchor` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `card_id` BIGINT UNSIGNED NOT NULL,
  `media_id` BIGINT UNSIGNED NOT NULL,
  `start_ms` BIGINT UNSIGNED NOT NULL,
  `end_ms` BIGINT UNSIGNED NOT NULL,
  `quote` VARCHAR(500) NOT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_wiki_anchor_dedup` (`card_id`, `media_id`, `start_ms`),
  KEY `ix_wiki_anchor_media` (`media_id`, `start_ms`),
  CONSTRAINT `fk_wiki_anchor_card` FOREIGN KEY (`card_id`) REFERENCES `wiki_card` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_wiki_anchor_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `wiki_card_link` (
  `from_card_id` BIGINT UNSIGNED NOT NULL,
  `to_card_id` BIGINT UNSIGNED NOT NULL,
  `relation_type` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`from_card_id`, `to_card_id`, `relation_type`),
  CONSTRAINT `fk_wcl_from` FOREIGN KEY (`from_card_id`) REFERENCES `wiki_card` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_wcl_to` FOREIGN KEY (`to_card_id`) REFERENCES `wiki_card` (`id`) ON DELETE CASCADE,
  CONSTRAINT `ck_wcl_rel` CHECK (`relation_type` IN ('PREREQUISITE','CONTRAST','RELATED','TRAP_OF'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `wiki_card_suggestion` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `suggestion_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `card_id` BIGINT UNSIGNED NOT NULL,
  `source_media_id` BIGINT UNSIGNED NOT NULL,
  `proposed_body_md` MEDIUMTEXT NOT NULL,
  `proposed_anchors_json` JSON NULL,
  `reason` VARCHAR(300) NOT NULL,
  `status` VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_wiki_sug_uid` (`suggestion_uid`),
  KEY `ix_wiki_sug_card_status` (`card_id`, `status`),
  CONSTRAINT `fk_wiki_sug_card` FOREIGN KEY (`card_id`) REFERENCES `wiki_card` (`id`) ON DELETE CASCADE,
  CONSTRAINT `ck_wiki_sug_status` CHECK (`status` IN ('PENDING','APPLIED','DISMISSED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `study_note` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `note_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `workspace_id` BIGINT UNSIGNED NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `title` VARCHAR(180) NOT NULL,
  `content_md` MEDIUMTEXT NOT NULL,
  `linked_card_uids_json` JSON NULL,
  `version` BIGINT UNSIGNED NOT NULL DEFAULT 1,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_study_note_uid` (`note_uid`),
  KEY `ix_study_note_ws` (`workspace_id`, `updated_at` DESC),
  CONSTRAINT `fk_study_note_ws` FOREIGN KEY (`workspace_id`) REFERENCES `study_workspace` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `study_quiz_item` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `quiz_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `workspace_id` BIGINT UNSIGNED NOT NULL,
  `card_id` BIGINT UNSIGNED NULL,
  `question_type` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `stem` TEXT NOT NULL,
  `options_json` JSON NOT NULL,
  `answer` VARCHAR(64) NOT NULL,
  `explanation` TEXT NOT NULL,
  `last_correct` BOOLEAN NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_study_quiz_uid` (`quiz_uid`),
  KEY `ix_study_quiz_ws` (`workspace_id`, `created_at` DESC),
  CONSTRAINT `fk_study_quiz_ws` FOREIGN KEY (`workspace_id`) REFERENCES `study_workspace` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_study_quiz_card` FOREIGN KEY (`card_id`) REFERENCES `wiki_card` (`id`) ON DELETE SET NULL,
  CONSTRAINT `ck_study_quiz_type` CHECK (`question_type` IN ('SINGLE_CHOICE','TRUE_FALSE','DISCRIMINATION'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 升级 narration 与 artifact 支持「通勤听背 MP3」与「笔记导出」
ALTER TABLE `narration_project`
  ADD COLUMN `source_mode` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'MEDIA_TRANSCRIPT' AFTER `media_id`,
  ADD COLUMN `source_card_uids_json` JSON NULL AFTER `source_mode`,
  ADD COLUMN `output_format` VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'VIDEO_MP4' AFTER `ducking_db`;

ALTER TABLE `artifact`
  DROP CHECK `ck_artifact_kind`,
  ADD CONSTRAINT `ck_artifact_kind` CHECK (`kind` IN ('HIGHLIGHT_ZIP','NARRATION_MP4','AUDIO_MP3','STUDY_NOTE_MD','SUBTITLE','EDL'));
```

---

## 3. 核心模块详细设计

### 3.1 LangChain4j Structured Output 知识卡片抽取与增量去重（`wiki` 域）

1. **强类型定义（告别手写 JSON 拼接）**：
   ```java
   public record ExtractedWikiBundle(
       List<WikiCardDraft> cards,
       List<CardRelationDraft> relations
   ) {}

   public record WikiCardDraft(
       String kind,       // CONCEPT | FORMULA | TRAP | EXAMPLE
       String title,
       String summary,
       String bodyMd,     // 支持 LaTeX 公式与 Markdown 列表
       List<String> tags,
       long startMs,
       long endMs,
       String quote
   ) {}
   ```
2. **向量去重与合并策略（面试亮点）**：
   - 将每个工作区已有的 `wiki_card`（`title + summary`）写入 Redis Stack 独立索引 `idx:wiki_cards`（按 `workspace_id` 过滤）。
   - 当第 `N` 节课抽出新 `WikiCardDraft` 时，在同工作区内查 Top-3 相似卡片；若最高余弦相似度 `>= 0.85`，调用 `WikiMergeDecider` 判断：
     - `CREATE`：属于不同细分考点（如“基期比重”与“两期比重差”），创建新卡并自动建一条 `CONTRAST` 双向链接；
     - `MERGE`：同一考点的新补充（如第 5 讲补充了速算口诀），若原卡 `user_edited == false` 则自动合并并乐观锁 `version + 1`；若 `user_edited == true` 则写入 `wiki_card_suggestion` 等用户一键点击「采纳合并」；
     - `SKIP`：内容完全重复，仅在 `wiki_card_anchor` 追加新视频的时间锚点。

### 3.2 笔记辅助与考点自测闭环

- **学习笔记（`StudyNoteService`）**：
  - 在 `AnalysisPage`（学习 Agent 对话中），每条回答支持「追加到笔记」或「生成结构化专题笔记」，自动保留 `[第3讲 18:32](vedioai://media/{mediaId}?t=1112)` 锚点链接。
  - 点击「归档导出」将笔记 `.md` 写入 MinIO 并注册进 `artifact`（`kind = STUDY_NOTE_MD`）。
- **考点自测（`StudyQuizService`）**：
  - 传入 `cardUids`（或直接选“高频错题”），通过 LangChain4j Structured Output 生成 5~10 道考公/考研风格选择题或概念辨析题。
  - 提交作答时，答错自动 `mistake_count + 1` 且降低 `mastery_level`；后续考生在 Agent 提问时，`@Tool lookupWikiCards` 会把高频错题带给模型，实现**个性化教学记忆**。

### 3.3 `narration` 模块升级为「通勤听背 / 考点精讲」（保留 90% 底座）

无需大拆大改，精准增强 3 处即可完成华丽转型：

1. **Prompt 升级（`OpenAiNarrationScriptGenerator`）**：
   - 支持两种生成源：`MEDIA_TRANSCRIPT`（从 2 小时网课提炼 3~5 分钟考前速记精讲）和 `WIKI_CARDS`（把用户勾选的 5~10 张 Wiki 卡片/错题串成一段结构化**通勤听背播客稿**：“先讲核心定义 → 提醒命题陷阱 → 给出口诀记忆”）。
2. **输出模式扩展（`NarrationRenderWorker`）**：
   - 保留原有 `VIDEO_MP4` 混音模式；
   - 新增 `AUDIO_MP3` **纯音频听背模式**：并行走 `CachedNarrationTts` 合成各段后，FFmpeg 直接使用 `concat` 滤镜拼接并加 0.8s 章节停顿 + `loudnorm` 音量标准化输出纯 MP3（**比视频混音快 10 倍，体积极小，适合手机通勤听背**），归档到 `artifact`（`kind = AUDIO_MP3`）。
3. **前端导航与命名统一**：
   - 侧边栏精炼为极度自洽的 3 组教育工作流：
     - **课程输入**：`课程库`（原素材库）
     - **AI 深度学习**：`AI 助教`（原视频分析 Agent 工作台）、`课程 Wiki`（新增知识卡片 + 笔记 + 自测）、`考点切片`（原高光打点）、`通勤听背`（原 AI 解说）
     - **学习成果**：`成果库`（MP3 听背 / 切片 ZIP / 笔记 MD 统一管理）

---

## 4. Phase 4 验收清单

- [ ] 上传两节包含重叠考点的课程，验证第 2 节触发 `WikiExtractWorker` 时自动触发去重合并，而不是生成两张同名重复卡片。
- [ ] 手动修改一张 Wiki 卡片后重新抽取，验证生成 `wiki_card_suggestion` 待确认条目，不覆盖用户修改。
- [ ] 在课程 Wiki 页点击卡片时间锚点，联动播放器精准跳至原视频对应秒数；点击关联卡片流畅跳转双向链接。
- [ ] 勾选 5 张 Wiki 卡片生成「通勤听背 MP3」，验证走并行 `CachedNarrationTts` 合成并在成果库可直接播放与下载。
