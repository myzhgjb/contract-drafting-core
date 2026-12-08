package com.myzhgjb.contractdraft.rules;

import com.myzhgjb.contractdraft.domain.Clause;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 条款模板库（按合同类型）。
 *
 * <p>模板驱动的好处是：结构、章节、必备条款由法务沉淀，业务只填变量；
 * 模板里保留 <code>${var}</code> 占位符，没填全就不允许进入校验下一步。</p>
 */
public final class ContractTemplates {

    /** 所有合同类型共用的变量说明，前端据此渲染表单 */
    public static final Map<String, String> VAR_LABELS = new LinkedHashMap<>();

    static {
        VAR_LABELS.put("partyA", "甲方（我方）");
        VAR_LABELS.put("partyB", "乙方（对方）");
        VAR_LABELS.put("amount", "合同金额（元）");
        VAR_LABELS.put("payDays", "付款天数");
        VAR_LABELS.put("deliveryDays", "交付天数");
        VAR_LABELS.put("penaltyPct", "违约金比例（%）");
        VAR_LABELS.put("jurisdiction", "管辖地");
        VAR_LABELS.put("contractTerm", "合同期限（月）");
    }

    private record Tpl(String code, String chapter, String title, String text) {
    }

    private static final Map<String, List<Tpl>> LIBRARY = new LinkedHashMap<>();

