# AI 过程性应用自动评分最终发布审查报告

审查基线为学校生产版 `6355a650c559d7b5120c6e73b462dd1e084331c4`，本地 `main` 为 `03a2dc8cc4c7ffd62dbe4e42b90e795ed3f2abf7`，其上为本次待提交文件。发布审查结果以隔离环境和当前候选源码为准。

**审查结论：可进入人工封版。** 审查中新复现的历史成绩绑定问题已修复，Java 103 项测试全部通过。三项本机 Python 失败已完成基线对照，均未构成候选版本回归。当前正式交付 SHA 尚未生成。等待人工批准提交及发布后，再执行现场小范围验收。

## Python 本机失败用例

| 用例 | 根因与生产版对照 | 发布影响 |
| --- | --- | --- |
| `test_changed_file_applies_to_next_job_without_changing_inflight_job` | 测试用空评分标准、空源码调用 `/score`，同时模拟旧 `score_with_workflow`。两个版本的实际入口都使用 `score_configured`。空评分标准会跳过源码评分，旧模拟方法从未进入，等待事件超时。 | 生产版和候选版均复现。另用有效源码、实际分阶段入口和本地模拟模型调用验证，两版都保留在途任务的配置快照，后续请求读取新配置。该失败不构成本次回归。 |
| `test_explicit_empty_key_clears_old_environment_key` | 使用空评分标准时没有模型调用，响应自然没有 `fallback_reason`，旧断言因此抛出 `KeyError`。两版健康检查均已确认显式空值覆盖环境中的旧 Key。 | 生产版和候选版均复现。独立探针使用有效自动评分项、关闭备用模型，确认两版均拒绝空 Key、返回配置错误、未发起模型请求，健康响应中无 Key。该失败不构成本次回归。 |
| `test_explicit_manual_strategy_is_excluded_even_for_ai_process` | 生产版通过第一处名单断言，随后因过程项原始满分仍为 20、并非期望的 0 而失败。候选版本更早在名单断言失败，原因是系统交互性即使带旧 `ai_only` 标记也必须人工评分，显式人工的过程项也已排除出自动阶段。 | 两版均失败，断言差异符合本次需求。保留的验证目标是历史显式人工的过程项不调用模型、分值和权重保留、系统交互性保持人工。将过程项满分改为零会破坏原规则，要求系统交互性走 AI 与客户确认冲突。仓库已有相关回归。本机未跟踪文件原样保留。 |

候选版完整本机套件 95 项，92 项通过，3 项失败。仓库跟踪的 90 项 Python 测试全部通过。两个版本的对照测试及独立配置探针均在无外部网络的容器执行，分别验证夹具是否过时与实际运行行为。

## 权限及历史报告绑定

| 文件或入口 | 必要性和审查结果 |
| --- | --- |
| `AuthInterceptor.java` | 仅把 `PATCH /api/v1/assignments/{id}/enable-ai-process` 纳入代码中的写操作 CSRF 白名单。入口仍需有效 Bearer 和用户 Token 版本，再由作业控制器检查教师、班级、学期及待处理任务。实际 HTTP 回归覆盖无 Bearer、缺 CSRF、学生、他班教师及本班教师。 |
| `TAiReport.java` | 纯内存方法统一判断源码与过程阶段均已成功或无需执行，供重新复核与重新发布复用。没有新增数据库列或面向学生的 API 字段。 |
| `TAiReportMapper.java` | `latestRound` 按归属提交 ID 查询，按轮次和报告 ID 降序取一行，用于教师查看最新报告、重新复核和指定报告重新发布。每个调用点先验证该提交的教师权限。学生报告与成绩继续经 `StudentGradeService` 读取自己已发布的绑定。HTTP 回归覆盖学生及他班教师请求最新轮次和历史接口，以及本班学生对未发布报告的访问。 |
| 历史发布 ID 的兼容 | 审查在合成数据中复现了历史发布直接绑定 AI 报告 ID 时，与后来新建的教师复核出现同号，学生端可能提前读到新版复核。已对复核和关联报告检查其是否在发布时间之前或当时存在，对同秒且绑定含义冲突的记录校验原报告归属。教师复核判断同步排除发布后才创建的同号复核。新回归验证提交未保存当前报告指针时，学生也能继续看原报告和 80 分。 |

已复核的旧成绩在新版重评期间持续可见。教师保存草稿后，学生端仍读取原发布记录。只有教师明确重新发布有效的新轮次，学生端才切换报告与成绩。教师可查询授权提交的历史报告；学生端报告下载的授权分离保持现有方式。

对隔离学校快照逐条核对 705 条原已发布记录，全部可按同提交、发布时间内的复核记录解析。没有发现实际快照中存在上述同号冲突。原提交、原任务、原报告、原复核及原发布记录的校验指纹一致。冲突用例在合成数据中验证。

## 变更边界和既有作业

