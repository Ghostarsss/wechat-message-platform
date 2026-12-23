# WeRC 历史聊天记录读取接口研究

研究日期：2026-12-23
研究对象：WeRC v1.2.16（源码提交 1987cf8060a902e2d3778f803ea3490e61ebd96f，2026-12-08）
研究方法：核查 WeRC 源码（`crates/http-api` 路由与处理函数）、`contracts/openapi.json` 接口契约、`docs/bot-client.md` 与 `docs/usage.md` 官方文档。
未完成项：真实调用验证。WeRC 运行在用户 Windows 机器上，本研究环境无法直连；文中给出可在本机执行的验证命令，执行结果回填后本结论才算闭环。

## A. 研究结论

**结论：GO（有条件）。现有 WeRC 客户端确实提供历史消息读取接口，且是官方文档记载的受支持能力，不需要模拟接口、不需要解密微信数据库、不需要注入。**

具体回答：

| 问题 | 结论 |
|---|---|
| 能不能读取历史消息 | 能。WeRC 连接后自动在后台补读（backfill）本机微信已保存的消息数据，并通过 HTTP 接口分页/SSE 提供 |
| 是否有可直接复用的接口 | 有三条路线，见 B 节。首选「自动补读」`GET /api/v1/messages/recovered` + `/stream` |
| 群聊和个人聊天 | 都能。补读按本机消息来源全量扫描，不区分群聊/私聊；行内含会话 username（群为 `xxx@chatroom`） |
| 时间范围和分页 | 补读接口按 position 游标分页（limit 1–10 批）；归档接口 `POST /api/v1/messages/recovery` 支持 Unix 秒级 `from`/`until` 时间范围；实时会话接口支持 older/newer 双向分页 |
| 附件内容 | 部分。补读行返回文件结构化元数据（名称/大小/扩展名），不保证本体可下载；图片/文件/视频本体仍走原生 position 接口（仅限原生观测到的消息）；归档媒体可用 `POST /api/v1/messages/recovery/media/content` 读取已归档内容（格式可能已转换） |
| 适合接入 Java 后端 | 适合。补读接口只需 `messages:read` 权限，与现有实时采集共用同一 Bot 令牌和 account_id，行结构与实时消息相近（author/mentions/file 字段一致） |

重要边界（官方明示，不可夸大）：

- 补读「仅覆盖本机微信已保存的数据」；已删除、未同步到本机、未选来源的消息不能保证恢复。
- `historical_complete` 恒为 `false`：任何接口都不承诺历史完整，断连缺口不会被标为完整。
- 补读结果可能重复返回（重叠扫描、全扫描），客户端必须按稳定 `id` + `content_digest` 合并更新，不能仅凭文字或时间与原生观测合并。
- 原生观测（`/messages/native`，现有实时采集所用）只含连接期间观测到的消息，连接前的历史不在其中——这正是需要补读接口的原因。

## B. 接口清单

### 路线 1（推荐）：自动补读 recovered

WeRC 连接成功读取消息来源后自动启用后台补读：初次及每日全扫描，间隔 30 秒增量重叠 120 秒；重连/重启沿持久位置继续。结果加密落库后发布。

1. `GET /api/v1/messages/recovered/status?account_id=...`
   - 权限：`messages:read` + 账号授权（现有 Bot 令牌已具备）。
   - 返回：`source_count`、`pending_sources`、`pages`、`rows`、`observed_through`、`errors`、`historical_complete=false`。不返回聊天正文。
   - 用途：先看补读进度和已保存条数，判断历史覆盖范围。
2. `GET /api/v1/messages/recovered?account_id=...&after=0&limit=1`
   - 权限同上。`after` 为补读页位置游标，`limit` 1–10（批）。
   - 返回：`{data:[BackfillBatch], next, has_more, status}`。每批含 `position`、`source_id`、`observed_at`、`from`/`until`、`rows[]`。
   - 每行：稳定 `id`（按来源文件/会话/local_id 生成）、`content_digest`、`username`（会话）、`message`（来源消息，64 位 ID 为字符串，不输出 metadata）、`author{id,source}`、`mentions`、`file{name,size_bytes,extension}`。
