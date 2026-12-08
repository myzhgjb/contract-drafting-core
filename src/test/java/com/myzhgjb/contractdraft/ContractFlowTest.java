package com.myzhgjb.contractdraft;

import com.myzhgjb.contractdraft.approval.PendingApproval;
import com.myzhgjb.contractdraft.checkpoint.Checkpoint;
import com.myzhgjb.contractdraft.domain.Contract;
import com.myzhgjb.contractdraft.statemachine.ContractState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 合同起草核心行为测试：状态机、变量校验、风险规则、版本留痕、幂等、审批门禁、检查点恢复。
 */
class ContractFlowTest {

    private Fixture f;

    @BeforeEach
    void setUp() {
        f = new Fixture();
    }

    @AfterEach
    void tearDown() {
        f.cleanup();
    }

    @Test
    @DisplayName("模板生成：按类型生成 10 条条款并打出版本 1")
    void createFromTemplate() {
        Contract c = f.engine.createContract("采购合同", "云端智造");
        assertEquals(ContractState.DRAFT, c.getState());
        assertEquals(10, c.getClauses().size());
        assertEquals(1, c.getCurrentVersion());
        assertTrue(c.getClauses().stream().anyMatch(x -> x.getCode().equals("4.2")));
        assertFalse(f.checkpoints(c.getId()).isEmpty());
    }

    @Test
    @DisplayName("变量缺失：如实返回缺失变量，状态停在草稿不允许前移")
    void missingVariablesKeepDraft() {
        Contract c = f.engine.createContract("租赁合同", "恒信物业");
        Map<String, Object> r = f.engine.fillVariables(c.getId(), Map.of(
                "partyA", "明泽工业集团", "amount", "65000"));

        assertTrue(((List<?>) r.get("missingVars")).contains("jurisdiction"));
        assertTrue(((List<?>) r.get("missingVars")).contains("penaltyPct"));
        assertEquals(ContractState.DRAFT, f.engine.require(c.getId()).getState());
        // 正文保留占位符，不用空串糊弄
        assertTrue(c.clause("6.1").getBody().contains("${jurisdiction}"));
    }

    @Test
    @DisplayName("变量填全后自动进入条款校验状态")
    void completeVariablesMoveToClauseCheck() {
        Contract c = f.engine.createContract("采购合同", "云端智造");
        Map<String, Object> r = f.engine.fillVariables(c.getId(), Fixture.fullVars());
        assertTrue(((List<?>) r.get("missingVars")).isEmpty());
        assertEquals(ContractState.CLAUSE_CHECK, f.engine.require(c.getId()).getState());
        assertFalse(c.clause("4.1").getBody().contains("${"));
    }

    @Test
    @DisplayName("风险扫描：命中无限责任 / 单方解除 / 违约金 30% 三条高风险")
    void riskScanFindsHighRisks() {
        Contract c = f.newFilledChecked();
        assertEquals(ContractState.RISK_REVIEW, c.getState());
        assertEquals(3, c.highRiskCount(), "高风险条款数应为 3，实际: "
                + c.getFindings().stream().map(x -> x.code()).toList());
        assertTrue(c.getFindings().stream().anyMatch(x -> x.code().equals("R-UNLIMITED")));
        assertTrue(c.getFindings().stream().anyMatch(x -> x.code().equals("R-PENALTY")));
        assertTrue(c.getFindings().stream().anyMatch(x -> x.code().equals("R-JURISDICTION")));
        assertEquals("HIGH", c.riskLevel());
        assertEquals("v2026.11", c.getRiskRuleVersion());
    }

    @Test
    @DisplayName("非法状态跳步被拒绝：草稿不能直接提交签署")
    void illegalShortcutRejected() {
        Contract c = f.engine.createContract("采购合同", "云端智造");
        assertThrows(IllegalStateException.class, () -> c.moveTo(ContractState.PENDING_SIGN));
        assertEquals(ContractState.DRAFT, c.getState());
    }

    @Test
    @DisplayName("草稿状态不能执行条款校验，必须先填完变量")
    void checkRequiresClauseCheckState() {
        Contract c = f.engine.createContract("采购合同", "云端智造");
        assertThrows(IllegalStateException.class, () -> f.engine.checkClauses(c.getId()));
    }

    @Test
    @DisplayName("人工复核门禁：仍有高风险时提交签署被拒绝，且不产生审批单")
    void highRiskBlocksSubmit() {
        Contract c = f.newFilledChecked();
        assertThrows(IllegalStateException.class, () -> f.engine.submitForSign(c.getId(), "法务"));
        assertEquals(ContractState.RISK_REVIEW, f.engine.require(c.getId()).getState());
        assertTrue(f.gate.listPending().isEmpty());
    }

