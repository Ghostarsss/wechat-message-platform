# WeRC → Spring Boot 微信群消息平台

通过 WeRC 采集微信群消息，实时传输到 Spring Boot 后端，保存消息、原始 JSON
和附件到 MySQL + 本地磁盘，为后续客户分类、项目归档、知识库 RAG、AI 分析
和人工审核提供数据基础。

在采集与持久化之上，平台提供管理后台，说明见 [docs/admin.md](docs/admin.md)。

## 功能

- WeRC SSE 实时接收（`message.received`），断线指数退避自动重连，
  从数据库持久化游标续传；短轮询模式可切换（`WERC_MODE=POLLING`）。
- 消息入库与游标推进同一事务；`(account_id, position)` 唯一键去重，
  重复投递不重复入库，DB 失败不推进游标，重启自动恢复。
- 文字、图片、语音、文件、视频、表情、应用卡片、系统消息等全部保存原始 JSON，
  未知类型不丢弃；语音消息会创建 VOICE 附件记录并下载为可播放 WAV。
- 图片/文件/视频附件按 WeRC 官方两步接口（POST 准备 + GET 读取）下载到
  本地目录，MySQL 保存元数据；下载失败不丢消息，自动退避重试，可手动重试。
- 语音消息通过专用 GET voice 接口读取，WeRC 将可用的 SILK 语音解码为 WAV，
  平台保存为 `.wav`，管理页面可直接播放；该接口只读取 WeRC 已保存且未过期的语音缓存。
- REST 查询 API：分页、群聊/发送人/类型/时间/关键字筛选、详情、附件、下载。
- 内置管理页面：消息总览、采集状态、组合筛选、消息详情、附件预览/下载、
  原始 JSON 查看与失败附件重试。
- 管理后台：群与项目、成员身份、消息归类和操作记录。
- 审核发送：消息经管理员批准后由 WeRC 发出，默认关闭。
- AI 助手：有人 @ 机器人时根据群聊内容生成回复，默认需要审核。
- 归档清理：按群设置保留天数，或预览后清理现有归档。默认永久保留。
- 日报周报：定时或手动总结各群消息，只在后台查看。
- 资料与检索：解析群文件和上传的资料，管理版本，比较表格变化，在本机检索原话和文件。群回复附依据。
- 项目结论：AI 整理候选，管理员确认后生效，原文失效时自动停用。
- 会议与待办：导入逐字稿，整理纪要和待办，由本人确认。
- 邮件：只读收取支持 IMAP 的邮箱。
- 自动提醒：表格更新比较和关键词提醒。
- 跨机器模式：Windows 独立采集客户端订阅本机 WeRC，再通过 HTTPS 推送到
  Linux 服务器（带鉴权、去重、重试、本地位置文件续传），
  不需要把 WeRC 本机 API 暴露到公网。

接口契约依据 WeRC 官方 `docs/bot-client.md` 与
`contracts/openapi.json`（核对版本 v1.2.16），细节见
`docs/werc-api-notes.md`。注意：消息流 `position` 与平台事件流
`event_id` 是两个不同游标，本系统只用前者。

## 管理页面使用说明

启动后访问：**http://127.0.0.1:8080**

### 首次进入

1. 按提示填写启动后端时配置的 `APP_API_TOKEN`，设置登录名和密码，创建首个管理员。
2. 之后用账号密码登录。详见 [docs/admin.md](docs/admin.md)。

### 日常查看

- **消息记录**：默认按分页显示消息。点击任意一行打开详情。
- **筛选**：可组合群聊、消息类型、发送人、关键词和时间范围查询；
  「重置」会清空筛选条件。
- **采集状态**：页面顶部展示采集器状态、运行模式、已持久化位置和本次接收数量。
- **附件**：下载成功的图片、视频和 PDF 可在页面内预览，也可下载到本地；
  其他文件类型请使用下载。下载失败的附件可点击「重试下载」。
- **原始 JSON**：详情底部保留 WeRC 原始消息数据，便于排查消息类型、
  发送人字段和附件引用问题。

### 状态说明

- `SUCCESS`：附件已保存，可预览或下载。
- `FAILED`：附件下载失败；可查看错误原因并手动重试。
- `UNSUPPORTED_PENDING`：历史遗留状态，表示旧版本未处理的消息；升级后新收到的语音会单独建立附件记录。
- 消息处理状态与附件下载状态是两套状态，不要混为一谈。

管理页面是轻量内置页面，不需要单独安装 Node.js 或启动前端开发服务器。

## 目录结构

