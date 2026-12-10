# M02-R1：AI 过程性应用评分人工化专项修复报告

- **当前分支**：`main`
- **基准 HEAD**：`3fd322f69567a262d8ddc0dabc4d475ea5d54ff5`（保留全部 M01 / M01-R1 / M02 未提交工作区改动）
- **交付状态**：**本地开发与全量自动化回归完成（待人工审查；Docker 全栈联调、真实 MySQL 8 迁移及学校模型网关仍为环境阻塞/待现场验收）**
- **参考文档**：`docs/M00-独立代码审查与开发基线确认报告.md`、`docs/M01-模型调用稳定性与评分准确性专项修复报告.md`、`docs/M01-R1-收尾审查与全栈验收报告.md`、`docs/M02-评分工作流解耦与历史报告管理专项修复报告.md`

---

## 1. 客户需求变更说明

客户在 M02 完成本地验收后提出明确业务变更：**“AI 过程性应用”评分维度改由教师人工完成，禁止任何 AI 模型或静态公式参与该维度的自动打分。**

本次专项调整的核心业务约束：
1. **严格归类为人工评分项**：无论评分模板中“AI 过程性应用”历史配置为何种 `scoring_method`（如 `ai_only`、`ai_semantic`、`ai_rule_average`），系统均无条件归类为 `manual`（人工评分）。
2. **动态拆分满分，不硬编码 80/20**：先按既有模板权重归一化机制将完整评分模板归一化至 100 分，再动态拆分 `auto_max_score`（自动评分维度满分之和）与 `manual_max_score`（含 AI 过程性应用、系统交互性等所有人工维度满分之和），禁止将自动部分重新归一化为 100 分。
3. **完全停用 AI 过程自动模型与静态估算**：主模型、备用模型、同步路径、异步 LangGraph 路径均不再执行 AI 过程性应用评分，**新任务 AI 过程评分模型调用次数恒为 0**。
4. **保留 AI 交互记录作为教师只读参考材料**：继续保留学生上传、ZIP 识别、JSON 解析、对话预览、原始包下载与权限控制；未提交/损坏/不完整仅向教师提示，**不自动给 0 分、不阻断源码评分、不发送给大模型**。
5. **任务完成状态与最终成绩状态彻底分离**：自动评分完成后，Redis/后台任务立即结束为 `success`（批次进度正常达到 100%），存在未完成人工项时报告与提交进入 `pending_manual`（`manual_score = null`，`total_score = null`），待教师逐项填写并通过后端范围校验与重算后生成最终成绩。
6. **完整保留 M01 / M01-R1 / M02 既有成果**：保留严格维度完整性校验、Prompt 去重、AST 多语言范围与第三方代码排除、跨文件依赖图、错误分类与有限重试、`t_ai_stage_result` 阶段解耦与复用、非破坏性历史报告与模型对比、已发布成绩保护、`scope-id-v2` 与 `t_ai_call_usage` 幂等台账。

---

## 2. 修改前后评分业务流程

### 2.1 修改前（M02）
```
教师勾选评分点（含 AI过程性应用=20）
  → 归一化 100 分（源码 80 + AI过程 20）
  → 自动任务调度 3 个阶段：ast_evidence + source_llm + ai_process
  → Python Worker 调大模型评源码(80) + 调大模型评 AI 交互 JSON(20)
  → 若学生未提交 AI 交互 JSON，自动给 0 分；若 JSON 损坏，标记 ai_process 失败
  → 汇总总分 = source_llm + ai_process
```

### 2.2 修改后（M02-R1）
```
教师勾选评分点（例如源码 80 + AI过程性应用 20，或 90 + 10，或全人工 100）
  → 完整模板先归一化至 100 分 → 动态拆分 auto_max_score 与 manual_max_score
  → 自动任务仅调度源码相关阶段：ast_evidence + source_llm（全人工模板则 0 次模型调用）
  → ai_process 自动阶段恒记为 skipped（原因：改由教师人工完成），仅提取只读 interaction_reference 状态
  → 自动评分完成后：
       - TAiTask.status = "success"（不阻塞队列，批次进度正常达到 100%）
       - 若存在待人工维度：TAiReport.report_status = "pending_manual"（或 AST 待复核时 review_required）
         TSubmission.status = "pending_manual"，total_score = null，人工维度 row.score = null
       - 若无人工维度：TAiReport.report_status = "completed"，TSubmission.status = "scored"
  → 教师进入复核页查看自动评分、人工维度评分标准/档位、AI 交互记录预览与原始包下载
  → 教师填写所有人工分项（允许合法 0 分，禁止留空/负数/超满分）→ 后端重算最终总分 → 保存复核 → 发布成绩
```

