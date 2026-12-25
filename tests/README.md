# 测试说明

## 自动化测试（backend/src/test）

运行：`cd backend && ./mvnw test`（或 `mvn test`）。使用 H2（MySQL 模式）
代替 MySQL，不需要真实 WeRC。

| 测试 | 覆盖 |
| --- | --- |
| WercMessageParserTest | 文字/图片/文件/视频/语音/未知类型解析，position 与账号校验 |
| MessagePersistenceTest | 原始 JSON 保存、游标推进、重复投递去重、DB 失败回滚不推进游标、语音状态、附件元数据、重启续传 |
| WercCollectorTest | Mock SSE：收消息、断线后从持久化游标重连、防重复订阅 |
| AttachmentServiceTest | 附件下载落盘+元数据、失败保留消息并排重试、422 标记 UNSUPPORTED |
| GroupAdminTest | 群、项目、归类筛选、暂停采集、身份有效期重叠、管理接口鉴权 |
| OutboxTest | 审核流程、发送结果映射、临时失败重试、暂停的群不发送 |
| AiReplyTest | @ 触发、延迟确认的 @、免审核、失败重试、AI Key 不外泄 |
| ReportServiceTest | 日报时间范围、不重复生成、失败记录、定时判断 |
| ArchiveTest | 清理预览与确认、清理后不重复入库、保留期、附件文件删除 |
| ApiTest | ingest 鉴权与幂等、查询筛选、分页上限、API Token 鉴权、状态接口 |

2026-12-14 实际运行结果：`mvn clean verify` 成功，**17 个测试全部通过**
（Parser 5、Persistence 5、Collector 2、Attachment 3、Api 2），
打包生成可执行 jar。`sql/schema.sql` 已在 MariaDB 10.11 上实际执行验证：
建库建表成功、重复执行幂等、唯一键与外键生效（MySQL 8 本体未在此环境验证，
脚本使用的是两者兼容的语法子集）。

之后新增的测试（管理后台相关）尚未运行，请以实际执行结果为准。

**注意：以上是 Mock/合成数据测试，不等于真实 WeRC 联调。**
真实联调必须在装有微信 + WeRC 的 Windows 机器上按下面清单执行。

## 真实 WeRC 联调清单（人工，Windows）

前置：微信已登录、WeRC 已授权 Bot、后端按 README 形态 A 启动、
`scripts/verify-werc.ps1` 输出正常。

1. 测试群发文字 → 管理页出现，发送人/群聊/时间正确，`raw_json` 完整。
2. 发图片、文件、视频 → 附件状态依次变 SUCCESS，下载文件能打开，
   大小与原文件一致（图片为 PNG、视频为 MP4 是 WeRC 的规范化结果）。
3. 发语音 → 记录存在，状态 `UNSUPPORTED_PENDING`，其他消息不受影响。
4. 断开 WeRC（退出桌面端）→ 后端日志显示退避重连；群里再发消息；
   重新启动 WeRC → 消息补齐且不重复（查 `wx_message` 无重复 position）。
5. 重启后端 → 从数据库游标续传，不重复、不漏采重启期间 WeRC 已持久化的消息。
6. 拔网线/停 MySQL 一分钟再恢复 → 游标不越过未入库消息，恢复后补齐。
7. 跨机器模式：Linux 服务器 + Windows 采集客户端重复 1–5。

联调结果请记录日期、WeRC 版本、微信版本和每项通过/失败，
不要用 Mock 测试结果代替。
