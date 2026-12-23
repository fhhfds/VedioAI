# VedioAI 2.0 架构演进与压测方案文档

本目录包含 VedioAI 2.0（面向考研 / 考公 / 专业网课的智能视频学习与知识库平台）的完整分阶段技术设计、数据库迁移规划、架构图及压测方案：

| 序号 | 文档 | 内容概要 | 当前状态 |
| :--- | :--- | :--- | :--- |
| 00 | [00_master_roadmap.md](./00_master_roadmap.md) | 2.0 总体定位、全站架构图、教育闭环、基础设施拓扑与里程碑 | 已定稿 |
| 01 | [01_phase1_infra_storage_and_executors.md](./01_phase1_infra_storage_and_executors.md) | Phase 1：隔离线程池、`ProcessRunner`、时间戳 ASR 复用、并行 TTS 缓存、MinIO 服务端合并与预签名直链（Flyway `V13`） | ✅ 已实现（`feat/v2-phase1-infra`） |
| 02 | [02_phase2_redis_and_rabbitmq.md](./02_phase2_redis_and_rabbitmq.md) | Phase 2：Redis + Lua 滑动窗口限流 / 幂等 / 热点缓存 / 鉴权去写锁 + RabbitMQ Outbox 异步化与 DLX 指数退避重试（Flyway `V14`） | 待实施 |
| 03 | [03_phase3_langchain4j_study_agent.md](./03_phase3_langchain4j_study_agent.md) | Phase 3：LangChain4j 学习 Agent、多视频工作区落库、Redis Stack Hybrid RAG、多模态分级路由（`VideoInspectionPort`）与 SSE 流式（Flyway `V15`） | 待实施 |
| 04 | [04_phase4_course_wiki_and_commute_audio.md](./04_phase4_course_wiki_and_commute_audio.md) | Phase 4：课程 Wiki 知识卡片（4 类型 + 向量去重合并 + 双链）、Markdown 笔记、考点自测与通勤听背 MP3 升级（Flyway `V16`） | 待实施 |
| 05 | [05_benchmark_and_stress_test_plan.md](./05_benchmark_and_stress_test_plan.md) | 压测与基准方案：6 大压测场景、`k6` 脚本、MySQL 锁与带宽观测、A/B 指标模板与面试深挖应答 | 待执行 |