```
wechat-message-platform/
├── backend/        Spring Boot 后端（Java 21，Web + WebFlux WebClient，
│                   MyBatis-Plus，MySQL 8；内置管理页面静态资源）
├── collector/      跨机器模式的 Windows 采集端（自动构建打包，使用者不需要装 Java）
├── frontend/       管理页面说明（页面由后端内置提供）
├── sql/            MySQL 建库建表脚本 schema.sql
├── scripts/        启动、采集客户端、WeRC 连通性验证脚本（Windows/Linux）
├── config/         配置示例（application-example.yml、collector.properties.example）
├── docs/           接口对接、部署、排障文档
├── tests/          测试说明与真实联调清单
├── docker-compose.yml
└── README.md
```

## 快速开始（同机直连：Windows + WeRC + 后端 + MySQL）

前置：JDK 21+、MySQL 8、微信已登录、WeRC 已安装。

1. 初始化数据库：

   ```bash
   mysql -uroot -p < sql/schema.sql
   ```

2. 在 WeRC 桌面端打开「Bot 接入」，启动并授权 Bot，复制生成的连接配置
   （地址、`account_id`、令牌）。令牌需要 `messages:read`、`events:read`、`media:read`、
   `media:write` 权限（语音专用读取使用 `media:read`，其他媒体准备下载使用 `media:write`）。

3. 设置环境变量（PowerShell 示例；完整配置见 `config/application-example.yml`）：

   ```powershell
   $env:DB_PASSWORD="你的MySQL密码"
   $env:WERC_ACCOUNT_ID="acct_xxxxxxxx"
   $env:WERC_TOKEN="Bot令牌"
   $env:APP_API_TOKEN="随机长字符串"
   ```

   首次运行默认从 WeRC 已保存的最早消息开始补采。只想采新消息时，
   先运行 `scripts\verify-werc.ps1` 查看最新 `next_cursor`，
   再设置 `$env:WERC_INITIAL_POSITION="该数值"`。

4. 启动后端：

   ```powershell
   scripts\start.bat
   ```

   Linux/macOS：`./scripts/start.sh`（首次会自动 Maven 打包；
   没有 Maven 时使用 `backend/mvnw`）。

5. 打开 http://127.0.0.1:8080，按上面的管理页面说明设置 API Token，
   然后在测试群发送消息验证采集。

## 跨机器模式（Windows 采集 → Linux 服务器）

1. Linux 服务器：设置 `WERC_ENABLED=false`、`APP_INGEST_KEY`、`APP_API_TOKEN`、
   `DB_PASSWORD`，`docker compose up -d --build`，并置于 HTTPS 反向代理之后。
2. Windows：复制 `config/collector.properties.example` 为
   `collector/collector.properties` 并填好 WeRC 与服务器配置，
   运行打包好的 `WechatCollector.exe`，步骤见 docs/deployment.md。

详见 `docs/deployment.md`。不要让 Linux 服务器直接访问 Windows 的
127.0.0.1，也不要把 WeRC 的 5031 端口映射到公网。

## 主要配置

| 环境变量 | 说明 | 默认 |
| --- | --- | --- |
| `DB_HOST/DB_PORT/DB_NAME/DB_USERNAME/DB_PASSWORD` | MySQL 连接 | 127.0.0.1:3306/wechat_platform/root |
| `WERC_ENABLED` | 是否直连采集（跨机器服务器端设 false） | true |
| `WERC_BASE_URL` | WeRC 本机 API 地址 | http://127.0.0.1:5031 |
| `WERC_ACCOUNT_ID` / `WERC_TOKEN` | Bot 连接配置，必填（直连模式） | 空 |
| `WERC_MODE` | SSE 或 POLLING | SSE |
| `WERC_INITIAL_POSITION` | 首次运行起始 position（之后以 DB 游标为准） | 0 |
| `WERC_SOURCE_INSTANCE` | 来源安装实例，重装桌面端后换新名称 | default |
| `APP_TIME_ZONE` | 业务时区 | Asia/Shanghai |
| `APP_LIVE_WINDOW_SECONDS` | 超过该秒数才收到的消息不触发回复 | 180 |
| `APP_COOKIE_SECURE` | 登录 Cookie 只走 HTTPS；必须用 http://内网IP 时设 false | true |
| `WERC_MEDIA_DOWNLOAD` | 是否下载附件本体 | true |
| `APP_STORAGE_DIR` | 附件本体目录 | ./data/attachments |
| `APP_INDEX_DIR` | 检索目录，只能由一个后端进程使用。删除后从数据库重建，不需要备份 | ./data/index |
| `APP_SECRET_KEY` / `APP_SECRET_FILE` | 加密 AI Key 的密钥（32 字节 Base64）或密钥文件 | 空 / `./data/secret/ai-config.key` |
| `WERC_SEND_ENABLED` | 直连模式下发送已批准的消息，令牌需要 `messages:send`、`operations:create`、`messages:execute` | `false` |
| `WERC_TOKEN` 所需权限 | 补全发送人和 @ 对象需要 `events:read`；自动语音转写额外需要 `operations:create` 与 `media:read`；朋友圈显示微信好友备注和昵称需要 `friends:read`（缓存 5 分钟，无法读取时显示互动昵称或“未知用户”） | — |
| `APP_API_TOKEN` | 查询 API 鉴权（X-Api-Token），对外服务必填 | 空 |
| `APP_INGEST_KEY` | 采集客户端推送鉴权（X-Ingest-Key） | 空（ingest 禁用） |
| `SERVER_PORT` | 后端端口 | 8080 |

