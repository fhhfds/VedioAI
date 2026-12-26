# VedioAI

以 Java 为主控、Vue 3 为工作台、Python 处理非模型媒体能力的视频分析与解说项目。

**当前状态**　账号、素材上传与播放、视频分析、AI 解说、成果库和本地发布已接入。Phase 2 提供 Redis 限流、数据库任务幂等与 RabbitMQ Outbox，支持数据库轮询回退。高光打点已下线，历史 ZIP 成果仍可从成果库访问。学习工作区与课程 Wiki 见 [v2 路线图](doc/plan/v2/README.md)。

## 模块

| 目录 | 技术 | 当前状态 |
|---|---|---|
| `src/server` | Spring Boot / Maven Wrapper | 账号安全、素材/MinIO、视频分析、AI 解说、成果库与清理 |
| `src/web` | Vue 3 + Vite + TypeScript | 账号、素材、视频分析、解说工作台 UI |
| `src/algorithms` | Python 3.12 + uv | 包已初始化，可导入 |
| `test` | 独立验证脚本 | `test_media_smoke.py` |
| `config` | 本机配置与安全 example | 真实配置不提交 |
| `infra/local` | Docker Compose | 按具体功能需求接入，不作为需求设计前置 |
| `runtime` | 临时日志与媒体输出 | 不提交 |

## 后端包结构

后端已按业务模块整理，详见[后端模块化目录重构方案](doc/plan/2026-11-28-VedioAI-后端模块化目录重构方案.md)：

```text
com.vedioai.server
├── common/     # 统一响应、TraceId、CurrentActor、通用异常
├── system/     # 健康检查
├── auth/       # 账号模块
│   ├── controller/
│   ├── service/
│   ├── repository/
│   ├── domain/
│   ├── dto/
│   ├── challenge/
│   ├── mail/
│   ├── security/
│   ├── config/
│   ├── exception/
│   └── util/
└── media/      # 素材模块（阶段 0–1）
    ├── controller/
    ├── service/
    ├── repository/
    ├── domain/
    ├── dto/
    ├── config/
    └── ...
```

后续 `narration`、`artifact` 按同样方式扩展。

## 版本

| 组件 | 版本 |
|---|---|
| JDK | 21.0.11（`D:\java\jdk-21`） |
| Spring Boot | 4.1.3 |
| Maven Wrapper | 3.10.1 |
| Node / npm | 24.19.0 / 11.17.0 |
| Vue / Vue Router / Pinia | 3.5.46 / 5.5.1 / 4.1.0 |
| Vite / TypeScript | 8.3.8 / 6.0.3 |
| Python / uv | 3.12.16 / 0.13.9 |
| ffmpeg / ffprobe | 9.0.2 |

## 常用命令

### 后端

在项目根目录启动集成测试容器，再运行后端验收。

```powershell
docker compose -f infra/local/compose.test.yaml up -d --wait
Push-Location src/server
.\mvnw.cmd -B verify
Pop-Location
```

`verify` 运行 Surefire 单元测试与 Failsafe 集成测试。集成测试读取 `src/server/src/test/resources/application-integration.properties`，使用独立 MySQL（13307）、Redis（16379）、RabbitMQ（15673，`vedioai_test` vhost）及 Mailpit（11025 / 18025）。测试媒体和发布文件写入 Maven `target` 目录。只运行单元测试时可直接在 `src/server` 执行 `.\mvnw.cmd -B test`。

```powershell
docker compose -f infra/local/compose.test.yaml stop
```

终端启动：

```powershell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=local" "-Dspring-boot.run.arguments=--spring.config.additional-location=file:../../config/application-local.properties"
```

验证：

```powershell
Invoke-RestMethod -Uri 'http://127.0.0.1:9090/api/health'
# {"app":"vedioai","status":"UP"}
```

### 本地基础设施

```powershell
Set-Location 'D:\Project\VedioAI\infra\local'
docker compose --env-file .env --profile account-mail up -d mysql mailpit
docker compose --env-file .env --profile media-storage up -d minio
docker compose --env-file .env ps
```

停止服务但保留数据卷：

```powershell
docker compose --env-file .env stop mysql mailpit minio
```

### Python

在 `src/algorithms` 同步环境：

```powershell
uv sync --frozen
```

在项目根运行验证脚本：

```powershell
uv run --project src/algorithms --frozen python -B test/test_media_smoke.py
```

### 前端

在 `src/web` 按锁文件恢复依赖并启动：

```powershell
npm ci
npm run dev -- --host 127.0.0.1 --port 5173 --strictPort
```

如果 Windows 上启动时反复闪出 `cmd` 窗口，改用直接调用 Vite，不经过 `npm.cmd`/`cmd.exe` 包装：

```powershell
node node_modules/vite/bin/vite.js --host 127.0.0.1 --port 5173 --strictPort
```

VS Code 的 `web:dev` 任务已改为这种方式。后端从脚本后台启动时使用 `Start-Process java -WindowStyle Hidden` 并重定向日志，不要双击 `.cmd` 文件。

新增或调整依赖时使用 `npm install` 更新 `package-lock.json`，不要删除锁文件。

构建与类型检查：

```powershell
npm run build
```

