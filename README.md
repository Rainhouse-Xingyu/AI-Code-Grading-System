# AI Code Grading System

工程级代码作业评分闭环：教师创建作业并导入学生，学生提交 ZIP，后端解析代码结构，AI 服务消费 Redis 任务生成评分报告，教师复核后发布成绩并导出 PDF。

## 本地开发

```bash
cd backend
./mvnw spring-boot:run
```

```bash
cd model-service
python -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
uvicorn app.main:app --reload --port 8000
```

```bash
cd inference-service
python -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
uvicorn app.main:app --reload --port 8002
```

```bash
cd frontend
npm install
npm run dev
```

默认前端地址是 `http://localhost:5173`，后端地址是 `http://localhost:8080`。后端默认连接 MySQL；自动化测试会显式使用 H2 隔离环境。前端采用 `Vue3 + Vite + Element Plus`，使用 JavaScript，不使用 TypeScript。

后端启动会检查并补齐旧库缺失的评分报告字段（包括 V1.12/V1.13 的并行评分与 AI 过程评分字段及 V1.15 的语言、评分范围字段），可重复启动；升级时不重算已有成绩。测试旧库升级时需覆盖“已有提交及评分任务”的场景，空表查询不能发现所有缺失字段。

前端目录约定：

- `frontend/src/components`：页面与复用组件。
- `frontend/src/JS`：接口请求、下载等 JavaScript 工具。
- `frontend/src/CSS`：按功能拆分样式，如 `teacher.css`、`student.css`。

账号安全：

- 密码至少 8 位，且必须同时包含字母和数字。
- 连续 5 次登录失败后账户锁定 15 分钟。
- 教师批量导入或重置学生密码后，学生登录会看到修改初始密码提示。
- 前端顶部“个人设置”可修改当前账号密码。

## Docker Compose

已有环境升级到语义评分版本时，按[语义评分升级操作说明](docs/语义评分升级操作说明.md)进行备份、任务排空、镜像构建和应用切换；历史成绩不自动重算，单实例切换存在短暂接口重启窗口。

```bash
cp .env.example .env
docker compose up --build
```

Compose 会启动 MySQL 8、Redis 7、Spring Boot 后端、FastAPI AI 服务和 nginx 托管的前端。前端访问 `http://localhost:5173`。

可选启动独立本地 GPU 推理服务：

```bash
docker compose --profile local-inference up --build
```

启用后可将 `LOCAL_AI_BASE_URL` 配置为 `http://local-inference:8002/v1/chat/completions`（Compose 内部访问）或 `http://127.0.0.1:8002/v1/chat/completions`（宿主机进程访问）。

关键配置：

- `AI_ENABLE_REMOTE=true` 且设置 `DEEPSEEK_API_KEY` 后，AI 服务优先调用 DeepSeek。
- `DEEPSEEK_BASE_URL` 可配置为学校模型网关地址，服务会自动拼接 Chat Completions 路径。
- `AI_WORKER_CONCURRENCY` 控制模型服务同时评分的作业数，默认 `5`，允许范围 `1`～`10`；管理员页保存后需在没有执行中评分任务时重建 `model-service`。
- `DEEPSEEK_TOKEN_QUOTA` 默认 `12000000`，用于教师端 DeepSeek 配额余量展示。
- `REDIS_PASSWORD` 会同时传给 Redis、后端和 Python worker。
- `STORAGE_ROOT` 是后端文件存储根目录，Linux 推荐 `/data/ai-grading`，Windows 可使用 `D:/ai-grading`；Compose 会绑定挂载到容器 `/data/ai-grading`。
- `LOCAL_AI_BASE_URL`、`LOCAL_AI_MODEL`、`LOCAL_AI_API_KEY` 用于 DeepSeek 失败后的 OpenAI 兼容 fallback 模型。
- `AI_ENABLE_REMOTE=false` 且未配置可用本地模型时，仅生成统一范围的 AST 证据和待复核报告，不估算成绩。
- 后端与模型服务的评分回调必须使用相同的 `AI_CALLBACK_SECRET`，请求头为 `X-AI-Callback-Secret`。Compose 未单独配置时沿用 `JWT_SECRET`；上线应设置随机密钥。升级此版本需同时重建 `backend` 与 `model-service`，旧 worker 不带回调密钥会被拒绝。
- `LOCAL_AI_BASE_URL` 可指向局域网 GPU 推理服务的 OpenAI 兼容接口；不要指向 `model-service` 自身端口。
- `AI_PROMPT_FULL_CODE_CHAR_LIMIT` / `AI_PROMPT_CORE_CODE_CHAR_LIMIT` 默认 `8000` / `30000`，控制评分 Prompt 的代码截取策略；超大项目默认每个文件保留前 `100` 行。
- `LOCAL_INFERENCE_*` 用于配置仓库内独立 `inference-service`，默认端口为 `8002`；`LOCAL_INFERENCE_MODEL_PATH` 是真实模型路径，`LOCAL_INFERENCE_SERVED_MODEL_NAME` 应与 `LOCAL_AI_MODEL` 一致。