    static {
        LIBRARY.put("采购合同", List.of(
                new Tpl("1.1", "第一章 合同主体", "合同主体",
                        "甲方：${partyA}；乙方：${partyB}。双方依据《中华人民共和国民法典》就货物采购事项达成如下协议。"),
                new Tpl("2.1", "第二章 标的与价款", "标的与价款",
                        "乙方向甲方供应约定货物，合同总金额为人民币 ${amount} 元（含税），单价以附件报价单为准。"),
                new Tpl("2.2", "第二章 标的与价款", "交付",
                        "乙方应于合同生效后 ${deliveryDays} 日内完成交付，交付地点为甲方指定仓库，运输费用由乙方承担。"),
                new Tpl("3.1", "第三章 付款", "付款安排",
                        "甲方在验收合格后 ${payDays} 日内支付货款；逾期付款按日万分之五计息。"),
                new Tpl("4.1", "第四章 违约责任", "违约金",
                        "任何一方违约，应向守约方支付合同总额 ${penaltyPct}% 的违约金；违约金不足以弥补损失的，应赔偿全部损失。"),
                new Tpl("4.2", "第四章 违约责任", "责任限制",
                        "因乙方原因造成的损失，乙方承担无限责任，直至甲方全部损失得到弥补。"),
                new Tpl("5.1", "第五章 合同解除", "解除条件",
                        "甲方有权单方解除本合同，无需提前通知乙方，且不承担任何赔偿责任。"),
                new Tpl("6.1", "第六章 争议解决", "争议解决",
                        "因本合同产生的争议，提交${jurisdiction}仲裁委员会仲裁，仲裁裁决为终局裁决。"),
                new Tpl("7.1", "第七章 期限与续约", "合同期限",
                        "本合同有效期为 ${contractTerm} 个月，自双方签字盖章之日起生效。期满自动续约一年，除非一方提前终止。"),
                new Tpl("8.1", "第八章 保密", "保密义务",
                        "双方对合作中知悉的商业秘密负有保密义务，保密期限为合同终止后三年。")
        ));

        LIBRARY.put("服务合同", List.of(
                new Tpl("1.1", "第一章 合同主体", "合同主体",
                        "甲方：${partyA}；乙方：${partyB}。双方就技术服务事项达成如下协议。"),
                new Tpl("2.1", "第二章 服务内容", "服务范围",
                        "乙方按甲方要求提供约定范围内的技术服务，服务费总额为人民币 ${amount} 元（含税）。"),
                new Tpl("2.2", "第二章 服务内容", "服务期限",
                        "服务期限为 ${contractTerm} 个月，自合同生效之日起计算，交付节点为生效后 ${deliveryDays} 日。"),
                new Tpl("3.1", "第三章 付款", "付款安排",
                        "甲方于验收后 ${payDays} 日内支付服务费，乙方应提前开具增值税专用发票。"),
                new Tpl("4.1", "第四章 违约责任", "违约金",
                        "任何一方违约，应向守约方支付合同总额 ${penaltyPct}% 的违约金；违约金不足以弥补损失的，应赔偿全部损失。"),
                new Tpl("4.2", "第四章 违约责任", "责任限制",
                        "乙方就本合同项下全部义务承担无限责任，甲方可要求其赔偿一切损失。"),
                new Tpl("5.1", "第五章 合同解除", "解除条件",
                        "乙方有权单方解除本合同，无需提前通知甲方。"),
                new Tpl("6.1", "第六章 争议解决", "争议解决",
                        "因本合同产生的争议，由${jurisdiction}有管辖权的人民法院管辖。"),
                new Tpl("7.1", "第七章 期限与续约", "续约",
                        "合同期满后自动顺延一年，除非任一方在期满前书面提出终止。"),
                new Tpl("8.1", "第八章 知识产权与保密", "知识产权",
                        "乙方交付成果的知识产权归甲方所有，双方对履约信息承担保密义务。")
        ));

        LIBRARY.put("销售合同", List.of(
                new Tpl("1.1", "第一章 合同主体", "合同主体",
                        "供方：${partyA}；需方：${partyB}。双方就产品销售事项达成如下协议。"),
                new Tpl("2.1", "第二章 标的与价款", "标的与价款",
                        "本合同项下产品总金额为人民币 ${amount} 元（含税），价格有效期 ${contractTerm} 个月。"),
                new Tpl("2.2", "第二章 标的与价款", "交付与验收",
                        "供方于合同生效后 ${deliveryDays} 日内发货，需方应在到货后 7 日内完成验收。"),
                new Tpl("3.1", "第三章 付款", "付款安排",
                        "需方应在收货后 ${payDays} 日内付清全款，逾期按日万分之五计息。"),
                new Tpl("4.1", "第四章 违约责任", "违约金",
                        "需方逾期付款的，应按合同总额 ${penaltyPct}% 支付违约金，并赔偿供方全部损失。"),
                new Tpl("5.1", "第五章 合同解除", "解除条件",
                        "供方有权单方解除合同，无需提前通知需方，且不承担赔偿责任。"),
                new Tpl("6.1", "第六章 争议解决", "争议解决",
                        "争议提交${jurisdiction}仲裁委员会仲裁。"),
                new Tpl("7.1", "第七章 期限", "合同期限",
                        "合同有效期 ${contractTerm} 个月，期满自动续约一年。"),
                new Tpl("8.1", "第八章 质量保证", "质量保证",
                        "供方保证产品符合国家标准，质保期为交付后 12 个月。")
        ));

        LIBRARY.put("租赁合同", List.of(
                new Tpl("1.1", "第一章 合同主体", "合同主体",
                        "出租方：${partyA}；承租方：${partyB}。双方就房屋租赁事项达成如下协议。"),
                new Tpl("2.1", "第二章 租赁标的", "租赁标的",
                        "出租方将约定房屋出租给承租方使用，月租金合计人民币 ${amount} 元（含税）。"),
                new Tpl("2.2", "第二章 租赁标的", "租赁期限",
                        "租赁期限为 ${contractTerm} 个月，自交付之日起计算，交付时间为签约后 ${deliveryDays} 日。"),
                new Tpl("3.1", "第三章 租金支付", "租金支付",
                        "承租方应于每月 ${payDays} 日前支付当月租金，逾期按日万分之五计收滞纳金。"),
                new Tpl("4.1", "第四章 违约责任", "违约金",
                        "承租方提前退租的，应支付相当于 ${penaltyPct}% 合同总额的违约金，并赔偿出租方全部损失。"),
                new Tpl("4.2", "第四章 违约责任", "责任限制",
                        "出租方对承租方在租赁期间遭受的一切损失承担无限责任。"),
                new Tpl("5.1", "第五章 合同解除", "解除条件",
                        "出租方有权单方解除合同，无需提前通知承租方。"),
                new Tpl("6.1", "第六章 争议解决", "争议解决",
                        "争议由${jurisdiction}仲裁委员会仲裁解决。"),
                new Tpl("7.1", "第七章 续租", "续租",
                        "租赁期满自动续租一年，租金按市场价上浮 5%。"),
                new Tpl("8.1", "第八章 房屋维护", "维护责任",
                        "房屋主体结构维修由出租方负责，日常维护由承租方负责。")
        ));
    }

    private ContractTemplates() {
    }

    public static List<String> types() {
        return new ArrayList<>(LIBRARY.keySet());
    }

    public static boolean exists(String type) {
        return LIBRARY.containsKey(type);
    }

    public static List<Clause> build(String type) {
        List<Tpl> tpls = LIBRARY.getOrDefault(type, LIBRARY.get("采购合同"));
        List<Clause> clauses = new ArrayList<>();
        for (Tpl t : tpls) {
            clauses.add(new Clause(t.code(), t.chapter(), t.title(), t.text()));
        }
        return clauses;
    }

    public static Map<String, Object> describe() {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map.Entry<String, List<Tpl>> e : LIBRARY.entrySet()) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("type", e.getKey());
            v.put("clauseCount", e.getValue().size());
            v.put("chapters", e.getValue().stream().map(Tpl::chapter).distinct().count());
            list.add(v);
        }
        m.put("types", list);
        m.put("varLabels", VAR_LABELS);
        return m;
    }
}
