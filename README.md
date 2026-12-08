# 合同起草与条款校验（contract-drafting）

用模板驱动的方式起草合同，自动校验变量是否填全、按版本化规则扫描风险条款，高风险未清时不允许提交签署——把"法务人工逐条读合同"这件跨天的事，做成一条可恢复、可审计的长任务。

后端 Spring Boot 3.2.5 + Java 17，前端原生 HTML/CSS/JS（零 CDN，离线可跑）。

---

## 一、这个项目想解决什么

企业合同起草真实的样子不是"AI 生成一段文字然后下载"：

- 合同必须按**法务模板**生成，章节、必备条款一条都不能少；
- 模板里的金额、账期、管辖地由业务填写，**填漏了不能靠猜**；
- 每条合同都要过风险条款扫描（无限责任、单方解除、自动续约、违约金畸高、管辖地不利……）；
- 风险规则会被法务调整，同一份合同前后两次判定必须能解释清楚用的是哪一版；
- 每次修改要留版本，签署前要能对比"改了什么"；
- 还有高风险条款时，绝不能允许提交签署；
- 起草可能跨天，中间服务会重启，重启后要能接着改。

本项目把上面每一条都做成了可运行的代码。

## 二、核心工程点

### 1. 模板驱动 + 缺失变量零容忍（问题 → 做法 → 效果）

**问题**：正则替换通常把缺失变量替换成空串，结果出现"合同金额为人民币  元"这种看着合法、实则致命的文本。

**做法**：`Clause.apply()` 逐段渲染，变量缺失时**保留 `${var}` 占位符**，并把缺失变量名回传给上层；`fillVariables` 只有在缺失集合为空时才把状态推到 `CLAUSE_CHECK`。

**效果**：草稿上能直接看到"缺 4 个变量"，校验接口也拿占位符当硬性失败条件。演示数据里租赁合同只填了 5 个变量，正文如实保留 `${payDays}`。

### 2. 风险规则版本化 + 数值阈值判定

规则不是写死的关键词表：`v2026.11` 里违约金上限是 20%、付款账期上限 60 天，`publish("v2026.12", 10, 60)` 之后新合同按 10% 判定。

- 关键词类：无限责任、单方解除、自动续约、管辖地不利；
- 数值类：从"违约金"条款里抽出百分比（正则兼容"总额 30% 的违约金"这种比例前置写法），超过上限判 HIGH；付款账期超过 60 天判 MEDIUM。

每次扫描把规则版本写进合同上下文并随检查点持久化，历史结论不会被新规则追溯改写。单测里 15% 的违约金在旧版是合格、新版变高风险。

### 3. 版本留痕与可对比 diff

每次内容不同的修订生成一个版本快照（条款编号 → 正文），保留修改人、摘要、该版本的高风险数。`/diff?from=2&to=3` 逐条比较两个快照，前端只渲染变更行。

变量填充完成本身也打一个版本（"模板 → 渲染稿"），所以历史是完整的三段：模板 v1 → 填充 v2 → 修订 v3。

### 4. 幂等修订：重复保存不多出版本

幂等键 = `合同号 + 条款号 + 新正文字符串的 SHA-256`。用户手抖点两次保存、网关重试、崩溃后重放，都命中同一个键：

- 第一次执行：RUNNING → 生成版本 → DONE；
- 第二次命中 DONE：直接返回已有版本号，`duplicate=true`，版本计数不变。

签署同理：`sign:合同号` 的幂等键保证**一份合同只会生成一个签署编号**。

### 5. 人工复核门禁 + 审批队列持久化

`submitForSign` 有两道门：

1. 状态必须是 `RISK_REVIEW`（不能从草稿直接跳）；
2. 高风险条款数必须为 0，否则拒绝提交，连审批单都不产生。

通过后状态置 `PENDING_SIGN`、落检查点、把审批写入 `data/approvals/approvals.json`。**审批队列必须落盘**，否则重启后检查点说"待签署"、审批记录却没了，合同永远卡死。单测里用同一数据目录重建 `ApprovalGate`，待审批单原样恢复。

### 6. 检查点：先落盘再往下走

`CheckpointStore` 是 append-only JSONL：每步写一条（seq / step / state / 完整上下文快照）。读取逐行解析，崩溃留下的半行 JSON 自动跳过；`firstGap()` 能发现序号缺口。

