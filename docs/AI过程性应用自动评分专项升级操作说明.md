# AI 过程性应用自动评分专项升级操作说明

## 发布前确认

仅在[专项验收报告](AI过程性应用自动评分专项修复与验收报告.md)确认通过并收到正式交付 SHA 后操作。本次更新 Backend、Model-service、Frontend。无需修改数据库结构、生产环境变量、MySQL 与 Redis 容器或原有资源配额。本次文档随候选源码留在本地，正式发布 SHA 由完成审批的提交生成。

原部署为 `/opt/ai-code-grading-release-6355a65`，Compose 项目名为 `ai-code-grading`，MySQL 宿主机端口保持 3306。原 `.env`、`docker-compose.override.yml`、`site-upgrade.yml`、MySQL 和 Redis 数据卷、Worker SQLite 卷及 `/data/ai-grading` 原附件保持原挂载。现场不同时由运维换成核验过的路径和项目名。

先从运行中的后端容器读取 Compose 文件列表。命令示例中的容器名为 `ai-code-grading-backend-1`，现场如有自定义名称，换成实际名称。后续每条 Compose 命令都应使用实际文件及顺序；若现场另用了资源覆盖文件，也需沿用。常驻数据、外部证书等如果通过相对路径挂载，先核实解析后的宿主机绝对路径，在新工作目录继续指向原位置。普通应用构建目录和已复制的 `.env` 则随新工作目录切换。

```sh
docker inspect --format '{{ index .Config.Labels "com.docker.compose.project.config_files" }}' ai-code-grading-backend-1
```

本说明从各版本工作目录显式加载 `.env`。请使用未另行导出站点变量的运维终端，防止 Shell 中的同名变量覆盖文件值。合并配置可能含凭据，仅在现场终端查看。

## 准备和切换

1. 开始维护窗口，关闭学生和教师入口。保持旧 Backend 与 Worker 运行，等待评分、回调和待上报用量排空。核对数据库待评分任务、Redis 待处理消息和 Worker 待回调数量。保留旧 Commit、三项旧应用镜像 ID 及镜像归档。备份及队列检查命令见原手册第 2、5、6 节。[生产环境升级与回滚操作手册](生产环境升级与回滚操作手册.md)
2. 在旧部署目录获取批准的版本。下列 `FINAL_SHA` 是需要替换的占位文本。核对结果必须与正式交付 SHA 相同。

```sh
cd /opt/ai-code-grading-release-6355a65
```

记录当前 MySQL 映射。学校服务器应返回 `0.0.0.0:3306`、`127.0.0.1:3306` 或现场绑定地址的 `3306`，以维护窗口前的记录为准。输出如与记录不同，先核对 `.env` 和现场覆盖配置。

```sh
docker compose --env-file .env -p ai-code-grading -f docker-compose.yml -f docker-compose.override.yml -f site-upgrade.yml port mysql 3306
```

记录 MySQL、Redis 容器 ID。需要核对具体挂载时，用查到的实际容器 ID 替换 `MYSQL_CONTAINER_ID`、`REDIS_CONTAINER_ID`，查询名称、来源和目标路径。升级后重复检查，容器 ID、MySQL 端口和挂载应与原记录一致。

```sh
docker compose --env-file .env -p ai-code-grading -f docker-compose.yml -f docker-compose.override.yml -f site-upgrade.yml ps -q mysql redis
```

```sh
docker inspect --format '{{.Name}} {{range .Mounts}}{{.Type}} {{.Name}} {{.Source}} -> {{.Destination}} {{end}}' MYSQL_CONTAINER_ID REDIS_CONTAINER_ID
```

```sh
git fetch origin refs/heads/main
```

```sh
git worktree add --detach /opt/ai-code-grading-release-ai-process FINAL_SHA
```

```sh
git -C /opt/ai-code-grading-release-ai-process rev-parse HEAD
```

```sh
cp -p .env docker-compose.override.yml site-upgrade.yml /opt/ai-code-grading-release-ai-process/
```

3. 用旧目录停止应用。在维护窗口内保持外部入口关闭，避免同时用两套 Backend 和 Worker。

```sh
docker compose --env-file .env -p ai-code-grading -f docker-compose.yml -f docker-compose.override.yml -f site-upgrade.yml stop frontend model-service backend
```

