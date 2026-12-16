# 生产部署、迁移与恢复

## 服务边界

一个 Java 21 进程运行 Spring Boot 3.5。入口 `Main` 显式装配模块，`--migrate` 使用独立的非 Web 启动类。导入过程不启动 HTTP、Telegram 轮询或任何统计、发送计划。

| 模块 | 主要职责 |
| --- | --- |
| WebModule、web、SecurityModule | Spring MVC、原有 JSON 契约、请求大小与来源检查、登录、会话与权限 |
| StatsService、TaskWorkflows、reporting | 分页完整性、日报计费、历史报表与全状态工作流投影 |
| ai、HourlyMonitoring、delivery | AI 任务限时与取消、小时错误和 Pending 监控、接收目标去重 |
| WorkerModule、WorkerSchedules、WorkerService | 作业互斥、Spring 定时任务、跨模块编排、日报投递 |
| StorageModule、persistence | HikariCP、Spring JDBC、Flyway、快照版本检查、数据库会话锁与导入 |

生产只从 PostgreSQL 读取持久化业务数据。前端偏好仍在浏览器中。短期 AI 任务、预览、正在运行的作业、最近日志、登录会话与进程内重试次数在重启后清空。已确认的日报和小时投递记录、接收人和 Telegram offset 持久保存。导入只覆盖旧服务实际保存过的数据，不重建历史 P0 任务明细。

### 数据表与故障语义

- `worker_state` 保存配置、Telegram 目录、日报、小时错误和小时 Pending 投递状态。原文 JSON 保留数值精度。更新要求数据库版本仍与读取时一致，冲突时拒绝旧实例覆盖。
- `daily_stats` 追加完整日汇总，`current_daily_stats` 按数据源指纹和日期选取有效版本。原生拉取优先于历史导入，同源旧文件按版本和时间排序。正常查询不依赖远程文件服务。可选的远程副本仅包含每日汇总，无法恢复机器人凭据和投递记录。
- `legacy_import` 保存迁移进度和旧状态文件摘要。导入时先校验旧状态并在一个事务内写入，再按汇总逐份提交。下载中断时只需对同一份冻结数据重跑导入。失败未完成的数据库不能启动主服务。源文件有变动时，用独立空库重新迁移最终快照，避免混入过期投递记录。
- PostgreSQL 直连的独立连接持有会话级 advisory lock，同一个数据库只允许一个主服务或一个导入器。禁止在此连接前使用事务级连接复用。失去锁时服务关闭，由 Compose 重启并重新加载所有状态。PgBouncer 等代理需使用会话模式。不同数据库之间的锁互不影响，演练一律关闭调度。
- 日报和小时发送前持久化 `sending`，成功后更新为 `sent`。外部调用超时或结果不确定时不会自动重发。对 `sending` 和 `needs_review` 先核对 Telegram，再决定是否手动补发。整点监控没有跨重启补发机制，选择两个整点之间切换。

## 新部署与访问

在项目根目录运行 `sh deploy/init-env.sh`。它保留已有非空设置，为 PostgreSQL 管理员、应用角色和网页管理员生成独立密码。用 `docker compose config -q` 检查语法，避免在共享日志中打印展开后的配置。PostgreSQL 只接入内部网络，应用角色 `foya` 不能创建其他角色或数据库。只在空卷初始化时执行 `deploy/01-worker.sql`。修改已有数据库密码时需要同步实际角色与环境变量。

```sh
sh deploy/init-env.sh
docker compose up -d --build --wait
docker compose ps
```

空库首次安装后在网页配置 P0、价格、Telegram。使用外部 PostgreSQL 时可直接运行 JAR，设置 `FOYA_DB_URL`、`FOYA_DB_USER`、`FOYA_DB_PASSWORD` 和 `FOYA_ADMIN_PASSWORD`。Flyway 需要在目标 schema 创建表、索引和视图的权限。跨主机数据库连接应校验证书。复用已迁移的数据库无需旧文件。

