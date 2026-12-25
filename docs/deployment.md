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

Windows 采集机（不需要安装 Java）：

1. 在管理后台“采集状态”页登记采集端，得到绑定码（30 分钟内有效，只能用一次）。
2. 从 GitHub Actions 最近一次成功的运行中下载 `WechatCollector-windows`，解压到固定目录，
   双击 `WechatCollector\WechatCollector.exe`。程序没有代码签名，Windows 可能提示来源未知。
3. 填写 WeRC 账号 ID、令牌、后台 HTTPS 地址和绑定码，点“保存并启动”。
4. 需要时勾选“登录 Windows 后自动启动”。关闭窗口后程序留在系统托盘。

配置、进度和日志在 `%LOCALAPPDATA%\WechatCollector`。配置文件里有凭据，不要发给别人。
注销 Windows 或退出微信会停止收消息，只断开远程桌面不影响。

采集端只上传已登记群的消息，每 20 秒上报一次心跳，超过 90 秒没有心跳后台显示离线。
附件和语音转写任务保存在服务器上，采集端领取后从本机 WeRC 读取并上传，失败可在后台重试。
凭据失效或后台连续拒绝时，采集端停在原位置并显示原因，不会跳过消息。

**从旧采集端升级**：先停旧程序，把旧的 `collector.properties` 和两个进度文件复制到
`%LOCALAPPDATA%\WechatCollector`，再启动新程序。已有消息保存在来源实例 `default` 下，
登记采集端时来源实例请留空，否则旧消息会被当成新来源再存一次。
全部换成独立凭据后，清空服务器的 `APP_INGEST_KEY`，旧的共用凭据随即失效。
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

## 升级到 2026-12 版本

1. 先备份数据库、附件目录和加密密钥文件。后端启动时会自动升级表结构（V2 到 V11），升级后不要再手工执行 `sql/schema.sql`。
2. 服务器需要 Java 21。
3. 设置 `APP_API_TOKEN`，启动后在网页创建首个管理员。用 `http://内网IP` 访问时，设置 `APP_COOKIE_SECURE=false`。
4. 检查群登记。未登记的群和私聊不再保存。
5. 首次启动会从数据库建立检索目录，数据较多时需要一段时间，期间可以正常收消息。`APP_INDEX_DIR` 所在磁盘要预留空间，
   Docker 部署已单独挂载 `search-index`。
6. 已收到的群文件会在后台陆续解析。
7. 更换 Windows 采集程序时，先复制旧的配置和位置文件，来源实例保持原值，再在“采集状态”绑定。

需要退回旧程序时，请恢复升级前的数据库备份。