4. 在无应用写入时，从同一切点备份 MySQL、Redis、原附件和 Worker SQLite。核对备份退出码与校验值，再做隔离恢复验证。若需要短暂停止 Redis 取得物理备份，完成后用原容器的 `start redis` 恢复，并检查原卷及持久化状态。进入新版目录前确认仅有获准恢复的任务。若仍有来源不明的历史待处理任务，使用原手册的维护覆盖配置保持调度关闭和 Worker 停止，查明后再恢复服务。

5. 进入新版目录，核对配置并构建。使用原项目名和原覆盖文件。若临时应用了维护覆盖，仍须保持它生效，直到学校允许恢复派发。下列命令是队列已核清后使用的常规应用升级命令。

```sh
cd /opt/ai-code-grading-release-ai-process
```

```sh
docker compose --env-file .env -p ai-code-grading -f docker-compose.yml -f docker-compose.override.yml -f site-upgrade.yml config --quiet
```

```sh
docker compose --env-file .env -p ai-code-grading -f docker-compose.yml -f docker-compose.override.yml -f site-upgrade.yml build backend model-service frontend
```

```sh
docker compose --env-file .env -p ai-code-grading -f docker-compose.yml -f docker-compose.override.yml -f site-upgrade.yml up -d --no-deps --no-build --pull never backend
```

```sh
docker compose --env-file .env -p ai-code-grading -f docker-compose.yml -f docker-compose.override.yml -f site-upgrade.yml logs --tail=100 backend
```

确认后端连接了原 MySQL 与 Redis、历史成绩可查询，再启动同一版本的 Worker 和前端。

```sh
docker compose --env-file .env -p ai-code-grading -f docker-compose.yml -f docker-compose.override.yml -f site-upgrade.yml up -d --no-deps --no-build --pull never model-service frontend
```

```sh
docker compose --env-file .env -p ai-code-grading -f docker-compose.yml -f docker-compose.override.yml -f site-upgrade.yml ps
```

使用新版目录重复查询 MySQL 映射，结果应与升级前一致。

```sh
docker compose --env-file .env -p ai-code-grading -f docker-compose.yml -f docker-compose.override.yml -f site-upgrade.yml port mysql 3306
```

## 小范围验收与回滚

确认 Worker 和模型网关并发均为 3、`worker_store.writable` 为 `true`。若现场 Worker 仅在容器内部监听，用运维手册中的容器内探针执行同一检查。

```sh
curl -fsS http://127.0.0.1:8000/health
```

用测试作业核对模板下发、AI 过程独立阶段、系统交互性人工评分及发布后的学生可见性，再核查历史成绩和原附件。需要使用真实模型完成校方现场验证时，先取得单独授权。确认无误后恢复教学入口。

如需回滚，先停写和排空，保存故障现场。用隔离副本验证旧版对新版评分快照、Redis 消息、SQLite 检查点和发布绑定的兼容性，尤其是新版 AI 过程检查点和新增的复核版本。未确认兼容前保持旧 Worker 停止。通过后停止新版应用，进入原目录恢复旧应用镜像。

在新版目录停止三项应用后，再切回旧目录。

```sh
cd /opt/ai-code-grading-release-ai-process
```

```sh
docker compose --env-file .env -p ai-code-grading -f docker-compose.yml -f docker-compose.override.yml -f site-upgrade.yml stop frontend model-service backend
```

```sh
cd /opt/ai-code-grading-release-6355a65
```

使用已核验的旧镜像归档绝对路径替换 `OLD_IMAGE_ARCHIVE.tar`，然后按原手册第 11 节将三个本地服务固定到归档的镜像标签及 ID，再启动应用。

```sh
docker image load -i OLD_IMAGE_ARCHIVE.tar
```

用升级前归档的 `rollback-images.yml` 的绝对路径替换 `ROLLBACK_OVERRIDE_YML`。

```sh
docker compose --env-file .env -p ai-code-grading -f docker-compose.yml -f docker-compose.override.yml -f site-upgrade.yml -f ROLLBACK_OVERRIDE_YML up -d --no-deps --no-build --pull never backend model-service frontend
```

若需要回到备份切点，先在独立实例恢复同切点的四项数据，校验后切换入口，并核算恢复点之后的业务增量。禁止清空 Redis、删除卷或把备份 SQL 覆盖导入正在使用的生产库。