`simulateRestart` 会把内存上下文**真正丢掉**（不丢就不算崩溃，只算暂停），`resume` 从最后一条检查点重建，条款正文和风险结论都还在——单测断言恢复后 `4.2` 条款正文与恢复前逐字一致。

## 三、架构

```
浏览器（原生 JS）
   │  fetch
   ▼
ContractController (/api)
   │
   ▼
ContractEngine ──┬── ContractTemplates   条款模板库（4 类合同）
   │             ├── VersionedRiskRules  版本化风险规则（关键词 + 阈值）
   │             ├── CheckpointStore     JSONL 检查点（seq/step/state/快照）
   │             ├── IdempotencyService  RUNNING/DONE 幂等账本
   │             ├── ApprovalGate        持久化审批队列
   │             └── AuditService        审计日志（落盘 + 重启重载）
   ▼
Contract 聚合根（条款 / 变量 / 风险结论 / 版本历史 / 状态）
```

状态流转：

```
DRAFT ──填全变量──> CLAUSE_CHECK ──校验通过──> RISK_REVIEW ──高风险为0──> PENDING_SIGN
  ▲                    │                        │  ▲                        │
  └──校验不过退回───────┘                        │  └──审批驳回──────────────┘
                                                └──退回补改──────────        │
                                                                     审批通过 ▼
                                                                          SIGNED ──> ARCHIVED
```

## 四、目录结构

```
contract-drafting/
├── pom.xml
├── README.md
├── screenshots/
│   ├── 01-workbench.png
│   └── 02-approval.png
└── src/
    ├── main/java/com/myzhgjb/contractdraft/
    │   ├── ContractDraftingApplication.java
    │   ├── api/ContractController.java
    │   ├── approval/{ApprovalGate,PendingApproval}.java
    │   ├── audit/AuditService.java
    │   ├── checkpoint/{Checkpoint,CheckpointStore,ContractCodec}.java
    │   ├── domain/{Contract,Clause,ContractVersion,RiskFinding}.java
    │   ├── engine/ContractEngine.java
    │   ├── idempotency/IdempotencyService.java
    │   ├── rules/{ContractTemplates,VersionedRiskRules}.java
    │   └── statemachine/ContractState.java
    ├── main/resources/
    │   ├── application.yml
    │   └── static/{index.html,style.css,app.js}
    └── test/java/com/myzhgjb/contractdraft/{Fixture,ContractFlowTest}.java
```

## 五、运行

### 1. 环境要求

JDK 17、Maven 3.9+。无需数据库。

### 2. 打包

```bash
export PATH="$HOME/.workbuddy/binaries/maven/apache-maven-3.9.9/bin:$PATH"
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B clean package -DskipTests
```

实际输出（节选）：

```
[INFO] Building contract-drafting 1.0.0
[INFO] --- spring-boot-maven-plugin:3.2.5:repackage (repackage) @ contract-drafting ---
[INFO] BUILD SUCCESS
[INFO] Total time:  20.274 s
```

### 3. 启动

```bash
java -jar target/contract-drafting-1.0.0.jar --server.port=8131
```

实际启动日志：

```
Tomcat started on port 8131 (http) with context path ''
Started ContractDraftingApplication in 6.713 seconds (process running for 7.616)
```

### 4. 打开工作台 / 调接口示例

浏览器打开 <http://127.0.0.1:8131/>，点「一键演示」生成 4 份处在不同阶段的合同。

```bash
# 生成演示数据
curl -X POST http://127.0.0.1:8131/api/demo

# 新建一份采购合同
curl -X POST http://127.0.0.1:8131/api/contracts \
  -H "Content-Type: application/json" \
  -d '{"type":"采购合同","counterparty":"云端智造科技（上海）有限公司"}'

# 修订条款（会自动生成版本并重跑风险扫描）
curl -X POST http://127.0.0.1:8131/api/contracts/CT-757969-361/revise \
  -H "Content-Type: application/json" \
  -d '{"clauseCode":"4.2","body":"乙方赔偿责任上限为合同总额的 100%，不承担间接损失。","summary":"责任封顶","operator":"法务-张敏"}'

# 版本对比
curl "http://127.0.0.1:8131/api/contracts/CT-757969-361/diff?from=2&to=3"
```

### 5. 跑测试

```bash
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B test
```

实际输出：