Token 和密钥只从环境变量/配置读取，不硬编码、不写日志。

## API 一览

| 接口 | 说明 |
| --- | --- |
| `GET /api/health` | 健康检查 |
| `GET /api/collector/status` | 采集状态、已持久化 position、最近错误 |
| `GET /api/conversations` | 会话列表与消息数 |
| `GET /api/messages?page&size&conversationId&senderId&messageType&keyword&projectId&from&to` | 分页查询 |
| `GET /api/messages/{id}` | 消息详情（含原始 JSON） |
| `GET /api/messages/{id}/attachments` | 消息附件列表 |
| `GET /api/attachments/{id}/download` | 下载附件本体 |
| `POST /api/attachments/{id}/retry` | 手动重试附件下载 |
| `/api/admin/groups`、`/api/admin/projects`、`/api/admin/members`、`/api/admin/roles` | 群、项目、成员与身份管理 |
| `GET/PUT /api/admin/messages/{id}/projects` | 查看、修改消息所属项目 |
| `/api/admin/ai`、`POST /api/admin/ai/test` | AI 设置、回复任务和连接测试 |
| `/api/admin/reports`、`POST /api/admin/reports/run` | 报告设置、列表和立即生成 |
| `PUT /api/admin/groups/{id}/retention`、`GET /api/admin/groups/{id}/purge-plan`、`POST /api/admin/groups/{id}/purge` | 保留期、清理预览和清理 |
| `/api/admin/outbox` | 待发送消息：新建、审核、重试 |
| `GET /api/admin/audit` | 最近的操作记录 |
| `GET /api/ingest/outbox/next`、`POST /api/ingest/outbox/{id}/result` | 采集端领取待发送消息并回报结果 |
| `POST /api/ingest/messages` | 采集客户端推送消息（X-Ingest-Key） |
| `POST /api/ingest/attachments` | 采集客户端上传附件本体（X-Ingest-Key） |

设置 `APP_API_TOKEN` 后，查询接口需要请求头 `X-Api-Token`。

## 数据表

- `wx_message`：消息记录 + 原始 JSON，唯一键 `(account_id, position)`。
- `wx_cursor`：每账号消费游标，与消息入库同事务更新。
- `wx_attachment`：附件元数据（文件名、大小、扩展名、相对存储路径、
  sha256、状态、重试信息）；本体在 `APP_STORAGE_DIR` 下按
  `yyyy/MM/{account}/{position}-{kind}.{ext}` 保存。

- `wx_group`、`wx_project`、`wx_group_project`、`wx_member`、`wx_project_role`、
  `wx_message_project`：群、项目、成员身份与消息归类。
- `wx_ai_reply_job`：待生成的 AI 回复任务。
- `wx_file_deletion`：等待从磁盘删除的附件文件。
- `wx_report`：日报和周报。
- `wx_outbox`：待发送消息及审核、发送结果。
- `wx_setting`、`wx_audit_event`：后台设置与操作记录。

建表脚本：`sql/schema.sql`（幂等，可重复执行）。升级后请重新执行一次。

## 测试与联调状态

自动化测试（测试用 MySQL 8.4 容器 + 模拟的 WeRC，需要 Docker，不需要真实 WeRC）。每次推送后由 GitHub Actions 运行：

```bash
cd backend && mvn verify
```

覆盖解析、去重、游标事务、断线重连、附件失败重试、ingest 鉴权幂等、
查询筛选等，清单见 `tests/README.md`。

**真实 WeRC 联调需要在装有微信 + WeRC 的 Windows 机器上按
`tests/README.md` 的清单人工执行**；Mock 测试通过不等于真实联调通过。
已知限制：语音读取依赖 WeRC 接收时生成的本地缓存（约 24 小时）；
部署前已采集的旧语音没有附件记录，建议部署后发送新语音验证；表情本体第一阶段不下载；群消息发送人在 WeRC 后台确认前可能为空
（原始 JSON 完整保留）。

## 安全说明

- 发送默认关闭；开启后只发送已批准的消息。只有关闭“AI 回复需要审核”时，AI 回复才会自动批准。不修改 WeRC 或微信客户端。
- WeRC API 只监听本机回环，不要映射到公网；后端对外服务必须设置
  `APP_API_TOKEN`/`APP_INGEST_KEY` 并走 HTTPS。
- 附件文件名与存储路径做清洗和防穿越校验，下载接口只按附件 ID 读取。
- SQL 全部参数化（MyBatis-Plus 条件构造器 + 参数绑定）。
