# 管理页面

第一阶段不单独构建前端工程。管理页面是后端内置的静态页
（`backend/src/main/resources/static/index.html`，无外部 CDN 依赖），
后端启动后打开 http://127.0.0.1:8080 即可：

- 消息列表：时间、群聊、发送人、类型、内容、position、状态
- 筛选：群聊、消息类型、发送人、关键字、时间范围，分页
- 详情：附件列表（状态/大小/下载/重试）+ 原始 JSON
- 顶部显示采集状态（连接状态、已持久化 position、最近错误）

如果设置了 `APP_API_TOKEN`，点页面上的「设置 API Token」填入。
管理后台页面是 `admin.html`，每个标签页对应一个 `admin-*.js` 文件，说明见 `docs/admin.md`。

后续阶段做 Vue 前端时直接对接 `/api/messages` 等接口即可。