3. `GET /api/v1/messages/recovered/stream?account_id=...&after=0`
   - SSE：事件 `recovery.status`（状态变化时）与 `messages.recovered`（id 为补读页位置），支持 `Last-Event-ID` 续传。适合后端常驻订阅增量补读。

稳定性：`docs/bot-client.md`「历史补读与导出」章节正式记载，属受支持能力；MCP 可用 `api_read` 转发。

### 路线 2：实时会话窗口 live/conversation

直接读当前登录账号的真实消息表分片，按会话打开窗口分页。

- `POST /api/v1/messages/live/conversation`，body `{account_id, request_id, command}`。
  - command 动作：`open`（parent_view_id + username 打开会话）、`page`（view_id + cursor + direction=older/newer 翻页）、`continue`、`find`（按条件查找）、`context`（某条消息前后文）、`open_search`、`clear`。
  - 权限：`messages:read` + 账号范围。
  - 限制：单分片短事务，最多 2048 条/窗口、每页 60 条；窗口约两分钟过期（409 需重开）；429 表示已有来源读取运行。
  - 返回仅文本与类型占位，不返回原始 XML 或媒体密钥；media 只给 `local_id/source/kind` 安全提示。
- `POST /api/v1/sessions/live`：当前账号会话列表（session.db，最近活动降序，每页 200 条），权限 `sessions:read`。用于枚举可访问会话、拿到 username 与 parent_view_id。
- `POST /api/v1/messages/live/search`：跨会话搜索真实消息表，每次最多 16 个会话/60 条结果，游标约 120 秒有效。
- 媒体：`POST /api/v1/messages/live/conversation/media` 保存所选消息媒体（`messages:read`+`media:write`），`POST .../media/content` 读字节（`messages:read`+`media:read`）。

适用场景：按指定群聊/联系人即时翻历史、AI 上下文临时构建；不适合全量入库（窗口过期、单次上限、需维护 view 状态）。

### 路线 3：归档 recovery（可导出、支持时间范围）

- `POST /api/v1/messages/recovery`：`{action:"start", account_id, from?, until?}` 建立归档任务（Unix 秒级时间范围），`action:"status"` 看进度，`action:"step"` 逐页推进直到 `complete_selected_sources=true`，`action:"list"` 找回任务，`action:"locate_message"` 按会话+server_id 精确定位，`action:"page"` 读指定页。
- `POST /api/v1/messages/recovery/export`：导出归档文件（format 可选）。
- `POST /api/v1/messages/recovery/media/content`：读已归档媒体。
- 权限：建任务/推进/导出额外需要 `exports:create`——现有 Bot 令牌是否含此权限需实测（见 C 节验证步骤 1 查 capabilities）。其余为 `messages:read`（+媒体 `media:read`）。

适用场景：一次性按时间范围导出某段历史做离线导入；流程比路线 1 重。

### 不适用的接口（避免误用）

- `GET /api/v1/messages`、`POST /api/v1/browse/*`、`GET /api/v1/sessions`、`GET /api/v1/sources`、`GET /api/v1/exports/messages`：只查「已显式导入的离线快照」（`data_mode=imported_snapshot`），不自动导入、不读实时库。没有先导入就没有数据。
- `GET /api/v1/messages/native` 与 SSE stream：原生观测，仅连接期间消息，历史不完整（现有实时采集正在用）。

## C. 实测证据

已核实的源码/契约证据（本研究环境内）：

- 路由注册：`crates/http-api/src/lib.rs` 第 292–294 行注册 `/messages/recovered`、`/messages/recovered/status`、`/messages/recovered/stream`；第 313–318 行注册 `/messages/live/conversation` 等；第 340 行 `/sessions/live`。
- 处理函数：`crates/http-api/src/backfill.rs` 中 `access()` 校验 Bearer + `messages:read` + 账号授权；`page()` 调 `backfill_page_local(account, after, limit)`；`stream()` 以补读页位置为 SSE id 并支持 Last-Event-ID。
- 契约：`contracts/openapi.json` 中 `recoveredMessagePages` 描述明示补读机制、稳定 id、content_digest、重复返回与合并要求；`BackfillStatus.historical_complete` 为 const false。
- 官方文档：`docs/bot-client.md` 第 143–151 行「历史补读与导出」；`docs/usage.md` 第 55 行说明自动补读后台运行、进度入口。

