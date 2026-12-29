# WeRC 接口对接说明（本项目实际使用的契约）

来源：WeRC 官方仓库 `docs/bot-client.md` 与 `contracts/openapi.json`
（https://github.com/RulerCor/WeRC ，核对版本 v1.2.16）。以下只列本项目用到的接口，
没有凭空猜测字段。

## 认证与地址

- 本机 HTTP API 默认 `http://127.0.0.1:5031`，只监听回环地址。
- 所有接口 `Authorization: Bearer <token>`。令牌在 WeRC 桌面端
  「Bot 接入 → 启动并授权 Bot」后生成的连接配置里，与 `account_id`、地址一起提供。
- 本项目需要 `messages:read`、`media:read`、`media:write`；自动语音转写额外需要 `operations:create`
  （media:write 用于触发 WeRC 下载并缓存附件本体，不发送任何消息）。
  发送已批准的消息需要 `messages:send`、`operations:create`、`messages:execute`，只调用
  `POST /api/v1/messages/send-text`，并携带固定的 `Idempotency-Key`。
- `GET /api/v1/events/stream`（`events:read`）：收到 `receive.author_updated` 后，按
  `payload.position` 重新读取该行，补全发送人和 `mentions`。

## 原生消息流（主通道）

```
GET /api/v1/messages/native/stream?account_id={account_id}&after={position}
Authorization: Bearer {token}
Accept: text/event-stream
Last-Event-ID: {position}        # 重连时覆盖 after
```

- `message.received` 事件的 SSE `id` 是产品消息 **position**；`data` 是消息行 JSON。
- `receive.status` 报告连接 epoch、缺口与丢弃数，不代表历史已补齐。
- `stream.closed` 报告鉴权/读取错误，随后流结束，客户端应退避重连。
- 默认 `after=0` 从 WeRC 已持久化的最早消息补发。
- **position 与平台事件流 `/api/v1/events/stream` 的 `event_id` 是两个不同游标，禁止混用。**
  本项目只保存 position。

## 短轮询（备用通道，WERC_MODE=POLLING）

```
GET /api/v1/messages/native?account_id={account_id}&after={position}&limit=100
→ {data: [消息行...], next_cursor, cursor, historical_complete:false,
   data_mode:"native_observations"}
```

`after=-1` 取最新页，可用来查看当前尾部 position（只想采新消息时把
`next_cursor` 填到 `WERC_INITIAL_POSITION`）。`limit` 最大 100。

## 消息行结构

```json
{
  "position": 4821,
  "message_type": 1,
  "app_subtype": 6,
  "author": {"id": "wxid_member", "source": "wechat_message_database"},
  "mentions": {"member_ids": [], "all": false, "source": "wechat_message_database"},
  "file": {"name": "example.pdf", "size_bytes": 1234, "extension": "pdf"},
  "quote": {"reply_text": "...", "target": {"conversation": "...", "server_id": "..."}},
  "card": {"kind": "link", "title": "...", "description": "...", "url": null},
  "payload": {
    "schema_version": 3,
    "account_id": "acct_...",
    "id": "observation-id",
    "sender_id": "登录身份（不是作者，不能当发送人）",
    "target_id": "group@chatroom",
    "observed_at": "2026-12-14T20:00:00+08:00",
    "route": {"sender": "...", "receiver": "...", "conversation": "group@chatroom"},
    "message": {
      "sequence": 1,
      "native_message_id": "9007199254741999",
      "message_type": 1,
      "text": "文字正文（非文字类型为空）",
      "metadata": "非文字类型的有界原始元数据，可能含敏感媒体标识"
    }
  }
}
```

字段使用约定（与官方文档一致）：

- 群聊 ID 用 `payload.route.conversation`；发送人用 `author.id`
  （群消息刚到达时可能为 `null`/`unknown`，WeRC 后台确认后只更新原记录、
  不重复投递 `message.received`；本项目保留原始 JSON，后续阶段可按 position 回读补齐）。
- 不要用 `payload.route.sender`、登录账号或昵称猜发送人。
- `native_message_id`、`server_id` 是 64 位 ID 字符串，必须按字符串保存，不能转 double。
- `metadata` 可能含敏感媒体标识：本项目只存入 `raw_json`，不写日志。

## 消息类型（message_type）

| 值 | 含义 | 本项目处理 |
| --- | --- | --- |
| 1 | 文字 | 正文入 `content_text` |
| 3 | 图片 | 附件 IMAGE，POST+GET 下载 PNG |
| 34 | 语音 | 附件 VOICE，GET 下载 WAV 后离线转写；WeRC 尚未缓存时返回 404，本项目短间隔重试 |
| 37/42/48/50 | 好友请求/名片/位置/通话 | 存原始记录 |
| 43 | 视频 | 附件 VIDEO，POST+GET 下载 MP4（≤16MiB） |
| 47 | 表情 | 存原始记录（第一阶段不下载表情本体） |
| 49 | 应用卡片 | `app_subtype=6` 或带 `file` 元数据时按 FILE 附件下载；其余存原始记录，标题入 `content_text` |
| 62 | 会话短视频 | 同 43 |
| 10000/10002 | 系统消息 | 存原始记录 |
| 其他 | 未知 | 存原始记录，不丢弃 |

