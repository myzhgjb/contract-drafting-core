package com.myzhgjb.contractdraft.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myzhgjb.contractdraft.approval.ApprovalGate;
import com.myzhgjb.contractdraft.approval.PendingApproval;
import com.myzhgjb.contractdraft.audit.AuditService;
import com.myzhgjb.contractdraft.checkpoint.Checkpoint;
import com.myzhgjb.contractdraft.checkpoint.CheckpointStore;
import com.myzhgjb.contractdraft.checkpoint.ContractCodec;
import com.myzhgjb.contractdraft.domain.Clause;
import com.myzhgjb.contractdraft.domain.Contract;
import com.myzhgjb.contractdraft.domain.ContractVersion;
import com.myzhgjb.contractdraft.domain.RiskFinding;
import com.myzhgjb.contractdraft.idempotency.IdempotencyService;
import com.myzhgjb.contractdraft.rules.ContractTemplates;
import com.myzhgjb.contractdraft.rules.VersionedRiskRules;
import com.myzhgjb.contractdraft.statemachine.ContractState;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 合同起草编排引擎。
 *
 * <p>一条显式状态链：模板生成 → 变量填充 → 条款校验 → 风险复核 → 提交签署
 * → 人工审批 → 签署 → 归档。每一步都做三件事：执行动作、更新状态、写检查点。</p>
 *
 * <p>两条硬约束：</p>
 * <ul>
 *   <li>变量没填全，不允许进入条款校验；</li>
 *   <li>还有高风险条款，不允许提交签署（人工复核门禁）。</li>
 * </ul>
 */
@Service
public class ContractEngine {

    private final Map<String, Contract> contracts = new ConcurrentHashMap<>();
    private final Map<String, String> signedRegistry = new ConcurrentHashMap<>();

    private final CheckpointStore checkpointStore;
    private final IdempotencyService idempotency;
    private final ApprovalGate approvalGate;
    private final VersionedRiskRules riskRules;
    private final AuditService audit;

    private final ObjectMapper mapper = new ObjectMapper();

    public ContractEngine(CheckpointStore checkpointStore, IdempotencyService idempotency,
                          ApprovalGate approvalGate, VersionedRiskRules riskRules,
                          AuditService audit) {
        this.checkpointStore = checkpointStore;
        this.idempotency = idempotency;
        this.approvalGate = approvalGate;
        this.riskRules = riskRules;
        this.audit = audit;
    }