- 工作区地址为 `http://127.0.0.1:5173/`，默认进入 `/media`；未登录会跳转登录页。
- 登录页为 `http://127.0.0.1:5173/auth/login`，注册页为 `/auth/register`，找回密码为 `/auth/forgot-password`。
- 登录后右上角账户菜单可进入账户安全：改昵称、改密码、查看/撤销登录设备、退出全部设备。
- ADMIN 账号会额外看到“账号管理”入口，可停用/启用账号和调整 USER/ADMIN 角色。
- 素材库已接入真实查询、分片上传、MinIO 存储、后台 FFprobe 入库、短期票据播放、逻辑删除和清理 Worker；上传完成后会自动处理到 READY/FAILED。
- READY 素材在详情中可播放，视频请求支持 Range/HEAD；READY/FAILED 素材可删除，后台清理 MinIO 对象。
- 视频分析页 `/analysis`：选择素材和分析模型、提交分析、轮询报告、按证据时间跳转并追问；模型来自后端白名单，未配置 AI Key 时显示本地降级报告。
- 分析会话按素材保存在数据库；切页面或刷新后恢复最近一次会话，也可从“历史分析”切换同一素材的多次分析。
- AI 解说页 `/narration`：从分析字幕生成解说脚本，支持分段起止时间编辑、单段配音试听、自动保存；保存并批准版本后，异步合成绑定该版本配音的 MP4 并下载。
- 成果库 `/artifacts`：统一查看历史高光 ZIP 和解说 MP4，支持类型筛选、下载、删除；可勾选成果发布到本地 outbox，批次和逐行回执可查询、重试和核对；删除后由后台清理 MinIO 对象，默认保留 30 天。
- MinIO 控制台：`http://127.0.0.1:9001`，API：`http://127.0.0.1:9000`；bucket 由后端自动创建。
- `/api` 由 Vite 代理到 `http://127.0.0.1:9090`。

### 首位管理员

管理员不会自动产生。先通过正常注册获得用户，然后在本机显式开启一次 bootstrap（`user-id` 使用 `/api/auth/me` 返回的 `usr_...`）：

```properties
vedioai.auth.admin-bootstrap.enabled=true
vedioai.auth.admin-bootstrap.user-id=usr_xxxxxxxx
```

启动后日志出现 `admin_bootstrap_success`，立即把 `enabled` 改回 `false` 并重启；该用户原有会话会被撤销，需要重新登录。系统拒绝在已有可用管理员时再次 bootstrap，也不提供默认管理员密码。
- 后端未启动时页面仍可导航，素材页的“检查后端连接”会显示失败原因。
- 首次恢复应使用 `npm ci`；不要重新运行脚手架覆盖现有页面。

## 配置读取

| 文件 | 读取方式 | 是否提交 |
|---|---|---|
| `config/application-local.properties` | Spring `additional-location` | 否；提交 `.example` |
| `config/cloud-models.env` | VS Code Java `envFile` / 部署注入 | 否；提交 `.example` |
| `infra/local/.env` | Compose `--env-file` | 否；启用对应中间件时配置 |
| `src/algorithms/.venv` | Python 扩展 / debugpy | 否 |

- VS Code F5 的 cwd 是项目根，路径为 `file:./config/application-local.properties`。
- 终端 Maven 的 cwd 是 `src/server`，路径为 `file:../../config/application-local.properties`。
- P1 不录入真实云 Key，不启动中间件。

## 文档

- [账号模块第 1、2 步实施记录](doc/record/2026-11-25-VedioAI-账号第1至2步实施记录.md)
- [项目开发与协作标准](doc/instruct/2026-11-20-VedioAI项目开发与协作标准.md)
- [下一阶段实施计划（R2：需求与业务闭环优先）](doc/plan/2026-11-20-VedioAI下一阶段实施计划.md)
- [P2需求、原型与API契约设计方案](doc/plan/2026-11-21-VedioAI-P2需求原型与API契约设计方案.md)
- [P0 基线与决策](doc/plan/2026-11-20-VedioAI-P0基线与决策详细开发方案.md)
- [P1 工程骨架方案](doc/plan/2026-11-20-VedioAI-P1工程骨架详细开发方案.md)
- [P0 核验记录](doc/record/2026-11-21-VedioAI-P0基线核验与技术决策记录.md)
- [P1 工程骨架实施与验收记录](doc/record/2026-11-21-VedioAI-P1工程骨架实施与验收记录.md)
- [P1-01 根工作区验收记录](doc/record/2026-11-21-VedioAI-P1-01根工作区验收记录.md)
- [P1-02 后端验收记录](doc/record/2026-11-21-VedioAI-P1-02后端骨架验收记录.md)
- [P1-03 前端验收记录](doc/record/2026-11-21-VedioAI-P1-03前端骨架验收记录.md)
- [P1-04 媒体包验收记录](doc/record/2026-11-21-VedioAI-P1-04媒体包验收记录.md)

## 尚未实现

课程工作区、跨集检索、课程 Wiki 和通勤听背按 [v2 路线图](doc/plan/v2/README.md) 后续实施。服务存活检查使用 `/api/health`，已启用中间件的就绪情况由 Actuator 健康检查提供。
