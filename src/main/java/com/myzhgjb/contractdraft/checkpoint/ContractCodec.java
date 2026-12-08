package com.myzhgjb.contractdraft.checkpoint;

import com.myzhgjb.contractdraft.domain.Clause;
import com.myzhgjb.contractdraft.domain.Contract;
import com.myzhgjb.contractdraft.domain.ContractVersion;
import com.myzhgjb.contractdraft.domain.RiskFinding;
import com.myzhgjb.contractdraft.statemachine.ContractState;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 检查点快照 ↔ 聚合根 的编解码。
 *
 * <p>恢复必须把条款正文、风险结论、版本历史全部还原，否则续跑时会把
 * "已经改过的条款"退回模板原文，等于把风控结论作废。</p>
 */
public final class ContractCodec {

    private ContractCodec() {
    }

    @SuppressWarnings("unchecked")
    public static Contract decode(Map<String, Object> v) {
        Contract c = new Contract(
                (String) v.get("id"),
                (String) v.get("type"),
                (String) v.get("counterparty"));

        String state = (String) v.get("state");
        if (state != null) {
            c.restoreState(ContractState.valueOf(state));
        }
        c.setRunId((String) v.get("runId"));
        c.setLastCompletedStep((String) v.get("lastCompletedStep"));
        c.setPendingApprovalId((String) v.get("pendingApprovalId"));
        c.setRiskRuleVersion((String) v.get("riskRuleVersion"));

        Object vars = v.get("vars");
        if (vars instanceof Map<?, ?> map) {
            Map<String, String> incoming = new LinkedHashMap<>();
            map.forEach((k, val) -> incoming.put(String.valueOf(k), val == null ? null : String.valueOf(val)));
            c.putVars(incoming);
        }

        List<Map<String, Object>> clauses = (List<Map<String, Object>>) v.get("clauses");
        if (clauses != null) {
            for (Map<String, Object> cv : clauses) {
                Clause clause = new Clause(
                        (String) cv.get("code"),
                        (String) cv.get("chapter"),
                        (String) cv.get("title"),
                        (String) cv.get("template"));
                clause.restore((String) cv.get("body"));
                c.addClause(clause);
            }
        }

        List<Map<String, Object>> findings = (List<Map<String, Object>>) v.get("findings");
        if (findings != null) {
            for (Map<String, Object> fv : findings) {
                c.getFindings().add(new RiskFinding(
                        (String) fv.get("code"),
                        (String) fv.get("name"),
                        (String) fv.get("severity"),
                        (String) fv.get("clauseCode"),
                        (String) fv.get("clauseTitle"),
                        (String) fv.get("evidence"),
                        (String) fv.get("suggestion"),
                        (String) fv.get("ruleVersion")));
            }
        }

        List<Map<String, Object>> versions = (List<Map<String, Object>>) v.get("versions");
        if (versions != null) {
            for (Map<String, Object> vv : versions) {
                Map<String, String> bodies = new LinkedHashMap<>();
                Object raw = vv.get("clauseBodies");
                if (raw instanceof Map<?, ?> bodyMap) {
                    bodyMap.forEach((k, val) -> bodies.put(String.valueOf(k),
                            val == null ? null : String.valueOf(val)));
                }
                c.restoreVersion(new ContractVersion(
                        ((Number) vv.get("version")).intValue(),
                        (String) vv.get("summary"),
                        (String) vv.get("operator"),
                        vv.get("highRisk") == null ? 0 : ((Number) vv.get("highRisk")).intValue(),
                        bodies,
                        (String) vv.get("createdAt")));
            }
        }
        return c;
    }
}