管理员修改模型评分并发数后，等待当前评分任务结束，再执行：

```bash
docker compose up -d --force-recreate model-service
```

## 多语言项目评分范围

保留现有 AST 解析器，由后端先生成 `scope-v1` 文件清单，再供 AST、同步模型、队列 worker 与降级机制使用。教师作业语言优先；模板可设置默认语言，评分点可单独绑定 Java、JavaScript、Python、C、C++。联合评分在作业选择“多语言联合评分”，勾选目标语言，并在模板为各评分点绑定语言；不同文件范围分开调用模型，最后按原分值合计。

- `file_tree` 评分副本只包含有效的学生源码，其他语言与 HTML/CSS/配置文件只提供元信息背景；原始扫描记录保留供代码查看。
- 默认排除第三方目录、构建产物、压缩包、自动生成标记。额外目录和教师基础代码可在作业编辑页按项目相对路径配置，支持 `**`、`*`、`?` 通配符；基础代码按整文件排除，需要评价学生修改的文件不能整文件排除。非标准位置的外部代码应由教师补充排除路径。
- 旧模板按作业要求和项目结构识别。语言不明确、维度绑定冲突或没有有效目标源码时，保留范围报告、分数为空并等待教师复核；历史已发布成绩不自动重算。
- AST 解析失败记录 `unverified`，不会推断知识点缺失，也不会切换另一语言强行解析；模型结合相同范围源码分析，证据不足时提示复核。模型均不可用时不生成固定分数。
- 报告记录目标语言、语言来源、各维度文件、排除原因和 AST 文件/行号。回调校验 `scope_id`，拒绝范围不符的 worker 结果；升级须同时更新后端和模型服务。

回归数据位于 `model-service/tests/fixtures/scoring_scope_cases.json`，后端与 worker 共用，覆盖纯 Java、混合项目、第三方代码、基础代码、解析失败及联合评分。

在项目根目录运行：

```bash
(cd backend && ./mvnw test -q)
(cd frontend && npm test && npm run build)
(cd model-service && python -m unittest discover -s tests -v)
```


## 常用验收命令

```bash
cd backend && ./mvnw test -q
cd backend && ./mvnw package -q
cd frontend && npm run build
python3 -m py_compile model-service/app/main.py
python3 -m py_compile inference-service/app/main.py
```

## 主要 API

教师可在“提交评分”勾选学生后点击“批量复核所选”，或在“复核发布”点击“批量复核当前列表”。确认后采用各提交当前已保存的总分、分项和报告，可填写统一评语；已有人工复核和已发布成绩不会覆盖，历史版本、未评分、报告异常及待人工评分项会跳过并显示原因。成功复核的提交会选中，之后仍需点击推送成绩，学生才可见。每次最多 200 份，可分批操作。

- `POST /api/v1/teacher-reviews/batch`：请求 `{assignmentId, submissionIds, finalComment?}`，需 `X-CSRF-Token`。返回 `reviewed`（提交 ID、复核 ID、最终分）和 `skipped`（提交 ID、原因）。整批先校验作业及班级权限；混入其他作业或越权提交时整批拒绝，重复请求不会覆盖已有复核。

评分模板继续使用原有 Word/Excel 格式，不需要老师增加列或重新分发文件。导入后按“维度 → 评分项 → 档位说明”展示，编号不同的同项区间会合并为一项满分；变量、循环等固定分值评分点仍独立累计。管理员可选择 `ai_semantic`（AI语义＋规则校验）、`ai_only`（AI语义评分）或 `manual`（教师评分）。源码得分直接采用模型按 Rubric 返回的分项分数；语言识别、AST 与确定性语法约束提供证据，不产生关键词分数，不与语义分数平均。同一要求在对应评分项中评价一次，不额外叠加规则扣分。旧配置 `ai_rule_average` 在新评分任务中兼容为 `ai_semantic`；历史成绩和报告不自动重算，重新评分会重新调用模型。

作业语言支持教师指定 Java、JavaScript、Python、C、C++ 或选择“自动识别”。提交记录保留按文件识别的语言，混合项目标记为 `mixed`；教师指定语言另存为 `declared_language`，冲突提示复核。模型服务使用各语言 Tree-sitter 语法树验证声明、函数（含箭头函数）、调用、条件和循环等结构，识别结果附在报告的“语言与 AST 规则证据”中，并提供文件与行号。注释、字符串和文件名不能充当语法使用证据。证据只证明结构存在，功能正确性仍由语义评分判断；解析失败、语言有歧义、源码截断或解析器不可用均标为“无法验证”，不能按缺失直接扣分。

教师可继续在评分描述中写明“必须使用 const”“禁止 var”“必须使用 for”等要求，由模型结合语义和证据按该项标准评价；普通“变量声明”不要求 `let`、`const`、`var` 同时出现。高级 JSON Rubric 可选 `syntax_requirements`，例如 `[{"language":"javascript","any_of":["let","const","var"]}]` 表示三者任一；`all_of:["const"]`、`none_of:["var"]` 分别表示必须出现与禁止出现。每条约束单独返回 `satisfied` / `violated` / `unverified`，自身不附带猜测的扣分值。

