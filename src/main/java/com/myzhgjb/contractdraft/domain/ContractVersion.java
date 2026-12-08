package com.myzhgjb.contractdraft.domain;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一个合同版本快照。每次条款修改都会生成一个版本，版本之间可对比。
 *
 * @param version   版本号（从 1 开始）
 * @param summary   本次修改摘要
 * @param operator  修改人
 * @param highRisk  该版本的高风险条款数
 * @param clauseBodies 条款编号 → 正文快照
 * @param createdAt 生成时间
 */
public record ContractVersion(int version, String summary, String operator, int highRisk,
                              Map<String, String> clauseBodies, String createdAt) {

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("version", version);
        m.put("summary", summary);
        m.put("operator", operator);
        m.put("highRisk", highRisk);
        m.put("clauseCount", clauseBodies == null ? 0 : clauseBodies.size());
        // 快照一并输出：一个是给检查点恢复用，另一个是让前端能直接做版本 diff
        m.put("clauseBodies", clauseBodies);
        m.put("createdAt", createdAt);
        return m;
    }
}