---

## 3. 自动与人工评分满分计算方式

1. **统一策略入口**：
   - Java：`RubricScoringPolicy.isAiProcessText()` / `isAiProcessDimension()` / `method()` 无条件将 AI 过程性应用归类为 `MANUAL`，`RubricTemplateStructureService` 与 `RubricParserService` 同步生效。
   - Python：`main.py` 中 `is_ai_process_dimension()` 与 `is_manual_review_dimension()` 与 Java 保持一致，强制把 AI 过程性应用归入 `manual_dimensions` 并从 `source_rubric` 剔除。
   - 前端：`RubricTemplatePanel.vue` 对 AI 过程性应用项禁用 `ai_semantic` 与 `ai_only` 选项，仅允许 `manual`（教师评分）。
2. **先归一化，再拆分，不重新拉伸**：
   - `AssignmentApiController.normalizedRubric()` 保持既有模板全量归一化至 100 分（尾差吸收到最后一项），随后按 `RubricScoringPolicy.MANUAL` 动态累加：
     - `auto_max_score = Σ(非 manual 维度 max_score)`
     - `manual_max_score = Σ(所有 manual 维度 max_score)`
   - Python `split_scoring_rubric()` 与 Java `AiScoringService.saveCombinedReport()`、`AiReportApiController.referenceMaterials()` 均按当前 Rubric 动态求和，无任何 80/20 硬编码。
3. **动态示例验证**：
   - 自动 80 + 人工 20：模型仅评 80 分（如得 72），教师填 17 → 后端重算 `72 + 17 = 89.00`。
   - 自动 90 + 人工 10：动态算出 `auto_max_score = 90.00`、`manual_max_score = 10.00`。
   - 多人工维度（核心功能 65 + 系统交互性 15 + AI过程性应用 20）：`auto_max_score = 65.00`、`manual_max_score = 35.00`，两项人工维度均自动排除在模型请求之外。
   - 全人工维度（60 + 40）：`auto_max_score = 0.00`、`manual_max_score = 100.00`，直接跳过模型调用进入 `pending_manual`。

---

## 4. AI 过程模型调用停用情况

在 Python 模型服务和 Java 后端同步/异步双链路建立了四层防线，确保新任务 AI 过程模型调用次数严格为 **0**：

1. **Python 阶段执行层 (`model-service/app/main.py`)**：
   - `staged_ai_process_node()` 与兼容旧图的 `ai_process_score_node()` 均已改为直接返回 `skipped` + `ai_process_manual_skipped_result()`（带只读 `interaction_reference`，`total_score = None`，`dimension_scores = []`），**不再发起任何主模型或备用模型调用**。
   - 即使升级窗口内消费到 M02-R1 上线前入队的旧任务（携带 `target_stages=["ai_process"]`），新版 Worker 也会直接跳过 `ai_process` 而不触发模型调用。
2. **Python 底层请求硬护栏 (`score_with_openai_compatible`)**：
   - 函数入口增加硬校验：若 `prompt_kind == "ai_process"`，直接抛出 `ModelCallError(ERROR_CONFIGURATION_ERROR)`，从协议层杜绝任何路径绕过。
3. **Java 调度与同步路径 (`AiScoringService.java`)**：
   - `processTask()` 停用同步 `aiProcessStaticResult()` 与 `aiProcessNotSubmittedResult()` 自动打分；始终将 `ai_process` 阶段置为 `SCORING_SKIPPED`，不写入 0 分、不因损坏 JSON 失败或阻断源码评分。
   - `computePendingTargetStages()`、`retryTask()`、`pushQueue()` 均不再包含 `STAGE_AI_PROCESS`。
4. **Java 回调入口 (`handleCallback`)**：
   - 对新回调始终将 `STAGE_AI_PROCESS` 强制归一化为 `SCORING_SKIPPED`（`aiProcessManualSkippedResult` / `aiProcessNotConfiguredResult`），即使旧版 Worker 传回 `ai_process_result` 也不再写入新的自动得分。

---

## 5. AI 交互记录保留情况