## 附件本体（两步）

```
POST /api/v1/messages/native/{position}/{image|file|video}?account_id={account_id}
GET  /api/v1/messages/native/{position}/{image|file|video}?account_id={account_id}
```

- POST 触发 WeRC 从微信下载并加密缓存（24 小时），GET 读取缓存字节；
  GET 不会触发下载。缓存过期返回 404，需要重新 POST。
- 图片返回规范化 PNG；视频返回原始 MP4；文件返回原始字节，
  `Content-Disposition` 带原始文件名。
- 大小上限：图片/文件 8MiB，视频 16MiB。
- `422 RECEIVED_MEDIA_INVALID`（`retryable=false`）表示类型/元数据不支持，不要原样重试；
  `429` 表示另一媒体下载正在进行，稍后重试。本项目据此区分
  `UNSUPPORTED` 与可重试 `FAILED`。
- 因为缓存只有 24 小时，本项目在消息入库后立即下载，并对失败做退避重试。


## 语音转写（WeChatBot 本机离线 ASR）

WeChatBot v1.2.16 契约明确提供：
- `GET /api/v1/audio/asr-status`：检查本机 ASR 组件和已安装模型；
- `POST /api/v1/audio/transcribe`：使用 `source: {kind:"received", position}` 转写已接收语音，返回 `text` 与分段结果。请求要求 `media:read`、`operations:create`，模型必须先安装；识别在 WeChatBot 本机执行，最大 600 秒。
- Java 在 WAV 附件下载成功后异步调用该接口，成功文本写入 `wx_message.content_text`，并将处理状态更新为 `TRANSCRIBED`。识别失败不影响消息和音频入库。
- 工作台每 4 秒静默刷新消息、每 20 秒刷新会话列表；保留已有行节点，不清空表格，因此不会整页闪屏。
- 识别结果为机器转写，重要客户信息仍应人工校对。

## 朋友圈（WeChat-Reception 本地缓存）

后台管理接口透传采集端朋友圈读取（令牌需 `moments:read`；实时窗口
`view_id` 由后台经采集端 `POST /api/v1/live/prepare`（需 `moments:read`
或 `sessions:read` 任一）自动获取并缓存，提前 60 秒失效、过期清缓存
重试一次，前端不再传入；只读本地缓存，不向微信服务器拉取）：

- `POST /api/admin/moments/live`：`{cursor?, query?{text,author,from,until,contentType,id,authorEnterpriseOnly}}`，
  `authorEnterpriseOnly=true` 只看企业微信联系人（`@openim`），`id` 按动态 ID 过滤。
- `POST /api/admin/moments/live/detail`：`{snsId}` 按 ID 查一条，缓存没有返回 404。
- `GET /api/admin/moments/authors`：作者候选，从朋友圈列表分页聚合
  （username/昵称/企微标记/条数，最多 20 页；动态本身不带作者昵称，
  昵称仅在同 username 出现在点赞/评论时补齐，可能为 null）。
- `GET /api/admin/moments/media?id=&rowId=&username=&slot=&variant=&download=`：
  朋友圈图片/视频代理。后台按动态 anchor（列表行 `anchor.id/row_id/username`）
  + `slot`（`details.media[].slot`）+ `variant`（`thumbnail|original|live_video`，
  实况图视频段）调采集端 `POST /api/v1/moments/media` 载入（令牌需
  `moments:read` + `media:read`）拿 manifest，再 `POST /api/v1/moments/media/content`
  流式转发字节；`download=1` 为附件下载，否则 inline 供 img/video 播放。
  媒体直链/密钥不离开采集端。评论/点赞在列表与详情直接渲染
  （`details.likes/comments`，仅本地缓存到的互动）。

## 语音回填错误码

采集端语音读取失败带 `VOICE_*` 错误码，后台透传到附件 `last_error` 并据此重试：
`VOICE_NOT_FOUND` / `VOICE_MEDIA_DB_NOT_FOUND` / `VOICE_CONTEXT_CHANGED` 可重试
（在微信里播放后或绑定数据源后可能恢复）；`VOICE_DB_DECRYPT_FAILED` /
`VOICE_DB_SCHEMA_UNSUPPORTED` / `VOICE_ANCHOR_MISMATCH` / `VOICE_SILK_INVALID` /
`VOICE_SOURCE_AMBIGUOUS` 不重试，附件标 `UNSUPPORTED`。

文件消息中间阶段的空观测（type 49、无文件名无卡片）采集端已抑制，
后台解析层再防一层：标记 `EMPTY_APP_OBSERVATION` 并跳过入库、推进游标。