| 配置 | 行为 |
| --- | --- |
| FOYA_ADMIN_USER / FOYA_ADMIN_PASSWORD | 默认账号 admin。口令至少 12 个字符，最多 72 字节。管理员口令缺失时拒绝启动 Web 服务 |
| FOYA_HTTP_BIND / FOYA_PORT | Compose 默认发布到 127.0.0.1 的 8080 端口 |
| FOYA_SECURE_COOKIE / FOYA_FORWARD_HEADERS | 仅在受信任 HTTPS 代理后设置为 true / framework，并隔离应用原始端口 |
| FOYA_DATA_DIR | 旧数据来源，JAR 默认 ./data，容器默认 /app/data，只读挂载 |
| FOYA_SCHEDULING_ENABLED | false 停止定时拉取、Telegram 登记和自动发送，手动管理 API 仍保留 |
| FOYA_REMOTE_MIRROR | true 在 PG 写入成功后继续上传原远程服务，上传失败会记录警告 |
| P0_API_KEY / P0_API_KEY_FILE / TELEGRAM_BOT_TOKEN / P0_UUID_API_KEY / LLM_API_KEY | 旧环境密钥需要单独保留。使用密钥文件时需在容器内保持路径可读并显式传入文件变量 |

后台使用表单登录和 30 分钟空闲会话。登录校验 CSRF，注销使用 `POST /api/logout`。受保护的 JSON 接口也可使用 HTTPS Basic。写操作沿用 `X-Requested-With: foya-admin`。公开业务查询清单见 [README](../README.md)。公开查询按业务要求提供任务结果和价格信息，发布前确认这些字段允许对外访问。

### 当前 VPS