所有与 AI 交互记录采集、解析、展示及下载相关的既有能力均完整保留，且仅作教师人工评分参考材料：
- **保留能力**：学生 ZIP 提交识别、`ZipStructureService` 的 JSON 提取与 `conversation_preview` 预览、原始代码包下载（`GET /api/v1/submissions/{submissionId}/download`）及现有教师/学生权限校验。
- **新增教师只读参考接口**：`GET /api/v1/ai-reports/{submissionId}/reference-materials`（`AiReportApiController.java`），返回：
  - `aiInteraction`：`submitted`、`status`（`not_submitted` / `corrupted` / `incomplete` / `valid`）、`notice`、`totalJsonFiles`、`validJsonFiles`、`messageCount`、`files`（含 `conversation_preview`）。
  - `autoMaxScore`、`manualMaxScore`、`manualDimensions`（含 `criteria`、`scoring_bands`、`manual_review_reason`、`is_ai_process`）。
- **异常材料处理**：
  - `not_submitted`（未提交）：向教师提示“未提交 AI 交互记录（仅供参考，不自动给 0 分）”，不阻断源码评分。
  - `corrupted`（JSON 损坏）：向教师提示“存在 JSON 文件但均无法解析”，不阻断源码评分，不触发源码/备用重试。
  - `incomplete`（部分损坏或消息过少）：提示材料可能不完整，请核查原始包。
  - `valid`（有效记录）：展示可折叠对话预览供教师人工评价。
- **隐私与隔离**：已通过单测和 Live HTTP Mock 校验，发送给大模型的源码请求体不包含 `AI过程性应用` 维度和 `ai_process` 交互记录文件。

---

## 6. 自动评分任务与人工评分状态设计

严格分离任务调度状态、阶段状态、报告状态、提交状态、复核状态与发布状态：

| 业务场景 | `TAiTask.status` | `ast_evidence` | `source_llm` | `ai_process` | `TAiReport.report_status` | `TSubmission.status` | `total_score` | 批次进度 |
|---|---|---|---|---|---|---|---|---|
| 自动 80 成功，人工 20 待评 | `success` | `success` | `success` | `skipped` | `pending_manual` | `pending_manual` | `null` | 100% |
| 自动 80 成功（AST 待复核），人工 20 待评 | `success` | `review_required` | `success` | `skipped` | `review_required` | `pending_manual` | `null` | 100% |
| 无人工项（自动 100 成功） | `success` | `success` | `success` | `skipped` | `completed` | `scored` | 实际得分 | 100% |
| 全部为人工项（0 次模型调用） | `success` | `success` | `skipped` | `skipped` | `pending_manual` | `pending_manual` | `null` | 100% |
| 源码失败（AST 成功） | `failed` | `success` | `failed` | `skipped` | `partial` | `partial_scored` | `null` | 100%（已终止） |
| 教师完成全部人工评分并保存复核 | `success` | 不变 | 不变 | `skipped` | 保留原报告 | `reviewed` | `TTeacherReview.finalScore` | 100% |
| 教师发布成绩 | `success` | 不变 | 不变 | `skipped` | 保留原报告 | `published` | `TGradePublish.finalScore` | 100% |

关键保护规则：
- 未评分人工维度在 `score_detail_json` 中 `score = null`、`manual_review_status = "pending"`，**绝不自动补 0**。
- 教师显式输入 `0` 经范围校验 `[0, max_score]` 合法通过，记为 `0.00` 且 `manual_review_status = "completed"`。
- `SubmissionApiController.ensureSubmissionStillOpen()` 已纳入 `pending_manual`，防止学生在等待教师人工评分期间覆盖提交。

---

## 7. 教师端页面调整说明

在不重构既有 UI 框架的前提下，对 `frontend/src/JS/score.js`、`frontend/src/components/TeacherDesk.vue`、`frontend/src/components/teacher/RubricTemplatePanel.vue` 完成针对性调整：
1. **分项动态汇总与状态展示 (`score.js` & `TeacherDesk.vue`)**：
   - 新增 `computeScoreBreakdown()` 与 `validateManualDimensionRows()`，精确拆分展示**自动评分（得分/满分）**、**人工评分（得分或待评/满分 + 待评项数）**、**最终成绩（未填完人工项时显示“待人工评分”）**。
   - 状态筛选、标签与复核列表全面支持 `pending_manual`（“待人工评分”）。