```
[INFO] Tests run: 16, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 1.430 s -- in com.myzhgjb.contractdraft.ContractFlowTest
[INFO] Tests run: 16, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

## 六、运行截图

### 01-workbench.png

![](screenshots/01-workbench.png)

从图里能看到：

- 顶部 5 个 KPI：合同 4 份、条款 39 条、高风险条款 3 条、待人工复核 1 份、已签署 1 份；
- 左侧合同列表按阶段着色，采购合同标着「风险复核 · 3 高危」；
- 中间条款树按章节分组，命中风险的条款左边出现红色/橙色竖条，并标出风险条数；
- 右侧风险面板逐条给出等级、命中原文（可回查）与修改建议；
- 底部版本对比只列出被修订的 3.1 条款（付款账期 90 天 → 45 天），下面是版本留痕与检查点时间线。

### 02-approval.png

![](screenshots/02-approval.png)

从图里能看到：

- 服务合同处于「待签署」状态（第 4 个流程节点高亮）；
- 已修订的 4.1 / 4.2 / 5.1 三条高风险全部转为「通过」，只剩自动续约一条中风险；
- 底部审批卡片显示审批号 `AP-901cd86c`、风险等级 MEDIUM、检查点 #13，以及批准/驳回按钮；
- 版本留痕里 v3-v5 记录了三次修订，每条都标注该版本的高风险数。

## 七、接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/dashboard` | KPI、规则版本、审计事件、检查点 run 数 |
| GET | `/api/contracts` | 合同列表（含风险等级、版本号） |
| GET | `/api/contracts/{id}` | 合同详情 + 检查点 + 版本列表 |
| POST | `/api/contracts` | 按类型从模板创建合同 |
| POST | `/api/contracts/{id}/fill` | 填充变量，返回缺失变量 |
| POST | `/api/contracts/{id}/check` | 条款完整性校验 + 首次风险扫描 |
| POST | `/api/contracts/{id}/rescan` | 按当前规则版本重跑扫描 |
| POST | `/api/contracts/{id}/revise` | 修订条款，生成版本（幂等） |
| GET | `/api/contracts/{id}/versions` | 版本列表 |
| GET | `/api/contracts/{id}/diff?from=&to=` | 两版本逐条对比 |
| POST | `/api/contracts/{id}/submit` | 提交签署（高风险门禁 + 挂起审批） |
| POST | `/api/contracts/{id}/archive` | 归档 |
| POST | `/api/contracts/{id}/restart` | 模拟进程重启（丢弃内存） |
| POST | `/api/contracts/{id}/resume` | 从检查点重建上下文 |
| GET | `/api/approvals` | 待审批队列（含超时升级标记） |
| POST | `/api/approvals/{id}/approve` | 审批通过 → 签署 |
| POST | `/api/approvals/{id}/reject` | 驳回 → 回到风险复核 |
| GET | `/api/rules` | 规则版本历史与规则明细 |
| POST | `/api/rules/publish?version=&penaltyCapPct=&paymentDaysCap=` | 发布新规则版本 |
| GET | `/api/templates` | 合同类型与变量说明 |
| POST | `/api/demo` | 生成 4 份演示合同 |
| POST | `/api/reset` | 清空演示数据 |

## 八、实测数据

| 指标 | 实测值 |
|---|---|
| 演示合同数 | 4（采购 / 服务 / 销售 / 租赁 各一） |
| 条款总数 | 39 |
| 默认扫描命中 | 采购合同 5 条：3 高风险 + 2 中风险 |
| 高风险条款 | 违约金 30%、无限责任、单方解除 |
| 修订后版本数 | 采购合同 3 个版本（模板 / 填充 / 修订） |
| 采购合同检查点 | 8 条 |
| 单测数量 | 16，全部通过（1.43 s） |
| 启动耗时 | 6.713 s |

## 九、与原版/理想方案的差距

- 风险规则是**内置的规则引擎**，不是真正的语义模型；复杂条款（比如多层转委托）仍需法务人工判断；
- 条款 diff 是整条比较，没有做到字级高亮；
- 审批只有单级（法务总监），没有实现会签、或签和金额分级；
- 变量只做非空校验，没有做金额大小写、日期格式等领域校验；
- 签署只是生成本地签署编号，没有对接真实电子签（e签宝 / DocuSign）；
- 归档后没有做全文检索与到期提醒（那属于 contract-renewal 项目的范围）。

## 十、许可

MIT
