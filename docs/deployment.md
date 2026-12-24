# 部署说明

三种部署形态，按你的机器情况选一种。

## 形态 A：同机直连（推荐起步）

WeRC、微信、Spring Boot、MySQL 都在同一台 Windows 电脑。

1. 安装 JDK 21+、MySQL 8、Maven 3.9+（或用项目自带 `backend/mvnw`）。
2. 创建数据库：`mysql -uroot -p < sql/schema.sql`。表结构由后端启动时自动创建和升级。
3. 在 WeRC 桌面端登录微信 →「Bot 接入」→ 启动并授权 Bot，复制连接配置。
   各功能需要的令牌权限和管理后台的开启方法见 [admin.md](admin.md)。
4. 设置环境变量（PowerShell 示例）：

```powershell
$env:DB_PASSWORD="你的MySQL密码"
$env:WERC_ACCOUNT_ID="acct_xxxxxxxx"
$env:WERC_TOKEN="Bot令牌"
$env:APP_API_TOKEN="随机长字符串"
# 只采新消息时，先用 scripts\verify-werc.ps1 查 next_cursor 再填：
# $env:WERC_INITIAL_POSITION="12345"
```

5. 启动：`scripts\start.bat`，浏览器打开 http://127.0.0.1:8080
6. 在测试群发一条文字/图片/文件，管理页应能看到，附件状态变 SUCCESS。

## 形态 B：跨机器（Windows 采集 + Linux 服务器）

WeRC 在 Windows，Spring Boot + MySQL 在 Linux。**不要**让 Linux 服务器
直接访问 Windows 的 127.0.0.1（WeRC 只监听回环，也不应暴露到公网）。

Linux 服务器：

```bash
export DB_PASSWORD='...'
export APP_API_TOKEN='随机长字符串'
export APP_INGEST_KEY='另一个随机长字符串'
export WERC_ENABLED=false
docker compose up -d --build     # 或按形态 C 手工部署 jar
```

并用 Nginx/Caddy 等把后端放到 HTTPS 后面（ingest 携带消息内容和 key，
明文 HTTP 不可接受，内网测试除外）。

Windows 采集机：

1. 安装 JDK 17+。
2. 复制 `config/collector.properties.example` 为 `collector/collector.properties`，
   填 WeRC 的 account_id/token、服务器地址和 ingest key。
3. 运行 `scripts\run-collector.bat`。建议用 Windows 任务计划程序或
   NSSM 等把它做成开机自启服务；位置文件 `collector-position.txt`
   保证重启后续传，服务器靠唯一键去重。

采集客户端行为：订阅本机 WeRC SSE → 逐条 POST 到
`/api/ingest/messages`（失败退避重试，服务器 200 后才推进本地位置）→
图片/文件/视频再从 WeRC 下载本体并上传到 `/api/ingest/attachments`。

## 形态 C：Linux 手工部署 jar（不用 Docker）

```bash
mysql -uroot -p < sql/schema.sql
cd backend && ./mvnw -DskipTests package
export DB_PASSWORD='...' APP_API_TOKEN='...' APP_INGEST_KEY='...' WERC_ENABLED=false
java -jar target/wechat-message-platform-1.0.0.jar
```

生产环境建议用 systemd 托管，`WorkingDirectory` 指向部署目录，
附件目录 `APP_STORAGE_DIR` 和日志目录给足磁盘并纳入备份。
数据库与附件目录要一起备份：消息在 MySQL，附件本体在磁盘。

## 配置项速查

见 `config/application-example.yml` 与 `backend/src/main/resources/application.yml`
注释。关键项：`WERC_ENABLED`、`WERC_BASE_URL`、`WERC_ACCOUNT_ID`、`WERC_TOKEN`、
`WERC_MODE`（SSE/POLLING）、`WERC_INITIAL_POSITION`、`DB_*`、
`APP_STORAGE_DIR`、`APP_API_TOKEN`、`APP_COOKIE_SECURE`、`FORWARD_HEADERS`、`APP_INGEST_KEY`、`SERVER_PORT`。

## 日志

控制台 + `logs/wechat-message-platform.log`（可用 `LOG_FILE` 改路径）。
日志不输出 token 和消息正文，只记录 position、类型、会话和状态。