2. **AI 交互参考材料面板 (`TeacherDesk.vue`)**：
   - `loadReport()` 并行请求 `/api/v1/ai-reports/{submissionId}/reference-materials`，在复核区展示交互记录状态提示（`valid`/`incomplete`/`corrupted`/`not_submitted`）、可折叠对话预览以及“下载学生原始提交包”快捷按钮。
3. **人工分项录入与严格防错**：
   - 修复原 `parseDimensionScores()` 将 `score: null` 误转为 `0` 的缺陷；人工项空值保持 `null`（占位提示“请输入分数”），显式 `0` 正常保留为 `0`。
   - 维度列下直接展示人工维度的**评分标准 (`criteria`)**与**评分档位 (`scoring_bands`)**。
   - 提交前前端校验所有分项非空、非负且不超过满分；后端 `TeacherReviewApiController.save()` 二次强校验并**始终按有效分项重算最终总分**，不信任前端提交的 `finalScore`。
   - 批量复核 (`TeacherReviewApiController.batch`) 与成绩发布 (`GradePublishApiController.publishSubmission`) 对任何未完成人工项的提交予以跳过或 409 拦截。
4. **模板管理防误配 (`RubricTemplatePanel.vue`)**：
   - AI 过程性应用评分点禁用 `ai_semantic` 与 `ai_only`，强制提示仅支持教师人工评分。

---

## 8. 历史评分报告兼容方案

1. **历史 AI 过程自动评分原样留存**：不修改、不删除、不自动转换任何历史 `t_ai_report` 中的 `ai_process_status`、`ai_process_score`、`ai_process_result_json` 与 `total_score`，教师查询历史报告及模型对比时可完整查看旧版 AI 过程评分记录。
2. **历史 Token 台账完整保留**：不删除或清零任何历史 `t_ai_call_usage` 记录（包括历史 `stage='ai_process'` 调用记录），新任务则不再产生 `ai_process` 调用记录。
3. **同轮次重试 vs 新轮次重评人工分隔离**：
   - **同一评分轮次**（`retryTask(taskId, "failed_stages")` 或同轮次回调更新）：`AiScoringService.extractSameRoundConfirmedManualScores()` 自动读取本轮已确认且通过范围校验的教师人工评分并予以保留（R13）。
   - **强制全量重评（新轮次 `roundNo + 1`）**：绝不静默将旧轮次人工评分复制到新轮次，新轮次人工项保持 `pending`（`score = null`），且历史报告与历史教师复核记录完整保留。
4. **已发布成绩保护**：对 `published` 提交发起全量重评时，仅生成新轮次报告，绝不自动覆盖 `t_grade_publish`、`t_teacher_review` 或学生端可见成绩（R15）。
5. **升级过渡期在途任务兼容**：若系统升级时 Redis 队列中存在旧版后端推入的 `target_stages` 含 `ai_process` 的任务，新版 Python Worker 与新版 Java `handleCallback` 均会安全跳过 `ai_process` 且 0 次调用 AI 过程模型。

---

## 9. 数据库变更说明

- **本阶段无需新增数据库迁移脚本（无 `V1.18`）**。
- **原因说明**：M01 (`V1.16`) 与 M02 (`V1.17`) 建立的表结构已完全满足 M02-R1 需求：
  - `t_ai_report`：`report_status VARCHAR(32)` 支持 `"pending_manual"`，`ai_process_status VARCHAR(32)` 支持 `"skipped"`，`total_score` / `ai_process_score` 可为空，`score_detail_json` 与 `suggestion` 可存储 `null` 人工分值与动态满分元数据。
  - `t_ai_stage_result`：`status VARCHAR(32)` 支持 `"skipped"`，`score` 可为空。
  - `t_submission`：`status VARCHAR(32)` 支持 `"pending_manual"`，`current_score` 可为空。
  - `t_teacher_review` / `t_grade_publish` / `t_ai_call_usage`：均无需表结构变更。
- **管理员端模型配置核查**：经核查 `frontend/src/components/AdminDesk.vue` 及 `RuntimeConfigService.java`，系统不存在独立的“AI 过程评分专用模型”配置项（仅有通用的主模型 `AI_MODEL` 与备用模型 `LOCAL_AI_MODEL` 用于源码评分），故无需额外停用或隐藏专用配置项。

---

## 10. 模型调用次数验证

通过 Python 单元测试 Mock HTTP 与本地真实 Loopback HTTP Server（绕过代理）精确统计各场景下发往模型的真实 HTTP 请求次数：

