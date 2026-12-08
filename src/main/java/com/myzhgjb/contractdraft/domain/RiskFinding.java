package com.myzhgjb.contractdraft.domain;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一条风险发现。
 *
 * @param code       规则编码
 * @param name       风险名称
 * @param severity   HIGH / MEDIUM / LOW
 * @param clauseCode 命中的条款编号
 * @param clauseTitle 条款标题
 * @param evidence   命中的原文片段（可回查）
 * @param suggestion 修改建议
 * @param ruleVersion 判定时生效的规则版本（保证可解释）
 */
public record RiskFinding(String code, String name, String severity, String clauseCode,
                          String clauseTitle, String evidence, String suggestion,
                          String ruleVersion) {

    public boolean isHigh() {
        return "HIGH".equals(severity);
    }

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("name", name);
        m.put("severity", severity);
        m.put("clauseCode", clauseCode);
        m.put("clauseTitle", clauseTitle);
        m.put("evidence", evidence);
        m.put("suggestion", suggestion);
        m.put("ruleVersion", ruleVersion);
        return m;
    }
}
