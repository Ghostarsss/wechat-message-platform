# 常见问题排查

## 后端启动后没有采集，日志说 NOT_CONFIGURED

`WERC_ACCOUNT_ID` / `WERC_TOKEN` 没填。在 WeRC 桌面端「Bot 接入」生成连接配置，
把 account_id 和 token 填到环境变量。先跑 `scripts/verify-werc.ps1`（Windows）
或 `scripts/verify-werc.sh` 验证连通性。

## SSE 反复断开 / stream.closed

- 401：令牌失效或被撤销，重新在 WeRC 签发令牌并更新配置。
- 403：令牌没有 `messages:read` 或账号范围不对，重新授权 Bot。
- WeRC 桌面端退出、微信退出登录、应用锁未解锁都会断流；后端会自动退避重连，
  恢复后从数据库游标续传，不会重复入库。
- 看管理页顶部或 `GET /api/collector/status` 的 `state` / `lastError`。

## 第一次启动把历史消息全采进来了

`WERC_INITIAL_POSITION=0` 表示从 WeRC 已持久化的最早消息补发。只想采新消息：
先用 `scripts/verify-werc.*` 看最新页的 `next_cursor`，填到
`WERC_INITIAL_POSITION` 后再首次启动。注意：数据库里已有游标时该配置不再生效；
要重置请停服务后删除 `wx_cursor` 对应行（消息表唯一键仍防重复）。

## 图片/文件/视频附件一直 FAILED

- 先看 `wx_attachment.last_error` 和管理页详情。
- 429：WeRC 同时只允许一个媒体下载，本项目已串行化，等待重试即可。
- 422 / 状态 UNSUPPORTED：该消息元数据不受 WeRC 支持，不会再重试。
- 404：WeRC 缓存过期且原媒体已不可下载（超过 24 小时且微信本地无缓存）。
- 令牌缺 `media:write`/`media:read`：重新授权 Bot 时确认媒体权限。
- 手动重试：管理页详情点「重试下载」，或
  `POST /api/attachments/{id}/retry`（带 X-Api-Token）。

## 语音消息

第一阶段不处理语音：记录和原始 JSON 会保存，状态 `UNSUPPORTED_PENDING`，
不影响其他消息。后续阶段可基于 `raw_json` 和 position 再接语音接口。

## 群消息发送人为空

WeRC 实时群消息作者可能先以 `author.id=null, source=unknown` 投递，
后台确认后更新 WeRC 自己的记录但不重复投递。本项目保存的是首次投递的原始行，
发送人可能暂时为空；原始 JSON 完整保留，后续可按 position 回读补齐。

## MySQL 连接失败

- 确认 MySQL 8 已启动、已执行 `sql/schema.sql`、账号密码与环境变量一致。
- Docker Compose 模式下后端连的是容器名 `mysql`，不要把 DB_HOST 改成 127.0.0.1。
- 字符集必须是 utf8mb4，否则 emoji/生僻字入库会报错或变问号。

## 跨机器模式收不到消息

- 服务器端必须设置 `APP_INGEST_KEY`，采集客户端 `server.ingest-key` 与之相同。
- 服务器端 `WERC_ENABLED=false`（不要让 Linux 服务器去连 Windows 的 127.0.0.1）。
- 采集客户端日志看 ingest HTTP 状态：401 是 key 不对，503 是服务器没设 key，
  连接超时检查服务器防火墙/HTTPS 反向代理是否放行 `/api/ingest/**`。
- 采集客户端的 `collector-position.txt` 只在服务器返回 200 后推进；
  删掉它会从 `collector.initial-position` 重新推送，服务器靠唯一键去重。

## 管理页打开但接口 401

设置了 `APP_API_TOKEN` 时，点页面上的「设置 API Token」填入相同值。

## 安全提醒

- 不要把 WeRC 的 5031 端口映射到公网；它只应监听本机回环。
- 后端对公网提供服务时必须设置 `APP_API_TOKEN` 和 `APP_INGEST_KEY`，
  并通过 HTTPS 反向代理访问。
- Token、ingest key、数据库密码只放环境变量，不要提交到 Git。
