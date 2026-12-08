package com.myzhgjb.contractdraft.rules;

import com.myzhgjb.contractdraft.domain.Clause;
import com.myzhgjb.contractdraft.domain.Contract;
import com.myzhgjb.contractdraft.domain.RiskFinding;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 版本化风险条款规则库。
 *
 * <p>风控规则会被法务调整（比如违约金上限从 20% 降到 15%），如果流程跑到一半
 * 规则变了，同一份合同前后两次判定结论不一致就无法解释。所以：</p>
 * <ul>
 *   <li>每次扫描把当时的规则版本写进合同上下文（随检查点持久化）；</li>
 *   <li>发布新版本只影响之后创建的合同扫描，不追溯改写历史结论；</li>
 *   <li>规则里既有纯关键词命中，也有数值阈值判定（违约金比例、付款账期）。</li>
 * </ul>
 */
@Component
public class VersionedRiskRules {

    public enum Kind { KEYWORD, PENALTY_THRESHOLD, PAYMENT_THRESHOLD }

    public record Rule(String code, String name, String severity, String pattern,
                       String suggestion, Kind kind) {
    }

    public record RuleSet(String version, int penaltyCapPct, int paymentDaysCap, String publishedAt) {
        public Map<String, Object> toView() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("version", version);
            m.put("penaltyCapPct", penaltyCapPct);
            m.put("paymentDaysCap", paymentDaysCap);
            m.put("publishedAt", publishedAt);
            return m;
        }
    }

    public record ScanResult(String ruleVersion, List<RiskFinding> findings, int penaltyCapPct) {
    }

    /** 违约金条款里的百分比提取（条款正文里比例通常写在"违约金"之前，如"总额 30% 的违约金"） */
    private static final Pattern PENALTY_PCT =
            Pattern.compile("[^。；]{0,20}?\\d{1,3}\\s*%[^。；]{0,20}");

    private static final Pattern PCT_NUMBER = Pattern.compile("(\\d{1,3})\\s*%");

    /** 付款账期提取 */
    private static final Pattern PAY_DAYS =
            Pattern.compile("(?:验收|收货|到货|交付)[^。]{0,12}?(\\d{1,3})\\s*日内(?:支付|付清|付款)");

    private static final List<Rule> RULES = List.of(
            new Rule("R-UNLIMITED", "无限责任条款", "HIGH",
                    "无限责任|不设(责任)?上限|全部损失得到弥补|赔偿一切损失",
                    "将责任上限限定为合同总额（或已收/已付金额），并明确排除间接损失、可得利益损失",
                    Kind.KEYWORD),
            new Rule("R-UNILATERAL", "单方解除权", "HIGH",
                    "有权单方解除|单方面解除|无需(提前)?通知.{0,8}解除|随时解除",
                    "改为双方协商解除；单方解除须提前 30 日书面通知，并约定解除补偿",
                    Kind.KEYWORD),
            new Rule("R-AUTO-RENEW", "自动续约/顺延", "MEDIUM",
                    "自动续约|自动顺延|自动续租|期满自动延长",
                    "改为到期前 60 日双方书面确认后续约，未确认则合同自然终止",
                    Kind.KEYWORD),
            new Rule("R-JURISDICTION", "管辖地不利", "MEDIUM",
                    "${jurisdiction}|(?:提交|由).{0,12}(?:乙方|对方|出租方|供方)所在地",
                    "争议解决地改为合同履行地或我方所在地法院/仲裁机构；若保留对方所在地，须评估异地诉讼成本",
                    Kind.KEYWORD),
            new Rule("R-PENALTY", "违约金比例畸高", "HIGH",
                    "违约金",
                    "将违约金比例降至规则上限以内，并把赔偿范围限定为直接损失",
                    Kind.PENALTY_THRESHOLD),
            new Rule("R-PAYMENT", "付款账期过长", "MEDIUM",
                    "验收后",
                    "缩短付款账期或增加分期付款节点，降低我方资金占用与坏账风险",
                    Kind.PAYMENT_THRESHOLD)
    );

    private final List<RuleSet> history = new CopyOnWriteArrayList<>();
    private volatile RuleSet active;

    public VersionedRiskRules() {
        RuleSet seed = new RuleSet("v2026.11", 20, 60, Instant.now().toString());
        this.active = seed;
        this.history.add(seed);
    }

    public RuleSet active() {
        return active;
    }

    public String activeVersion() {
        return active.version();
    }

    public List<RuleSet> history() {
        return List.copyOf(history);
    }

    public List<Rule> rules() {
        return RULES;
    }

    /**
     * 扫描一份合同。使用调用时刻生效的规则版本，并把版本号带进结果。
     */
    public ScanResult scan(Contract contract) {
        RuleSet set = active;
        List<RiskFinding> findings = new ArrayList<>();
        for (Clause clause : contract.getClauses()) {
            String body = clause.getBody() == null ? "" : clause.getBody();
            for (Rule rule : RULES) {
                RiskFinding f = switch (rule.kind()) {
                    case KEYWORD -> matchKeyword(rule, clause, body, set);
                    case PENALTY_THRESHOLD -> matchPenalty(rule, clause, body, set);
                    case PAYMENT_THRESHOLD -> matchPayment(rule, clause, body, set);
                };
                if (f != null) {
                    findings.add(f);
                }
            }
        }
        findings.sort(Comparator.comparingInt((RiskFinding f) -> severityRank(f.severity()))
                .thenComparing(RiskFinding::clauseCode));
        return new ScanResult(set.version(), findings, set.penaltyCapPct());
    }

    private RiskFinding matchKeyword(Rule rule, Clause clause, String body, RuleSet set) {
        // 管辖地规则里带了 ${jurisdiction} 占位，替换成 "提交/由...所在地" 的等价匹配
        if ("R-JURISDICTION".equals(rule.code())) {
            Matcher m = Pattern.compile("(?:提交|由)[^。]{0,14}(?:仲裁|法院|管辖)")
                    .matcher(body);
            if (!m.find()) {
                return null;
            }
            String evidence = m.group(0);
            boolean lower = body.contains("乙方所在地") || body.contains("对方所在地")
                    || body.contains("出租方所在地") || body.contains("供方所在地");
            if (!lower) {
                return null;
            }
            return finding(rule, clause, evidence, set);
        }
        Matcher m = Pattern.compile(rule.pattern()).matcher(body);
        if (!m.find()) {
            return null;
        }
        return finding(rule, clause, m.group(0), set);
    }

    private RiskFinding matchPenalty(Rule rule, Clause clause, String body, RuleSet set) {
        // 只对"违约金"条款做比例判定，避免把其他条款里的百分比误读成违约金
        if (!body.contains("违约金")) {
            return null;
        }
        Matcher m = PENALTY_PCT.matcher(body);
        if (!m.find()) {
            return null;
        }
        String evidence = m.group(0);
        Matcher num = PCT_NUMBER.matcher(evidence);
        if (!num.find()) {
            return null;
        }
        int pct = Integer.parseInt(num.group(1));
        if (pct <= set.penaltyCapPct()) {
            return null;
        }
        String suggestion = "违约金 " + pct + "% 超过规则上限 " + set.penaltyCapPct()
                + "%，建议降至 " + set.penaltyCapPct() + "% 以内，并限定赔偿范围为直接损失";
        return new RiskFinding(rule.code(), rule.name(), rule.severity(), clause.getCode(),
                clause.getTitle(), truncate(evidence), suggestion, set.version());
    }

    private RiskFinding matchPayment(Rule rule, Clause clause, String body, RuleSet set) {
        Matcher m = PAY_DAYS.matcher(body);
        if (!m.find()) {
            return null;
        }
        int days = Integer.parseInt(m.group(1));
        if (days <= set.paymentDaysCap()) {
            return null;
        }
        String suggestion = "付款账期 " + days + " 天超过规则上限 " + set.paymentDaysCap()
                + " 天，建议分期支付或缩短账期";
        return new RiskFinding(rule.code(), rule.name(), "MEDIUM", clause.getCode(),
                clause.getTitle(), truncate(m.group(0)), suggestion, set.version());
    }

    private RiskFinding finding(Rule rule, Clause clause, String evidence, RuleSet set) {
        return new RiskFinding(rule.code(), rule.name(), rule.severity(), clause.getCode(),
                clause.getTitle(), truncate(evidence), rule.suggestion(), set.version());
    }

    private static String truncate(String s) {
        String t = s == null ? "" : s.replaceAll("\\s+", " ").trim();
        return t.length() > 46 ? t.substring(0, 46) + "…" : t;
    }

    private static int severityRank(String severity) {
        return switch (severity) {
            case "HIGH" -> 0;
            case "MEDIUM" -> 1;
            default -> 2;
        };
    }

    /**
     * 发布新版本规则。只允许版本号递增式新增，不允许覆盖历史版本。
     */
    public synchronized RuleSet publish(String version, int penaltyCapPct, int paymentDaysCap) {
        if (version == null || version.isBlank()) {
            throw new IllegalArgumentException("规则版本号不能为空");
        }
        if (history.stream().anyMatch(v -> v.version().equals(version))) {
            throw new IllegalStateException("规则版本已存在，不能覆盖历史版本: " + version);
        }
        if (penaltyCapPct <= 0 || penaltyCapPct > 100) {
            throw new IllegalArgumentException("违约金上限必须在 1-100 之间");
        }
        RuleSet next = new RuleSet(version, penaltyCapPct, paymentDaysCap, Instant.now().toString());
        history.add(next);
        this.active = next;
        return next;
    }
}