| 验证场景 | 源码模型调用次数 | 备用模型源码调用次数 | **AI 过程模型调用次数** | 结果状态 | 证据等级 |
|---|---:|---:|---:|---|---|
| R01：自动 80 + 人工 AI 过程 20（有效 AI 交互 JSON） | 1 | 0 | **0** | `source_llm=success`, `ai_process=skipped`, `auto=72/80`, `total=None` | 实际执行通过（单测 + Live HTTP Mock） |
| R04：无 AI 过程维度（自动 100） | 1 | 0 | **0** | `total=88/100`, `manual_review_status=not_required` | 实际执行通过 |
| R05：全人工维度（AI过程 60 + 系统交互 40） | 0 | 0 | **0** | `source_llm=skipped`, `ai_process=skipped`, `total=None` | 实际执行通过 |
| R09：未提交 AI 交互记录 | 1 | 0 | **0** | `source_llm=success`, `interaction_reference=not_submitted` | 实际执行通过 |
| R10：AI 交互 JSON 损坏 | 1 | 0 | **0** | `source_llm=success`, `interaction_reference=corrupted` | 实际执行通过 |
| R11：主模型 401 失败（无备用） | 1 | 0 | **0** | `source_llm=failed`, `ai_process=skipped` | 实际执行通过 |
| R12：主模型 401 失败，备用模型成功 | 1 | 1 | **0** | `source_llm=success(local)`, `ai_process=skipped` | 实际执行通过 |
| 升级兼容：旧队列任务 `target_stages=["ai_process"]` + 已缓存源码 | 0 | 0 | **0** | 复用源码，`ai_process=skipped` | 实际执行通过 |
| 硬护栏直调 `score_with_openai_compatible(prompt_kind="ai_process")` | 0 | 0 | **0** | 抛出 `ModelCallError(CONFIGURATION_ERROR)` | 实际执行通过 |

Live Loopback HTTP Mock 实际输出：
```json
{"http_calls": 1, "ai_process_calls": 0, "auto_score": 72.0, "auto_max": 80.0, "manual_max": 20.0, "total_score": null, "ai_stage": "skipped", "prompt_has_ai_proc": false}
```

---

## 11. 完整回归测试结果

### 11.1 自动化测试总览

| 测试套件 | 执行命令 | 结果 | 状态标记 |
|---|---|---|---|
| Python `model-service` 全部单元测试 | `model-service\.venv\Scripts\python.exe -m unittest discover -s model-service\tests -v` | **66 / 66 通过**（含 `test_code_evidence`、`scoring_scope_cases.json` 13 组夹具、M01/M01-R1、M02、M02-R1） | **实际执行通过** |
| Python Live Loopback HTTP Mock 验证 | 本地 `http.server` + `score_configured()` | **1 / 1 通过**（`http_calls=1`, `ai_process_calls=0`, `prompt_has_ai_proc=false`） | **实际执行通过** |
| Java Spring Boot 后端全部测试 | `mvn -f backend\pom.xml test -o` | **89 / 89 通过**（0 Failures, 0 Errors, 0 Skipped，含 `M02R1ManualAiProcessTests`、`M02WorkflowDecouplingAndHistoryTests`、`M01StabilityAndAccuracyTests`、`EndToEndWorkflowTests` 等全部 14 个测试类） | **实际执行通过** |
| 前端单元测试 | `npm --prefix frontend test` | **12 / 12 通过** | **实际执行通过** |
| 前端生产构建 | `npm --prefix frontend run build` | **构建通过**（1610 modules, 0 error） | **实际执行通过** |
| Docker Compose 静态校验 | `docker-compose.exe --env-file .env.example config --quiet` | **exit 0** | **实际执行通过** |
| 敏感密钥静态扫描 | `git diff \| Select-String "sk-b0d033"` | **0 命中** | **实际执行通过** |
| Docker 全栈容器联调与真实 MySQL 8 迁移 | `com.docker.service` 服务处于 Stopped 状态 | 未执行（本机 Docker Desktop Linux Engine 未启动） | **环境阻塞** |
| 客户学校真实模型网关验收 | 未调用真实付费模型接口 | 未执行（按要求等待人工确认与现场配置） | **尚未执行** |

### 11.2 M02-R1 专项回归场景 R01–R20 核验表