    /** 启动时扫描未完结 run，把上下文捞回内存。 */
    @PostConstruct
    public void recoverUnfinished() {
        for (String runId : checkpointStore.listRuns()) {
            Optional<Checkpoint> last = checkpointStore.loadLatest(runId);
            if (last.isEmpty()) {
                continue;
            }
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = mapper.readValue(last.get().payload(), Map.class);
                Contract c = ContractCodec.decode(payload);
                if (!c.getState().isTerminal()) {
                    contracts.putIfAbsent(c.getId(), c);
                }
            } catch (Exception e) {
                System.err.println("[恢复] 检查点解析失败 run=" + runId + " : " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------ 创建与填充

    public Contract createContract(String type, String counterparty) {
        String safeType = ContractTemplates.exists(type) ? type : "采购合同";
        String id = "CT-" + System.currentTimeMillis() % 1_000_000
                + "-" + (int) (Math.random() * 900 + 100);
        Contract c = new Contract(id, safeType, counterparty == null || counterparty.isBlank()
                ? "未填写相对方" : counterparty);
        c.setRunId("RUN-" + id);
        for (Clause clause : ContractTemplates.build(safeType)) {
            c.addClause(clause);
        }
        contracts.put(id, c);
        checkpoint(c, "create_from_template");
        c.snapshot("按「" + safeType + "」模板生成初始条款", "system");
        checkpoint(c, "snapshot_v1");
        audit.record(id, "create", "user", "create_from_template",
                "按模板「" + safeType + "」生成 " + c.getClauses().size() + " 条条款", 0, "ok");
        return c;
    }

    /**
     * 填充变量。缺失的变量会如实返回，绝不静默用空串代替。
     */
    public Map<String, Object> fillVariables(String id, Map<String, String> vars) {
        Contract c = require(id);
        synchronized (c) {
            long t0 = System.currentTimeMillis();
            if (c.getState() != ContractState.DRAFT && c.getState() != ContractState.CLAUSE_CHECK) {
                throw new IllegalStateException("当前状态 " + c.getState().label() + " 不允许修改变量");
            }
            c.putVars(vars);
            List<String> missing = new ArrayList<>();
            for (Clause clause : c.getClauses()) {
                for (String name : clause.apply(c.getVars())) {
                    if (!missing.contains(name)) {
                        missing.add(name);
                    }
                }
            }
            checkpoint(c, "fill_variables");
            audit.record(id, "fill_variables", "user", "fill",
                    missing.isEmpty() ? "变量填充完整" : "仍缺少变量: " + String.join(",", missing),
                    System.currentTimeMillis() - t0, missing.isEmpty() ? "ok" : "incomplete");

            boolean moved = false;
            if (missing.isEmpty() && c.getState() == ContractState.DRAFT) {
                c.moveTo(ContractState.CLAUSE_CHECK);
                // 变量填充完成本身也是一个版本：以后对比时能看到"模板 → 渲染稿"的差异
                c.snapshot("变量填充完整，进入条款校验", "user");
                checkpoint(c, "clause_check_ready");
                moved = true;
            }

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("contract", c.toView());
            m.put("missingVars", missing);
            m.put("movedToClauseCheck", moved);
            return m;
        }
    }

    /**
     * 条款完整性校验：占位符残留、正文过短、条款数量不足都会被退回。
     */
    public Map<String, Object> checkClauses(String id) {
        Contract c = require(id);
        synchronized (c) {
            long t0 = System.currentTimeMillis();
            if (c.getState() != ContractState.CLAUSE_CHECK) {
                throw new IllegalStateException("只有「条款校验」状态可以执行校验，当前为 "
                        + c.getState().label());
            }
            List<String> problems = new ArrayList<>();
            for (Clause clause : c.getClauses()) {
                if (!clause.unfilledVars().isEmpty()) {
                    problems.add("条款 " + clause.getCode() + " 变量未填: "
                            + String.join(",", clause.unfilledVars()));
                }
                if (clause.getBody() == null || clause.getBody().length() < 10) {
                    problems.add("条款 " + clause.getCode() + " 正文过短（<10 字）");
                }
            }
            if (c.getClauses().size() < 5) {
                problems.add("条款数量不足 5 条，模板可能不完整");
            }

            if (!problems.isEmpty()) {
                // 校验没通过：退回草稿补齐，不允许带着问题进入风险复核
                c.moveTo(ContractState.DRAFT);
                checkpoint(c, "clause_check_failed");
                audit.record(id, "clause_check", "agent", "check",
                        "校验未通过：" + String.join("；", problems),
                        System.currentTimeMillis() - t0, "rejected");
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("contract", c.toView());
                m.put("passed", false);
                m.put("problems", problems);
                return m;
            }

            VersionedRiskRules.ScanResult scan = riskRules.scan(c);
            c.setRiskRuleVersion(scan.ruleVersion());
            c.setFindings(scan.findings());
            c.moveTo(ContractState.RISK_REVIEW);
            checkpoint(c, "clause_check_passed");
            checkpoint(c, "risk_scan");
            audit.record(id, "clause_check", "agent", "check",
                    "条款校验通过，风险扫描（" + scan.ruleVersion() + "）命中 "
                            + scan.findings().size() + " 条，高风险 " + c.highRiskCount() + " 条",
                    System.currentTimeMillis() - t0, "ok");

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("contract", c.toView());
            m.put("passed", true);
            m.put("problems", List.of());
            return m;
        }
    }

    /** 单独重跑风险扫描（规则可能刚发布了新版本）。 */
    public Map<String, Object> rescanRisk(String id) {
        Contract c = require(id);
        synchronized (c) {
            if (c.getState() != ContractState.RISK_REVIEW) {
                throw new IllegalStateException("只有「风险复核」状态可以重跑风险扫描");
            }
            VersionedRiskRules.ScanResult scan = riskRules.scan(c);
            c.setRiskRuleVersion(scan.ruleVersion());
            c.setFindings(scan.findings());
            checkpoint(c, "risk_scan");
            audit.record(id, "risk_scan", "agent", "scan",
                    "重跑风险扫描（" + scan.ruleVersion() + "），命中 " + scan.findings().size() + " 条",
                    0, "ok");
            return c.toView();
        }
    }

    // ------------------------------------------------------------ 修订与版本

    /**
     * 修订条款正文。
     *
     * <p>每次内容不同的修改生成一个版本；重复提交完全相同的内容不会多出版本
     * （幂等键 = 合同 + 条款 + 内容摘要）。</p>
     */
    public Map<String, Object> revise(String id, String clauseCode, String newBody,
                                      String summary, String operator) {
        Contract c = require(id);
        synchronized (c) {
            long t0 = System.currentTimeMillis();
            if (c.getState() == ContractState.PENDING_SIGN
                    || c.getState() == ContractState.SIGNED
                    || c.getState() == ContractState.ARCHIVED) {
                throw new IllegalStateException("合同已进入「" + c.getState().label()
                        + "」，需先驳回或撤回才能修改条款");
            }
            if (newBody == null || newBody.trim().length() < 10) {
                throw new IllegalArgumentException("条款正文不得少于 10 个字");
            }
            Clause clause = c.clause(clauseCode);
            if (clause == null) {
                throw new IllegalArgumentException("条款不存在: " + clauseCode);
            }
            if (newBody.equals(clause.getBody())) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("contract", c.toView());
                m.put("duplicate", true);
                m.put("version", c.getCurrentVersion());
                audit.record(id, "revise", operator, "no_change",
                        "条款 " + clauseCode + " 内容未变化，未生成新版本", 0, "skipped");
                return m;
            }

            String key = idempotency.key("revise:" + id + ":" + clauseCode,
                    sha256(newBody));
            int before = c.getCurrentVersion();
            ContractVersion version = idempotency.execute(key,
                    () -> {
                        clause.revise(newBody);
                        return c.snapshot(summary == null || summary.isBlank()
                                ? "修订条款 " + clauseCode : summary, operator);
                    },
                    v -> String.valueOf(v.version()),
                    no -> c.version(Integer.parseInt(no)),
                    () -> c.version(before + 1));

            // 修订后立刻重扫风险，保证结论与正文一致
            VersionedRiskRules.ScanResult scan = riskRules.scan(c);
            c.setRiskRuleVersion(scan.ruleVersion());
            c.setFindings(scan.findings());
            checkpoint(c, "revise_clause");
            checkpoint(c, "risk_rescan");
            audit.record(id, "revise", operator, "revise_clause",
                    "条款 " + clauseCode + " 修订为 v" + version.version()
                            + "，重扫后高风险 " + c.highRiskCount() + " 条",
                    System.currentTimeMillis() - t0, "ok");

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("contract", c.toView());
            m.put("duplicate", false);
            m.put("version", version.version());
            return m;
        }
    }

    public List<Map<String, Object>> listVersions(String id) {
        Contract c = require(id);
        List<Map<String, Object>> list = new ArrayList<>();
        for (ContractVersion v : c.getVersions()) {
            list.add(v.toView());
        }
        return list;
    }

    /**
     * 版本对比：逐条款比较两个版本的正文快照。
     */
    public Map<String, Object> diff(String id, int from, int to) {
        Contract c = require(id);
        ContractVersion a = c.version(from);
        ContractVersion b = c.version(to);
        if (a == null || b == null) {
            throw new IllegalArgumentException("版本不存在: " + (a == null ? from : to));
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        int changed = 0;
        for (Clause clause : c.getClauses()) {
            String code = clause.getCode();
            String oldBody = a.clauseBodies().get(code);
            String newBody = b.clauseBodies().get(code);
            boolean isChanged = oldBody != null && newBody != null && !oldBody.equals(newBody);
            if (isChanged) {
                changed++;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("code", code);
            row.put("title", clause.getTitle());
            row.put("oldBody", oldBody);
            row.put("newBody", newBody);
            row.put("changed", isChanged);
            rows.add(row);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", from);
        m.put("to", to);
        m.put("fromSummary", a.summary());
        m.put("toSummary", b.summary());
        m.put("changedClauses", changed);
        m.put("rows", rows);
        return m;
    }

    // ------------------------------------------------------------ 签署与审批

    /**
     * 提交签署：高风险未清时直接拒绝，这是人工复核门禁的业务前置条件。
     */
    public Map<String, Object> submitForSign(String id, String operator) {
        Contract c = require(id);
        synchronized (c) {
            if (c.getState() != ContractState.RISK_REVIEW) {
                throw new IllegalStateException("只有「风险复核」状态可以提交签署，当前为 "
                        + c.getState().label());
            }
            if (c.highRiskCount() > 0) {
                throw new IllegalStateException("仍有 " + c.highRiskCount()
                        + " 条高风险条款未处理，不能提交签署");
            }
            c.moveTo(ContractState.PENDING_SIGN);
            checkpoint(c, "submit_for_sign");
            PendingApproval approval = approvalGate.request(c.getId(), "sign_contract",
                    "合同 " + c.getId() + "（" + c.getType() + " / " + c.getCounterparty()
                            + "）共 " + c.getClauses().size() + " 条条款，风险等级 " + c.riskLevel(),
                    c.riskLevel(), checkpointStore.count(c.getRunId()));
            c.setPendingApprovalId(approval.getApprovalId());
            checkpoint(c, "approval_pending");
            audit.record(id, "submit", operator, "request_approval",
                    "提交签署并挂起人工审批 " + approval.getApprovalId(), 0, "pending");

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("contract", c.toView());
            m.put("approval", approval.toView());
            return m;
        }
    }

    public Map<String, Object> approve(String approvalId, String operator, String comment) {
        PendingApproval approval = approvalGate.get(approvalId);
        if (!approval.isPending()) {
            throw new IllegalStateException("该审批已处理，不能重复决策");
        }
        Contract c = contracts.get(approval.getSubjectId());
        if (c == null) {
            c = loadFromDisk(approval.getSubjectId());
            contracts.put(c.getId(), c);
        }
        Contract resolved = c;
        synchronized (resolved) {
            // 由门禁统一落决策并持久化，避免"内存已决策、磁盘没落盘"的两套状态
            approvalGate.approve(approvalId, operator, comment);

            String signedNo = idempotency.execute(
                    idempotency.key("sign:" + resolved.getId(),
                            resolved.getId() + "#" + resolved.getCurrentVersion()),
                    () -> {
                        String no = "SIGN-" + shortHash(resolved.getId());
                        signedRegistry.put(resolved.getId(), no);
                        return no;
                    },
                    x -> x, x -> x,
                    () -> signedRegistry.get(resolved.getId()));

            resolved.moveTo(ContractState.SIGNED);
            resolved.setPendingApprovalId(null);
            checkpoint(resolved, "signed");
            audit.record(resolved.getId(), "approve", operator, "sign",
                    "审批通过，签署编号 " + signedNo + "，版本 v" + resolved.getCurrentVersion(),
                    0, "ok");

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("contract", resolved.toView());
            m.put("approval", approval.toView());
            m.put("signedNo", signedNo);
            m.put("signedOnce", signedRegistry.containsKey(resolved.getId()));
            return m;
        }
    }

    public Map<String, Object> reject(String approvalId, String operator, String comment) {
        PendingApproval approval = approvalGate.get(approvalId);
        if (!approval.isPending()) {
            throw new IllegalStateException("该审批已处理，不能重复决策");
        }
        Contract c = contracts.get(approval.getSubjectId());
        if (c == null) {
            c = loadFromDisk(approval.getSubjectId());
            contracts.put(c.getId(), c);
        }
        synchronized (c) {
            approvalGate.reject(approvalId, operator, comment);
            c.moveTo(ContractState.RISK_REVIEW);
            c.setPendingApprovalId(null);
            checkpoint(c, "approval_rejected");
            audit.record(c.getId(), "approval", operator, "reject",
                    "审批驳回：" + (comment == null ? "未填写原因" : comment), 0, "rejected");

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("contract", c.toView());
            m.put("approval", approval.toView());
            return m;
        }
    }

    public Contract archive(String id) {
        Contract c = require(id);
        synchronized (c) {
            c.moveTo(ContractState.ARCHIVED);
            checkpoint(c, "archive");
            audit.record(id, "archive", "user", "archive", "合同归档，后续不再变更", 0, "ok");
            return c;
        }
    }

    // ------------------------------------------------------------ 恢复

    /** 内存里没有就从最后一条检查点重建；已有则直接续跑。 */
    public Contract resume(String id) {
        Contract c = contracts.get(id);
        if (c == null) {
            c = loadFromDisk(id);
            contracts.put(id, c);
            audit.record(id, "recover", "system", "load_checkpoint",
                    "内存上下文丢失，已从检查点重建（第 "
                            + checkpointStore.count(c.getRunId()) + " 条）", 0, "ok");
        }
        return c;
    }

    /** 演示用：丢弃内存上下文（模拟进程被重启），下一步 resume 会从磁盘重建。 */
    public Map<String, Object> simulateRestart(String id) {
        Contract c = require(id);
        int seq = checkpointStore.count(c.getRunId());
        contracts.remove(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("purged", true);
        m.put("checkpointSeq", seq);
        m.put("state", c.getState().name());
        audit.record(id, "simulate_restart", "system", "purge_memory",
                "模拟进程重启：内存上下文已丢弃，磁盘检查点保留 " + seq + " 条", 0, "ok");
        return m;
    }

    private Contract loadFromDisk(String id) {
        String runId = "RUN-" + id;
        Optional<Checkpoint> last = checkpointStore.loadLatest(runId);
        if (last.isEmpty()) {
            throw new IllegalArgumentException("找不到该合同的检查点: " + id);
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = mapper.readValue(last.get().payload(), Map.class);
            return ContractCodec.decode(payload);
        } catch (Exception e) {
            throw new IllegalStateException("检查点解析失败: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------ 查询

    public Contract require(String id) {
        Contract c = contracts.get(id);
        if (c == null) {
            throw new IllegalArgumentException("合同不存在: " + id);
        }
        return c;
    }

    public List<Contract> list() {
        return contracts.values().stream()
                .sorted(Comparator.comparing(Contract::getCreatedAt).reversed())
                .toList();
    }

    public List<Map<String, Object>> listViews() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Contract c : list()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.getId());
            m.put("type", c.getType());
            m.put("counterparty", c.getCounterparty());
            m.put("state", c.getState().name());
            m.put("stateLabel", c.getState().label());
            m.put("riskLevel", c.riskLevel());
            m.put("riskScore", c.riskScore());
            m.put("highRiskCount", c.highRiskCount());
            m.put("clauseCount", c.getClauses().size());
            m.put("currentVersion", c.getCurrentVersion());
            m.put("updatedAt", c.getUpdatedAt().toString());
            list.add(m);
        }
        return list;
    }

    public Map<String, Object> dashboard() {
        long total = contracts.size();
        long clauses = contracts.values().stream().mapToLong(c -> c.getClauses().size()).sum();
        long highRisk = contracts.values().stream()
                .flatMap(c -> c.getFindings().stream()).filter(RiskFinding::isHigh).count();
        long pendingReview = contracts.values().stream()
                .filter(c -> c.getState() == ContractState.RISK_REVIEW).count();
        long pendingSign = contracts.values().stream()
                .filter(c -> c.getState() == ContractState.PENDING_SIGN).count();
        long signed = contracts.values().stream()
                .filter(c -> c.getState() == ContractState.SIGNED
                        || c.getState() == ContractState.ARCHIVED).count();
        long versions = contracts.values().stream().mapToLong(Contract::getCurrentVersion).sum();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalContracts", total);
        m.put("totalClauses", clauses);
        m.put("highRiskClauses", highRisk);
        m.put("pendingReview", pendingReview);
        m.put("pendingSign", pendingSign);
        m.put("signed", signed);
        m.put("versionCount", versions);
        m.put("ruleVersion", riskRules.activeVersion());
        m.put("ruleHistory", riskRules.history().stream().map(VersionedRiskRules.RuleSet::toView).toList());
        m.put("events", audit.viewEvents(null));
        m.put("eventCount", audit.eventCount());
        m.put("checkpointRuns", checkpointStore.listRuns().size());
        return m;
    }

    public List<Map<String, Object>> checkpointsOf(String id) {
        return checkpointStore.loadAll("RUN-" + id).stream()
                .map(cp -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("seq", cp.seq());
                    m.put("step", cp.step());
                    m.put("state", cp.state());
                    m.put("createdAt", cp.createdAt());
                    return m;
                }).toList();
    }

    public Map<String, Object> templates() {
        return ContractTemplates.describe();
    }

    public Map<String, Object> rulesView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("activeVersion", riskRules.activeVersion());
        m.put("active", riskRules.active().toView());
        m.put("history", riskRules.history().stream()
                .map(VersionedRiskRules.RuleSet::toView).toList());
        m.put("rules", riskRules.rules().stream().map(r -> {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("code", r.code());
            v.put("name", r.name());
            v.put("severity", r.severity());
            v.put("kind", r.kind().name());
            v.put("suggestion", r.suggestion());
            return v;
        }).toList());
        return m;
    }

    public void resetAll() {
        for (Contract c : contracts.values()) {
            checkpointStore.clear(c.getRunId());
        }
        contracts.clear();
        signedRegistry.clear();
        audit.reset();
        approvalGate.clear();
    }

    // ------------------------------------------------------------ 演示数据

    /**
     * 造 4 份处在不同阶段的合同，让工作台一次就能看到全链路。
     */
    public Map<String, Object> seedDemo() {
        // 1) 采购合同：变量齐全，存在无限责任 / 单方解除 / 违约金 30%，停在风险复核
        Contract a = createContract("采购合同", "云端智造科技（上海）有限公司");
        fillVariables(a.getId(), Map.of(
                "partyA", "明泽工业集团", "partyB", "云端智造科技（上海）有限公司",
                "amount", "1,280,000", "payDays", "90", "deliveryDays", "30",
                "penaltyPct", "30", "jurisdiction", "乙方所在地", "contractTerm", "12"));
        checkClauses(a.getId());
        // 再把 90 天账期改成 45 天：演示"修订 → 重扫 → 风险减少"并产生可对比的版本
        revise(a.getId(), "3.1",
                "甲方在验收合格后 45 日内支付货款；逾期付款按日万分之五计息。",
                "付款账期由 90 天缩短至 45 天", "财务-周航");

        // 2) 服务合同：已把三条高风险条款改掉，提交签署中，等人工审批
        Contract b = createContract("服务合同", "金石数据服务有限公司");
        fillVariables(b.getId(), Map.of(
                "partyA", "明泽工业集团", "partyB", "金石数据服务有限公司",
                "amount", "360,000", "payDays", "30", "deliveryDays", "15",
                "penaltyPct", "30", "jurisdiction", "我方所在地", "contractTerm", "6"));
        checkClauses(b.getId());
        revise(b.getId(), "4.1",
                "任何一方违约，应向守约方支付合同总额 5% 的违约金，赔偿范围限于直接损失。",
                "违约金比例下调至 5%，限定直接损失", "法务-张敏");
        revise(b.getId(), "4.2",
                "乙方就本合同项下义务的赔偿责任上限为合同总额的 100%，不承担间接损失与可得利益损失。",
                "增加责任上限，排除间接损失", "法务-张敏");
        revise(b.getId(), "5.1",
                "双方协商一致可以解除本合同；任一方单方解除须提前 30 日书面通知对方并说明理由。",
                "单方解除改为提前通知", "法务-张敏");
        submitForSign(b.getId(), "法务-张敏");

        // 3) 销售合同：风险已清并审批通过，已签署
        Contract cc = createContract("销售合同", "华泰电气制造有限公司");
        fillVariables(cc.getId(), Map.of(
                "partyA", "明泽工业集团", "partyB", "华泰电气制造有限公司",
                "amount", "880,000", "payDays", "30", "deliveryDays", "20",
                "penaltyPct", "12", "jurisdiction", "合同履行地", "contractTerm", "12"));
        checkClauses(cc.getId());
        revise(cc.getId(), "5.1",
                "双方协商一致可以解除合同；任一方单方解除须提前 30 日书面通知对方。",
                "删除单方无条件解除", "法务-李珂");
        Map<String, Object> submitted = submitForSign(cc.getId(), "法务-李珂");
        @SuppressWarnings("unchecked")
        Map<String, Object> approval = (Map<String, Object>) submitted.get("approval");
        approve((String) approval.get("approvalId"), "法务总监-王颖", "条款风险可接受，同意签署");

        // 4) 租赁合同：只填了部分变量，停在草稿（演示缺失变量校验）
        Contract d = createContract("租赁合同", "恒信物业管理有限公司");
        fillVariables(d.getId(), Map.of(
                "partyA", "明泽工业集团", "partyB", "恒信物业管理有限公司",
                "amount", "65,000", "contractTerm", "24"));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("created", List.of(a.getId(), b.getId(), cc.getId(), d.getId()));
        m.put("message", "已生成 4 份演示合同");
        return m;
    }

    // ------------------------------------------------------------ 内部

    private void checkpoint(Contract c, String step) {
        c.setLastCompletedStep(step);
        long seq = checkpointStore.count(c.getRunId()) + 1;
        checkpointStore.append(c.getRunId(), seq, step, c);
    }

    private static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(input.hashCode());
        }
    }

    private static String shortHash(String input) {
        return sha256(input).substring(0, 8).toUpperCase();
    }
}