升级需安装模型服务新增的 AST 依赖，并一起重建 `backend`、`model-service` 和前端。同步模式通过 `AI_EVIDENCE_URL`（本地默认 `http://127.0.0.1:8000`，Compose 内为 `http://model-service:8000`）调用不运行学生代码的 `/code-evidence` 接口；服务不可用时仍使用模型语义评分，Java 保留本地 JavaParser 证据，其余语言明确标记待复核。队列模式由模型服务在源码截断之前提取完整 AST 证据并随回调保存。

新页面默认“下发总任务，由老师按班发布”：管理员统一创建题目和评分标准，发布后当前学期所有任课老师均可查看完整作业及评分快照，不受管理员本人班级或旧目标班级字段限制。普通老师不重新创建作业，而是选择本人负责班级及开始、截止时间，生成独立班级作业。总任务本身不向学生开放；本班作业发布且到达开放时间后学生才可见。班级作业继承发布时的评分标准快照，老师只可调整本班时间；管理员查看各班发布进度，普通老师只查看“本班发布状态”。老师负责班级读取账号中的任课班级，未填写时兼容原班级字段，支持逗号、顿号分隔及 `软件26201-26203` 这样的连续编号范围，不做模糊班级匹配。

新 API 字段 `teacherReleaseRequired=true` 表示总任务；旧客户端不传该字段时保留原来的直接发布行为，历史作业无需迁移为总任务。

管理员兼任任课老师时，可在下发总任务前勾选“同时发布本人负责班级”，选择本人班级并设置本班开始及截止时间。总任务与勾选的班级作业在同一事务中生成；不勾选时不自动发布，保存草稿也不会发布。管理员只开放自己班级不影响其他老师查看总任务和向他们的班级发布。负责班级以数据库最新教师资料为准，管理员的全局查看权限不作为任课发布权限。已下发的总任务也支持管理员使用“发布到本班”补发本人班级，不能重复发布同一班级。

班级作业按负责班级授权，不按点击发布的人授权。管理员或同班其他老师代发后，本班任课老师仍能查看提交、发起评分、查看报告、复核和发布成绩，也可调整本班开放时间；其他班级仍不可访问。`teacher_id` 继续保留实际发布人，不重写作业归属记录；实际复核人单独记录在复核历史中。负责班级更改后，以数据库最新分配即时校验，旧发布人不因此保留原班级权限。

- `GET /api/v1/assignments/my-classes` 获取当前教师（含管理员）实际负责的班级。
- `GET /api/v1/assignments/{id}` 查看作业详情与固定评分标准，普通老师可读取已发布总任务但不能修改。总任务允许不传目标班级；旧的直接发布作业仍必须选择班级。
- 创建或更新草稿并下发时，可传 `ownClassRelease: {classNames: ["本人班级"], startTime: null, endTime: "2026-12-15T23:59:59"}`；不传则保持原行为。PATCH 下发接口的可选请求体直接使用该对象。

- `POST /api/v1/assignments/{id}/class-release` 老师按总任务发布本班作业，提交 `className`、可选 `startTime`、必填 `endTime`。
- `PUT /api/v1/assignments/{id}/class-schedule` 仅调整本人负责班级的发布时间、截止时间，不要求本人是发布人；管理员兼任教师时也校验负责班级。子作业沿用创建时的总任务内容和评分快照，通用编辑接口禁止修改子作业；调整时间不影响总任务或其他班。
- `GET /api/v1/assignments/{id}/class-releases` 仅管理员可查看全局发布状态，普通老师调用返回 403。
- `GET /api/v1/assignments/{id}/my-class-releases` 仅返回当前老师负责班级的状态，不返回其他班级进度。

- `GET /api/v1/users/import-template` 下载学生导入模板。
- `POST /api/v1/users/batch-import` 批量导入学生。
- `GET/POST/PUT/PATCH/DELETE /api/v1/rubric-templates` 管理员维护全局评分模板，教师读取启用模板并在作业中勾选评分点。
- `POST /api/v1/submissions` 学生上传 ZIP。
- `GET /api/v1/submissions/{id}/download` 下载提交 ZIP。
- `GET /api/v1/assignments/{id}/download-all` 下载当前作业全部学生代码和评分报告 ZIP。
- `GET /api/v1/assignments/{id}/download-selected?studentIds=...` 下载勾选学生代码和评分报告 ZIP。
- `POST /api/v1/ai-tasks/batch-score` 教师批量发起评分。
- `POST /api/v1/ai-tasks/cancel-current?assignment_id={id}` 结束当前作业最近一批未完成的评分任务。
- `GET /api/v1/ai-tasks/{id}/logs` 查看任务执行日志。
- `POST /api/v1/exports/pdf/batch` 批量导出 PDF ZIP。