| 编号 | 测试场景 | 覆盖用例位置 | 结果 |
|---|---|---|---|
| R01 | 自动 80 分、人工 20 分（模型仅评 80 分部分） | `test_m02_r1_manual_ai_process.py` + `M02R1ManualAiProcessTests` + Live HTTP Mock | 实际执行通过 |
| R02 | 自动 90 分、人工 10 分（满分动态计算） | `test_m02_r1_manual_ai_process.py` + `frontend/tests/score.test.js` | 实际执行通过 |
| R03 | 多个人工评分维度（自动排除全部人工项） | `test_m02_r1_manual_ai_process.py` + `ClassReleaseAndRubricTests` | 实际执行通过 |
| R04 | 无 AI 过程评分维度（正常自动评分） | `test_m02_r1_manual_ai_process.py` + `EndToEndWorkflowTests` | 实际执行通过 |
| R05 | 全部为人工评分项（0 次模型调用） | `test_m02_r1_manual_ai_process.py` + `M02R1ManualAiProcessTests` | 实际执行通过 |
| R06 | AI 过程尚未人工评分（自动任务 `success`，最终成绩为空） | `test_m02_r1_manual_ai_process.py` + `M02R1ManualAiProcessTests` | 实际执行通过 |
| R07 | 教师给出合法 0 分（正常保存） | `M02R1ManualAiProcessTests` + `frontend/tests/score.test.js` | 实际执行通过 |
| R08 | 教师输入超出满分或负数（拒绝保存） | `M02R1ManualAiProcessTests` + `frontend/tests/score.test.js` | 实际执行通过 |
| R09 | 学生未提交 AI 交互记录（不自动给 0 分，不阻塞源码） | `test_m02_r1_manual_ai_process.py` | 实际执行通过 |
| R10 | AI 交互 JSON 损坏（提示教师，不影响源码评分） | `test_m02_r1_manual_ai_process.py` + `M02R1ManualAiProcessTests` | 实际执行通过 |
| R11 | 主模型评分失败（不调用 AI 过程评分模型） | `test_m02_r1_manual_ai_process.py` + `test_m02_workflow_decoupling.py` | 实际执行通过 |
| R12 | 备用模型评分（不调用 AI 过程评分模型） | `test_m02_r1_manual_ai_process.py` + `test_m02_workflow_decoupling.py` | 实际执行通过 |
| R13 | 自动评分同轮次阶段重试（保留同轮次人工评分，新轮次不静默复制） | `M02R1ManualAiProcessTests` | 实际执行通过 |
| R14 | 历史报告查询（原样保留旧版 AI 过程评分结果） | `M02R1ManualAiProcessTests` | 实际执行通过 |
| R15 | 已发布成绩重新评分（不自动修改已发布成绩） | `M02R1ManualAiProcessTests` + `M02WorkflowDecouplingAndHistoryTests` | 实际执行通过 |
| R16 | 人工评分未完成时批量复核/发布拦截 | `M02R1ManualAiProcessTests` | 实际执行通过 |
| R17 | 自动评分 72 + 人工评分 17 = 最终成绩 89（后端重算防篡改） | `M02R1ManualAiProcessTests` + `frontend/tests/score.test.js` | 实际执行通过 |
| R18 | Token 用量统计（新任务无 `ai_process` 模型调用记录） | `M02R1ManualAiProcessTests` + `test_m02_r1_manual_ai_process.py` | 实际执行通过 |
| R19 | 自动评分全部完成（批次进度正常达到 100%） | `M02R1ManualAiProcessTests` | 实际执行通过 |
| R20 | Java 与 JS 混合项目（AST 与评分范围不回退） | `test_m02_r1_manual_ai_process.py` + `test_code_evidence.py` + `test_scoring_scope.py` + `ScoringScopeTests` | 实际执行通过 |

### 11.3 因客户新需求调整的既有测试预期（透明记录，未删除任何用例）