    @Test
    @DisplayName("修订条款生成新版本，风险下降，版本 diff 只标出被改的那一条")
    void reviseCreatesVersionAndLowersRisk() {
        Contract c = f.newFilledChecked();
        Map<String, Object> r = f.engine.revise(c.getId(), "4.2",
                "乙方赔偿责任上限为合同总额的 100%，不承担间接损失与可得利益损失。",
                "责任封顶", "法务-张敏");

        assertEquals(false, r.get("duplicate"));
        assertEquals(3, f.engine.require(c.getId()).getCurrentVersion());
        assertEquals(2, f.engine.require(c.getId()).highRiskCount());

        Map<String, Object> diff = f.engine.diff(c.getId(), 2, 3);
        assertEquals(1, ((Number) diff.get("changedClauses")).intValue());
        List<Map<String, Object>> rows = castRows(diff);
        Map<String, Object> row = rows.stream()
                .filter(x -> "4.2".equals(x.get("code"))).findFirst().orElseThrow();
        assertEquals(Boolean.TRUE, row.get("changed"));
        assertTrue(String.valueOf(row.get("oldBody")).contains("无限责任"));
        assertTrue(String.valueOf(row.get("newBody")).contains("100%"));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castRows(Map<String, Object> diff) {
        return (List<Map<String, Object>>) diff.get("rows");
    }

    @Test
    @DisplayName("幂等重放：重复提交完全相同的修订，不会多出版本")
    void repeatedRevisionIsIdempotent() {
        Contract c = f.newFilledChecked();
        String body = "乙方赔偿责任上限为合同总额的 100%，不承担间接损失。";
        f.engine.revise(c.getId(), "4.2", body, "责任封顶", "法务-张敏");
        Map<String, Object> again = f.engine.revise(c.getId(), "4.2", body, "责任封顶", "法务-张敏");

        assertEquals(Boolean.TRUE, again.get("duplicate"));
        assertEquals(3, f.engine.require(c.getId()).getCurrentVersion());
        assertTrue(f.idem.isDone(f.idem.key("revise:" + c.getId() + ":4.2",
                sha(body))));
    }

    @Test
    @DisplayName("提交签署需人工审批，审批通过后签署且只生成一个签署编号")
    void submitAndApproveSignsOnce() {
        Contract c = f.newFilledChecked();
        fixAllHighRisks(c);

        Map<String, Object> submitted = f.engine.submitForSign(c.getId(), "法务-张敏");
        assertEquals(ContractState.PENDING_SIGN, f.engine.require(c.getId()).getState());
        String approvalId = (String) ((Map<?, ?>) submitted.get("approval")).get("approvalId");
        assertEquals(1, f.gate.listPending().size());

        Map<String, Object> result = f.engine.approve(approvalId, "法务总监", "同意签署");
        assertEquals(ContractState.SIGNED, f.engine.require(c.getId()).getState());
        assertEquals(Boolean.TRUE, result.get("signedOnce"));

        // 重复审批必须被拒，不会重复生成签署单
        assertThrows(IllegalStateException.class,
                () -> f.engine.approve(approvalId, "法务总监", "再点一次"));
    }

    @Test
    @DisplayName("审批驳回回到风险复核，可以继续修订")
    void rejectReturnsToRiskReview() {
        Contract c = f.newFilledChecked();
        fixAllHighRisks(c);
        Map<String, Object> submitted = f.engine.submitForSign(c.getId(), "法务-张敏");
        String approvalId = (String) ((Map<?, ?>) submitted.get("approval")).get("approvalId");

        f.engine.reject(approvalId, "法务总监", "自动续约条款仍需评估");
        Contract after = f.engine.require(c.getId());
        assertEquals(ContractState.RISK_REVIEW, after.getState());
        assertNull(after.getPendingApprovalId());
    }

    @Test
    @DisplayName("审批队列持久化：重启后待审批单仍可处理，不会卡死")
    void approvalQueueSurvivesRestart() {
        Contract c = f.newFilledChecked();
        fixAllHighRisks(c);
        Map<String, Object> submitted = f.engine.submitForSign(c.getId(), "法务-张敏");
        String approvalId = (String) ((Map<?, ?>) submitted.get("approval")).get("approvalId");

        com.myzhgjb.contractdraft.approval.ApprovalGate restarted =
                new com.myzhgjb.contractdraft.approval.ApprovalGate(30, f.dataDir);
        restarted.load();

        assertEquals(1, restarted.listPending().size());
        PendingApproval a = restarted.listPending().get(0);
        assertEquals(approvalId, a.getApprovalId());
        assertEquals(c.getId(), a.getSubjectId());
        assertEquals("MEDIUM", a.getRiskLevel());
    }

    @Test
    @DisplayName("检查点半行损坏被跳过，最新完好记录仍可读取")
    void corruptedCheckpointLineSkipped() throws Exception {
        Contract c = f.engine.createContract("采购合同", "云端智造");
        f.engine.fillVariables(c.getId(), Fixture.fullVars());
        int before = f.checkpoints(c.getId()).size();

        Path file = f.store.getBaseDir().resolve("RUN-" + c.getId() + ".jsonl");
        Files.writeString(file, "{\"runId\":\"RUN-" + c.getId() + "\",\"seq\":99",
                StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        assertEquals(before, f.checkpoints(c.getId()).size());
        assertTrue(f.store.loadLatest("RUN-" + c.getId()).isPresent());
        assertEquals(0, f.store.firstGap("RUN-" + c.getId()));
    }

    @Test
    @DisplayName("进程重启后从检查点重建上下文，条款正文与风险结论不丢")
    void resumeRebuildsContextFromCheckpoint() {
        Contract c = f.newFilledChecked();
        String bodyBefore = c.clause("4.2").getBody();
        int cpBefore = f.checkpoints(c.getId()).size();

        f.engine.simulateRestart(c.getId());
        assertThrows(IllegalArgumentException.class, () -> f.engine.require(c.getId()));

        Contract resumed = f.engine.resume(c.getId());
        assertEquals(ContractState.RISK_REVIEW, resumed.getState());
        assertEquals(bodyBefore, resumed.clause("4.2").getBody());
        assertEquals(3, resumed.highRiskCount());
        assertEquals(cpBefore, f.checkpoints(c.getId()).size());
    }

    @Test
    @DisplayName("规则版本升级：上限从 20% 收到 10% 后，15% 违约金条款由合格转高风险")
    void ruleVersionChangeAltersVerdict() {
        Contract c = f.engine.createContract("服务合同", "金石数据");
        Map<String, String> vars = new java.util.HashMap<>(Fixture.fullVars());
        vars.put("penaltyPct", "15");
        f.engine.fillVariables(c.getId(), vars);
        f.engine.checkClauses(c.getId());

        assertTrue(f.engine.require(c.getId()).getFindings().stream()
                .noneMatch(x -> x.code().equals("R-PENALTY")), "15% 未超过旧上限 20%");

        f.rules.publish("v2026.12", 10, 60);
        f.engine.rescanRisk(c.getId());

        Contract after = f.engine.require(c.getId());
        assertEquals("v2026.12", after.getRiskRuleVersion());
        assertTrue(after.getFindings().stream()
                .anyMatch(x -> x.code().equals("R-PENALTY")), "15% 超过新上限 10%");
        // 历史版本仍保留
        assertEquals(2, f.rules.history().size());
        assertThrows(IllegalStateException.class, () -> f.rules.publish("v2026.12", 8, 60));
    }

    @Test
    @DisplayName("看板统计字段完整，且与业务对象一致")
    void dashboardFields() {
        f.newFilledChecked();
        Map<String, Object> d = f.engine.dashboard();
        assertEquals(1L, ((Number) d.get("totalContracts")).longValue());
        assertEquals(10L, ((Number) d.get("totalClauses")).longValue());
        assertEquals(3L, ((Number) d.get("highRiskClauses")).longValue());
        assertEquals(1L, ((Number) d.get("pendingReview")).longValue());
        assertEquals("v2026.11", d.get("ruleVersion"));
        assertNotNull(d.get("events"));
    }

    /** 把三条高风险条款都修掉，便于测试签署链路 */
    private void fixAllHighRisks(Contract c) {
        f.engine.revise(c.getId(), "4.1",
                "任何一方违约，应向守约方支付合同总额 5% 的违约金，赔偿限于直接损失。",
                "违约金下调", "法务");
        f.engine.revise(c.getId(), "4.2",
                "乙方赔偿责任上限为合同总额的 100%，不承担间接损失。",
                "责任封顶", "法务");
        f.engine.revise(c.getId(), "5.1",
                "双方协商一致可以解除合同；单方解除须提前 30 日书面通知对方。",
                "解除须提前通知", "法务");
        assertEquals(0, f.engine.require(c.getId()).highRiskCount());
    }

    private static String sha(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(s.hashCode());
        }
    }
}
