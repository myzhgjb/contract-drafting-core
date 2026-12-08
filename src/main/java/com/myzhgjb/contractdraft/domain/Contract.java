package com.myzhgjb.contractdraft.domain;

import com.myzhgjb.contractdraft.statemachine.ContractState;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 合同聚合根。
 *
 * <p>它既是业务单据，也是长任务的完整上下文：条款、变量、风险结论、版本历史、
 * 审批引用全部在里面。任何一次状态推进前后都会落检查点，服务重启后可按最后
 * 一条快照原样重建。</p>
 */
public class Contract {

    private final String id;
    private final String type;
    private final String counterparty;
    private final Instant createdAt = Instant.now();

    private ContractState state = ContractState.DRAFT;
    private Instant updatedAt = Instant.now();

    private String runId;
    private String lastCompletedStep;
    private String pendingApprovalId;
    private String riskRuleVersion;

    private final Map<String, String> vars = new LinkedHashMap<>();
    private final List<Clause> clauses = new ArrayList<>();
    private final List<RiskFinding> findings = new ArrayList<>();
    private final List<ContractVersion> versions = new ArrayList<>();
    private int currentVersion = 0;

    public Contract(String id, String type, String counterparty) {
        this.id = id;
        this.type = type;
        this.counterparty = counterparty;
    }

    public String getId() { return id; }
    public String getType() { return type; }
    public String getCounterparty() { return counterparty; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public ContractState getState() { return state; }

    public void moveTo(ContractState next) {
        this.state = this.state.requireTransitionTo(next);
        this.updatedAt = Instant.now();
    }

    public void restoreState(ContractState restored) {
        this.state = restored;
        this.updatedAt = Instant.now();
    }

    public String getRunId() { return runId; }
    public void setRunId(String runId) { this.runId = runId; }

    public String getLastCompletedStep() { return lastCompletedStep; }
    public void setLastCompletedStep(String step) { this.lastCompletedStep = step; }

    public String getPendingApprovalId() { return pendingApprovalId; }
    public void setPendingApprovalId(String v) { this.pendingApprovalId = v; }

    public String getRiskRuleVersion() { return riskRuleVersion; }
    public void setRiskRuleVersion(String v) { this.riskRuleVersion = v; }

    public Map<String, String> getVars() { return vars; }
    public void putVars(Map<String, String> incoming) {
        if (incoming != null) {
            incoming.forEach((k, v) -> {
                if (v != null) {
                    vars.put(k, v);
                }
            });
        }
    }

    public List<Clause> getClauses() { return clauses; }
    public void addClause(Clause c) { clauses.add(c); }

    public Clause clause(String code) {
        return clauses.stream().filter(c -> c.getCode().equals(code)).findFirst().orElse(null);
    }

    public List<RiskFinding> getFindings() { return findings; }

    public void setFindings(List<RiskFinding> list) {
        findings.clear();
        if (list != null) {
            findings.addAll(list);
        }
        this.updatedAt = Instant.now();
    }

    public List<ContractVersion> getVersions() { return versions; }
    public int getCurrentVersion() { return currentVersion; }

    /** 生成一个版本快照；重放同一内容时由幂等层拦截，不会重复生成。 */
    public ContractVersion snapshot(String summary, String operator) {
        int next = currentVersion + 1;
        Map<String, String> bodies = new LinkedHashMap<>();
        for (Clause c : clauses) {
            bodies.put(c.getCode(), c.getBody());
        }
        ContractVersion v = new ContractVersion(next, summary, operator, (int) highRiskCount(),
                bodies, Instant.now().toString());
        versions.add(v);
        currentVersion = next;
        return v;
    }

    /** 从检查点恢复版本历史（跳过版本校验） */
    public void restoreVersion(ContractVersion v) {
        versions.add(v);
        currentVersion = Math.max(currentVersion, v.version());
    }

    public ContractVersion version(int no) {
        return versions.stream().filter(v -> v.version() == no).findFirst().orElse(null);
    }

    public long highRiskCount() {
        return findings.stream().filter(RiskFinding::isHigh).count();
    }

    public long mediumRiskCount() {
        return findings.stream().filter(f -> "MEDIUM".equals(f.severity())).count();
    }

    public String riskLevel() {
        if (findings.isEmpty()) {
            return "NONE";
        }
        if (highRiskCount() > 0) {
            return "HIGH";
        }
        return mediumRiskCount() > 0 ? "MEDIUM" : "LOW";
    }

    /** 风险评分：高风险 10 分、中风险 4 分、低风险 1 分，用于排序与展示 */
    public int riskScore() {
        int score = 0;
        for (RiskFinding f : findings) {
            score += switch (f.severity()) {
                case "HIGH" -> 10;
                case "MEDIUM" -> 4;
                default -> 1;
            };
        }
        return score;
    }

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("type", type);
        m.put("counterparty", counterparty);
        m.put("state", state.name());
        m.put("stateLabel", state.label());
        m.put("createdAt", createdAt.toString());
        m.put("updatedAt", updatedAt.toString());
        m.put("runId", runId);
        m.put("lastCompletedStep", lastCompletedStep);
        m.put("pendingApprovalId", pendingApprovalId);
        m.put("riskRuleVersion", riskRuleVersion);
        m.put("riskLevel", riskLevel());
        m.put("riskScore", riskScore());
        m.put("highRiskCount", highRiskCount());
        m.put("mediumRiskCount", mediumRiskCount());
        m.put("currentVersion", currentVersion);
        m.put("vars", vars);

        List<Map<String, Object>> clauseViews = new ArrayList<>();
        for (Clause c : clauses) {
            clauseViews.add(c.toView());
        }
        m.put("clauses", clauseViews);
        m.put("clauseCount", clauses.size());

        List<Map<String, Object>> findingViews = new ArrayList<>();
        for (RiskFinding f : findings) {
            findingViews.add(f.toView());
        }
        m.put("findings", findingViews);

        List<Map<String, Object>> versionViews = new ArrayList<>();
        for (ContractVersion v : versions) {
            versionViews.add(v.toView());
        }
        m.put("versions", versionViews);
        return m;
    }
}