按规范记录所有根据 M02-R1 客户需求调整断言的原有用例：
1. `model-service/tests/test_m01_stability_and_accuracy.py::test_corrupted_ai_process_json_does_not_rerun_source_llm_or_backup`：原断言期望损坏 AI JSON 导致 `ai_process` 阶段失败并报错 `INVALID_AI_PROCESS_INPUT`；按 M02-R1 新需求调整为断言 `source_llm=success`、`ai_process=skipped`、`interaction_reference.status="corrupted"`、`total_score=None`、模型仅调用 1 次（0 次 AI 过程调用）。
2. `model-service/tests/test_m02_workflow_decoupling.py`（R01–R08）：原断言期望 `ai_process` 阶段发起独立大模型调用与备用回退；按 M02-R1 新需求调整为验证 `ai_process` 恒为 `skipped`、AI 过程调用次数恒为 0、旧队列 `target_stages=["ai_process"]` 安全复用源码且 0 次模型调用，同时继续完整验证 `source_llm` 的 503 重试、备用回退和阶段复用。
3. `backend/src/test/java/com/rainexis/backend/ClassReleaseAndRubricTests.java`：
   - `legacyBandsAreGroupedWithoutRewritingStoredRowsOrAddingScores`：AI 过程性应用模板项 `scoringMethod` 预期由 `ai_only` 更新为 `manual`。
   - `semanticScoringIgnoresLegacyKeywordGradesAndKeepsAiReasons`：原断言期望总分包含 `ai_process=16`（50+8+16=74）；更新为断言 `llmScore=58`、`aiProcessStatus="skipped"`、`aiProcessScore=null`、`totalScore=null`、人工维度 `score=null`。
4. `backend/src/test/java/com/rainexis/backend/M01StabilityAndAccuracyTests.java::m01_01_legitimateZeroScoreAndOutOfOrderAcceptedWhileInvalidScoresRejected`：该用例含人工维度 `系统交互性(20)`，更新为断言自动任务 `success`、提交状态 `pending_manual`、`currentScore=null`、`llmScore=30.00`（仍严格验证合法 0 分、乱序匹配及负数拒绝）。
5. `backend/src/test/java/com/rainexis/backend/M02WorkflowDecouplingAndHistoryTests.java`：更新 3 个使用 `standardRubricWithAiProcess()` 夹具的测试，验证 `ai_process=skipped`、`pending_manual` 状态、人工补评后发布以及阶段复用/历史报告/已发布成绩/迟到回调等全部 M02 护栏。
6. `backend/src/test/java/com/rainexis/backend/EndToEndWorkflowTests.java::teacherStudentAiReviewPublishWorkflow`（L500）：原撤回后修改用例传入的 `modifiedJson` 仍为旧分项 90.5 而 `finalScore` 传 91；因 M02-R1 后端严格根据 `modifiedJson` 重算最终总分、不信任前端汇总分，故将撤回后分项同步更新为 91 以匹配业务语义。

---

## 12. 修改文件清单（M02-R1 本阶段改动）

### 业务代码修改
1. `backend/src/main/java/com/rainexis/backend/service/business/RubricScoringPolicy.java`（AI 过程性应用强制归类 `MANUAL`）
2. `backend/src/main/java/com/rainexis/backend/service/business/RubricTemplateStructureService.java`（模板聚合项归类 `MANUAL`）
3. `backend/src/main/java/com/rainexis/backend/service/business/RubricParserService.java`（解析器识别 AI 过程性应用为人工评分项）
4. `backend/src/main/java/com/rainexis/backend/controller/api/AssignmentApiController.java`（归一化后写入修正后 `scoring_method` 并动态输出 `auto_max_score` / `manual_max_score`）
5. `backend/src/main/java/com/rainexis/backend/service/business/AiScoringService.java`（停用 AI 过程自动/静态评分、全人工 0 调用、动态满分、`pending_manual` 状态、人工维度 `score=null`、同轮次人工分保留与新轮次隔离）
6. `backend/src/main/java/com/rainexis/backend/controller/api/TeacherReviewApiController.java`（严格校验分项范围与人工完整性、允许合法 0 分、后端重算总分、批量复核跳过 `pending_manual`）
7. `backend/src/main/java/com/rainexis/backend/controller/api/GradePublishApiController.java`（发布前强校验人工评分维度已完成）
8. `backend/src/main/java/com/rainexis/backend/controller/api/AiReportApiController.java`（新增 `GET /api/v1/ai-reports/{submissionId}/reference-materials`）
9. `backend/src/main/java/com/rainexis/backend/controller/api/SubmissionApiController.java`（`pending_manual` 期间禁止覆盖提交）
10. `model-service/app/main.py`（停用所有 AI 过程模型调用、增加 `prompt_kind="ai_process"` 硬拦截、全人工 0 调用、只读 `interaction_reference`、动态满分输出）
11. `frontend/src/JS/score.js`（新增 `computeScoreBreakdown`、`validateManualDimensionRows`、`pending_manual` 状态与风险提示）
12. `frontend/src/components/TeacherDesk.vue`（自动/人工/最终分拆展示、AI 交互参考材料面板、人工标准/档位展示、空值不补 0 与前端范围校验）
13. `frontend/src/components/teacher/RubricTemplatePanel.vue`（AI 过程性应用项禁用自动评分选项）

