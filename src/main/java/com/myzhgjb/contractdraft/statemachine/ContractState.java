package com.myzhgjb.contractdraft.statemachine;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 合同起草状态机。
 *
 * <p>合同起草是典型的多阶段长任务：模板生成 → 变量填充 → 条款校验 → 风险复核
 * → 待签署 → 已签署 → 归档。任何"跳步"（例如刚生成模板就直接提交签署）
 * 都必须被拒绝，否则风控形同虚设。</p>
 */
public enum ContractState {

    /** 由模板生成的草稿 */
    DRAFT,
    /** 变量已填充，等待条款完整性校验 */
    CLAUSE_CHECK,
    /** 条款校验通过，等待风险复核（自动扫描 + 人工确认） */
    RISK_REVIEW,
    /** 已提交签署，等待人工审批放行 */
    PENDING_SIGN,
    /** 已签署 */
    SIGNED,
    /** 已归档（终态） */
    ARCHIVED;

    private static final Map<ContractState, Set<ContractState>> ALLOWED =
            new EnumMap<>(ContractState.class);

    static {
        ALLOWED.put(DRAFT, EnumSet.of(CLAUSE_CHECK));
        // 校验不通过可以退回草稿补齐变量，不允许直接进风险复核
        ALLOWED.put(CLAUSE_CHECK, EnumSet.of(RISK_REVIEW, DRAFT));
        // 风险未清时只能回草稿改条款，或（风险已清）提交签署
        ALLOWED.put(RISK_REVIEW, EnumSet.of(PENDING_SIGN, DRAFT));
        // 审批驳回回到风险复核，不需要重新走条款校验
        ALLOWED.put(PENDING_SIGN, EnumSet.of(SIGNED, RISK_REVIEW, DRAFT));
        ALLOWED.put(SIGNED, EnumSet.of(ARCHIVED));
        ALLOWED.put(ARCHIVED, EnumSet.noneOf(ContractState.class));
    }

    public boolean canTransitionTo(ContractState next) {
        return ALLOWED.getOrDefault(this, Set.of()).contains(next);
    }

    public Set<ContractState> allowedNext() {
        return ALLOWED.getOrDefault(this, Set.of());
    }

    public boolean isTerminal() {
        return this == ARCHIVED;
    }

    /** 校验并返回下一个状态；非法流转直接抛异常。 */
    public ContractState requireTransitionTo(ContractState next) {
        if (!canTransitionTo(next)) {
            throw new IllegalStateException(
                    "非法状态流转: " + this + " -> " + next + "，允许的下一个状态: " + allowedNext());
        }
        return next;
    }

    public String label() {
        return switch (this) {
            case DRAFT -> "草稿";
            case CLAUSE_CHECK -> "条款校验";
            case RISK_REVIEW -> "风险复核";
            case PENDING_SIGN -> "待签署";
            case SIGNED -> "已签署";
            case ARCHIVED -> "已归档";
        };
    }
}