**真实调用验证尚未执行**（WeRC 在用户 Windows 本机）。请在 WeRC 所在机器、后端所用同一令牌下执行以下只读命令，把输出（可脱敏）回填，即可完成验证：

```powershell
# 1. 查令牌权限与能力（确认 messages:read / exports:create）
curl -H "Authorization: Bearer <token>" "http://127.0.0.1:5031/api/v1/capabilities"

# 2. 看自动补读进度：rows 应为已补读历史条数，observed_through 为水位
curl -H "Authorization: Bearer <token>" "http://127.0.0.1:5031/api/v1/messages/recovered/status?account_id=<account_id>"

# 3. 取第一批补读记录，检查 rows 中的 username/author/message 结构
curl -H "Authorization: Bearer <token>" "http://127.0.0.1:5031/api/v1/messages/recovered?account_id=<account_id>&after=0&limit=1"
```

验证判据：步骤 2 返回 `rows > 0` 且步骤 3 能读到连接 WeRC 之前日期的真实消息行，即证明历史可读；再用返回的 `next` 连续翻 2–3 页验证分页；挑一条非文本行核对 `file`/类型字段。

## D. 推荐接入方案（待确认后开发）

数据流：WeRC 自动补读（recovered stream）→ Java 后端历史入库 → 与实时消息统一检索 → AI 上下文构建。

1. 后端新增补读订阅：常驻订阅 `GET /messages/recovered/stream`，保存补读游标（与原生 position 游标分开存），断线用 Last-Event-ID 续传；首次接入从 `after=0` 全量回放。
2. 存储：`wx_message` 增加 `source`（live/history）与 `external_id`（补读稳定 id）字段，唯一键改为 `(account_id, source, external_id)` 或新增历史表后做统一视图；按 `id` upsert、`content_digest` 变化时更新，避免重叠扫描产生重复行。
3. 与实时去重衔接：同一条消息可能既被原生观测又被补读返回。优先用（会话 username + 64 位 native_message_id/server_id）匹配合并，补读行补齐 author；匹配不上时两条都保留但标记来源，检索层按会话+时间+发送人+正文做展示去重。官方明确警告不能仅凭文字/时间合并，故合并只认 ID。
4. 统一消息结构：platform=wechat、conversation_id=username、conversation_name（经 contacts/group-names 补齐）、sender_id=author.id、sender_name（联系人目录补齐，缺失为 null 不猜）、message_id=external_id 或 native_message_id、message_type、content、sent_at、attachments（file 元数据；本体按需走原生/归档媒体接口）、source=history/live。
5. AI 上下文：按 conversation_id + 时间范围检索历史与实时合并结果，取最近 N 条或时间窗内消息拼上下文；明确标注历史可能不完整（historical_complete=false），不向 AI 宣称全量。

## E. 风险与替代方案

- 覆盖范围风险：补读只覆盖本机已保存数据。换机、重装、清理聊天记录后历史会缺失；重要历史应尽早入库到本系统 MySQL 并备份。
- 完整性风险：官方不承诺完整，AI 回答涉及「之前聊过什么」时应带不确定性。
- 权限风险：路线 1/2 只需现有 `messages:read`；路线 3 需要 `exports:create`，若令牌不含需在 WeRC Bot 接入重新签发带该权限的令牌。
- 若真实验证发现补读 rows 为 0 或接口不可用：先查 WeRC 桌面端「会话 → 实时新消息 → 自动补读」进度与来源选择；仍不可行时，替代路径为路线 3 归档导出后离线导入，或微信客户端自带聊天记录迁移/导出后人工导入，不采用解密数据库、注入等不受支持手段。

## 结论

**GO（有条件）**：接口真实存在且为受支持能力，路线 1 可直接复用现有令牌接入 Java 后端。条件是先在本机完成 C 节三步只读验证并回填结果；验证通过后再按 D 节开发历史入库，开发前等待确认。