### 新增与更新测试及交付文档
14. `model-service/tests/test_m02_r1_manual_ai_process.py`（新增 M02-R1 Python 专项测试）
15. `backend/src/test/java/com/rainexis/backend/M02R1ManualAiProcessTests.java`（新增 M02-R1 Java 专项测试）
16. `model-service/tests/test_m01_stability_and_accuracy.py`（调整损坏 AI JSON 预期）
17. `model-service/tests/test_m02_workflow_decoupling.py`（调整 AI 过程阶段预期）
18. `backend/src/test/java/com/rainexis/backend/ClassReleaseAndRubricTests.java`（调整 AI 过程策略与混合评分预期）
19. `backend/src/test/java/com/rainexis/backend/M01StabilityAndAccuracyTests.java`（调整含人工维度状态预期）
20. `backend/src/test/java/com/rainexis/backend/M02WorkflowDecouplingAndHistoryTests.java`（调整 M02 夹具人工化预期）
21. `backend/src/test/java/com/rainexis/backend/EndToEndWorkflowTests.java`（对齐撤回后分项与后端重算语义）
22. `frontend/tests/score.test.js`（新增 M02-R1 拆分汇总与校验单测）
23. `docs/M02-R1-AI过程性应用评分人工化专项修复报告.md`（本报告）

*(注：工作区同时包含 M01 / M01-R1 / M02 未提交变更，未执行 `git add` / `commit` / `push`，所有客户数据导出、学生压缩包、`.env` 与构建产物均受 `.gitignore` 保护未进入待提交清单。)*

---

## 13. 升级与回滚风险

1. **平滑升级顺序建议**：建议先升级 `model-service`（新版 Worker 对旧队列中的 `ai_process` 任务会安全跳过且 0 调用），再升级 `backend` 与 `frontend`。
2. **存量未发布作业影响**：升级前已创建且包含“AI 过程性应用”的作业，在升级后新发起评分时将自动按人工评分项处理（不再调模型自动打分）；升级前已生成的历史报告与已发布成绩完全不受影响。
3. **回滚风险**：
   - 因本阶段无数据库 DDL 变更，代码级回滚至 M02 无表结构冲突。
   - 但需注意：若在 M02-R1 期间已有新提交进入 `pending_manual` 状态或 `score_detail_json` 中存在 `score: null`，直接回滚至旧版前端/后端时，旧版前端筛选与 `parseDimensionScores` 可能将 `null` 显示为 `0` 或不识别 `pending_manual` 状态标签。因此回滚前应先检查是否存在处于 `pending_manual` 的在途作业。

---

## 14. 剩余问题及进入 M03 的条件

### 14.1 当前剩余未验收事项（与 M01-R1 / M02 一致，非本阶段新增缺陷）
1. **Docker 全栈容器联调与真实 MySQL 8 迁移并发验证**：本机 `com.docker.service` 处于 Stopped 状态（环境阻塞），需在 Docker Desktop Linux Engine 启动或独立测试服务器上补做 `V1.16` + `V1.17` 真实 MySQL 8 升级、并发回调唯一约束及全容器联调验证。
2. **学校现场模型网关兼容性验收**：`AI_OUTPUT_TOKEN_PARAM`（`max_tokens` vs `max_completion_tokens` vs `omit`）与 16384 输出预算仍待使用合成代码在客户学校实际网关进行最小化真实验证。

### 14.2 进入 M03 的条件评估
- **代码逻辑与本地回归条件**：**已满足**。M02-R1 AI 过程性应用评分人工化改造全部目标与 R01–R20 场景均已通过本地自动化回归与 Live HTTP Mock 验证，AI 过程模型调用次数严格为 0，M01/M01-R1/M02 全部既有能力无回退。
- **建议动作**：
  1. 人工审查本报告与当前工作区变更后，建议先将 M01 + M01-R1 + M02 + M02-R1 整理为清晰的本地 Git 提交检查点（严格排除敏感数据与构建产物）。
  2. 随后可进入 **M03（异步任务可靠性：Redis 可靠消费 BLMOVE/Streams、任务租约与心跳、回调补偿、死信队列、超时回收与重启恢复）**，并在具备 Docker/MySQL 8 环境时补齐容器全栈与真实数据库迁移验收。