- 候选改动没有数据库迁移、表字段或索引变更。`applyTemplateSelection` 和 `normalizedRubric` 的代码块保持原样，百分制触发条件、尾差、两位小数和成绩精度均未调整。
- 候选范围没有 Dockerfile、Compose、资源覆盖或 Redis 仓储文件变更。复用原 Stream、消费者组、幂等键、租约与 SQLite。评分业务新增了已存在的过程阶段检查点与用量记录。
- 已有作业由本班教师主动切换快照后执行全量重评，继续使用原提交。跨评分规则的单项补评未实现，保留 `rubric_hash` 边界。同一规则下的过程阶段失败可单独重试。

用最终候选包重新执行 5 项 Chrome 历史作业流程，全部通过。已发布成绩为 80 分；教师切换到 90/10 后，主动全量重评时源代码阶段得 63 分，过程失败的一轮只重试过程。保存新版复核后学生仍看到 80 分，明确重新发布后才更新为 89 分。教师查询旧报告并重新下载原 ZIP，SHA-256 与原上传一致。隔离服务已停止。

## 升级步骤审查

命令适用于学校声明的 detached HEAD 部署方式。先在旧目录从 `origin` 获取经批准的 SHA，再用 `git worktree add --detach` 创建独立工作目录。受保护的 `.env` 和站点覆盖按原顺序沿用。Compose 合并后的构建目录、镜像和原数据挂载须核对，尤其是新工作目录会改变相对路径的解析位置。使用与学校端口和存储约定一致的隔离参数，已验证宿主 3306 到容器 3306 及 MySQL、Redis、Worker、附件挂载。Compose 构建和启动的 dry-run 仅列出 Backend、Model-service 和 Frontend。实际学校容器 ID、覆盖文件内容和数据卷仍需运维现场核对。[Git worktree 官方文档](https://git-scm.com/docs/git-worktree) [Compose 合并规则](https://docs.docker.com/compose/how-tos/multiple-compose-files/merge/) [docker compose up](https://docs.docker.com/reference/cli/docker/compose/up/)

真实学校模型的响应质量、延迟和用量，以及原始历史 ZIP 的可读性和下载，属于现场验收。隔离验证使用 Mock 及合成 ZIP，学校快照只验证历史文件路径及元数据。旧版本能否安全读取升级后新写入的评分阶段和检查点，仍需在决定应用回滚前验证。[专项升级操作说明](AI过程性应用自动评分专项升级操作说明.md)

## 提交范围

只提交下列允许清单中的文件。Git 暂存区为空。已有未跟踪报告、学生或客户材料、调试产物、下载包、测试配置及两份本机 Python 测试留在原位。客户数据库备份、API Key、真实凭据和本地测试产物均不在清单内。

- `backend/src/main/java/com/rainexis/backend/controller/api/AiReportApiController.java`
- `backend/src/main/java/com/rainexis/backend/controller/api/AssignmentApiController.java`
- `backend/src/main/java/com/rainexis/backend/controller/api/GradePublishApiController.java`
- `backend/src/main/java/com/rainexis/backend/controller/api/TeacherReviewApiController.java`
- `backend/src/main/java/com/rainexis/backend/entity/TAiReport.java`
- `backend/src/main/java/com/rainexis/backend/mapper/TAiReportMapper.java`
- `backend/src/main/java/com/rainexis/backend/security/AuthInterceptor.java`
- `backend/src/main/java/com/rainexis/backend/service/business/AiScoringService.java`
- `backend/src/main/java/com/rainexis/backend/service/business/RubricParserService.java`
- `backend/src/main/java/com/rainexis/backend/service/business/RubricScoringPolicy.java`
- `backend/src/main/java/com/rainexis/backend/service/business/RubricTemplateStructureService.java`
- `backend/src/main/java/com/rainexis/backend/service/business/StudentGradeService.java`
- `backend/src/test/java/com/rainexis/backend/ClassReleaseAndRubricTests.java`
- `backend/src/test/java/com/rainexis/backend/M02R1ManualAiProcessTests.java`
- `backend/src/test/java/com/rainexis/backend/M02WorkflowDecouplingAndHistoryTests.java`
- `backend/src/test/java/com/rainexis/backend/M03R1HardeningTests.java`
- `frontend/src/components/TeacherDesk.vue`
- `frontend/src/components/teacher/RubricTemplatePanel.vue`
- `model-service/app/main.py`
- `model-service/tests/test_m01_stability_and_accuracy.py`
- `model-service/tests/test_m02_r1_manual_ai_process.py`
- `model-service/tests/test_m02_workflow_decoupling.py`
- `docs/AI过程性应用自动评分专项修复与验收报告.md`
- `docs/AI过程性应用自动评分专项升级操作说明.md`
- `docs/教师端AI过程性应用补评及重新评分操作说明.md`
- `docs/AI过程性应用自动评分最终发布审查报告.md`

建议提交信息 `fix: 恢复AI过程性应用自动评分并保护历史发布成绩`。