- 管理入口为 [HTTPS 登录页](https://api.allenflux.tech:9443/login)，复用现有域名证书。原站点的 443 配置保持独立。Nginx 站点模板在 `deploy/foya-worker.nginx.conf`。其他机器使用前应替换域名、证书路径和监听端口。
- 8080 保留原业务查询地址，网页转到 HTTPS。公开查询路径中的写操作（如 PUT /api/mappings）在明文入口不接受任何凭据。管理客户端请直接使用 HTTPS，不要在 8080 发送管理密码。对接程序优先直接使用 9443。应用实际发布到 `127.0.0.1:18082`。Nginx 只对登录和携带 Authorization 的请求限速，清理转发头并停用包含查询参数的访问日志。
- 在 VPS 上从 `/root/foya-worker` 操作 Compose。配置和登录口令位于受限的 `.env`。源码和制品按版本放在 `/root/foya-worker-releases`，线上 Compose 指向对应的版本目录。更新时使用已测试的镜像标签，保留上一个镜像和配置。
- 先检查 `/health`，再使用管理员凭据检查 `/actuator/health/readiness`、`/actuator/prometheus` 与 `/v3/api-docs`。监控包括 HTTP、JVM、连接池、`foya_job_running`、`foya_job_completed_total`、`foya_job_failed_total`、`foya_worker_errors_total`。错误计数随进程重启归零。部署时关注数据库可用性、作业失败、投递待核实、磁盘和备份时间。

## 从旧文件版升级

1. 记录旧镜像和部署配置，在同一 Compose 项目中保留 `aiapi-data`。异机迁移请先复制旧卷内容到新机对应卷，保留 UID 10001 的读取权限。不要用空卷替代真实数据。保存旧 `.env` 中的变量，尤其是 P0 端点、时区、时间格式和密钥，它们影响数据源指纹。
2. 先在独立演练库运行导入。使用 `FOYA_SCHEDULING_ENABLED=false`，仅在隔离端口核对结果。演练库中的投递记录可能在切换前过期，正式导入使用新数据库。需要预热时只迁移已验证的统计表、序列和对应 Flyway 记录，排除 `worker_state` 和 `legacy_import` 的数据。
3. 检查 `/api/status` 无运行任务，并确认整点发送已完成。停旧服务，冻结和备份最终卷。保留原容器配置和镜像。安装新版文件和 Compose 配置后执行以下步骤。

```sh
sh deploy/init-env.sh
docker compose config -q
docker compose build aiapi-stat
docker compose up -d --wait postgres
# 示例要求至少 57 个可用日期。其他部署使用实际基线。
docker compose run --rm --no-deps aiapi-stat --migrate --all-revisions --min-days=57
```

4. `--migrate` 默认读取五类已存在的状态文件、本地 cache 及远程各口径每日最新版本。加 `--all-revisions` 读取所有匹配版本。仅本地迁移使用 `--local-only`。远程导入默认至少要求 1 个可用日期。只有确认没有历史汇总时才使用 `--min-days=0`。至少需要旧状态文件或本地汇总。早期 v1 口径单独归档，避免旧去重规则干扰现有日报。
5. 比对配置、价格、订阅、最近投递、统计日期、工作流映射和历史日报。无误后启动 `docker compose up -d --no-build --wait aiapi-stat`。确认旧实例已停止，检查登录、读写权限、健康状态与定时任务计划。保留旧卷，不要执行 `docker compose down -v`。

## 备份与异机恢复

`deploy/backup.sh` 在 Linux Compose 主机从数据库创建自定义格式归档，在发布前验证目录、可用空间、归档目录、全部数据块和 SHA-256。默认备份目录为 `/root/foya-worker-backups/postgres`，权限为 0700，文件为 0600。备份包含配置内的密钥。独立保存私有部署环境、镜像和代理配置。备份不会自动删除，需制定容量、保留期限和加密异地保存策略。

```sh
# 从 /root/foya-worker 安装。路径不同先修改 systemd 单元。
chmod 700 deploy/backup.sh
install -m 0644 deploy/foya-backup.service deploy/foya-backup.timer /etc/systemd/system/
systemctl daemon-reload
systemctl start foya-backup.service
systemctl enable --now foya-backup.timer
systemctl list-timers foya-backup.timer
journalctl -u foya-backup.service -n 10 --no-pager
```

每日上海时间 03:37 备份。以下恢复流程使用**新的独立空卷**，不在运行中的数据库上覆盖。先准备同版本代码与原有业务环境变量，设置 `BACKUP` 为解包后的备份目录绝对路径。

```sh
(cd "$BACKUP" && sha256sum -c SHA256SUMS)
sh deploy/init-env.sh
docker compose up -d --wait postgres
docker compose exec -T postgres pg_restore -U postgres -d foya_worker \
  --exit-on-error --single-transaction < "$BACKUP/foya_worker.dump"
FOYA_SCHEDULING_ENABLED=false docker compose up -d --build --wait aiapi-stat
```

验证摘要和管理状态。旧服务如果在备份后仍继续运行，冻结最终状态并重新迁移最新数据库，或人工核对缺口。确保旧调度已停再启用新服务，避免重复投递。只复制应用或重建空数据库无法保留数据。

## 回滚

切换失败时先停新服务。若尚无新投递和配置变更，恢复冻结的旧环境、原 Compose 配置、原镜像和旧卷。恢复旧版 8080 端口前，先移除新 Nginx 站点的 8080 监听并执行 `nginx -t` 和受控重载。旧版不含登录保护，回滚期间限制管理入口。若新服务已经产生投递、退订或配置变更，保留新库，先核对差异，优先修复新版或恢复到兼容的 PG 版本。直接重新启用过期的文件卷会丢失增量并可能重复发送。

当前架构为单实例、单 PostgreSQL 主库。同机备份可以恢复进程和数据卷故障。机器整体损坏时需要独立保存的备份。需要跨主机容灾时，另行部署异地备份、持续归档、数据库故障转移和外部告警，并定期验证恢复时间与数据缺口。
