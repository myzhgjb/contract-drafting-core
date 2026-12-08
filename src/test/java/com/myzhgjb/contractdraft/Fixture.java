package com.myzhgjb.contractdraft;

import com.myzhgjb.contractdraft.approval.ApprovalGate;
import com.myzhgjb.contractdraft.audit.AuditService;
import com.myzhgjb.contractdraft.checkpoint.Checkpoint;
import com.myzhgjb.contractdraft.checkpoint.CheckpointStore;
import com.myzhgjb.contractdraft.domain.Contract;
import com.myzhgjb.contractdraft.engine.ContractEngine;
import com.myzhgjb.contractdraft.idempotency.IdempotencyService;
import com.myzhgjb.contractdraft.rules.VersionedRiskRules;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 测试夹具：手工装配全部组件，不启动 Spring 容器，保证测试秒级完成。
 */
public class Fixture {

    public final String dataDir;
    public final CheckpointStore store;
    public final IdempotencyService idem;
    public final ApprovalGate gate;
    public final VersionedRiskRules rules;
    public final AuditService audit;
    public final ContractEngine engine;

    public Fixture() {
        this.dataDir = "target/test-data/" + UUID.randomUUID();
        this.store = new CheckpointStore(dataDir);
        this.idem = new IdempotencyService(dataDir);
        this.gate = new ApprovalGate(30, dataDir);
        this.rules = new VersionedRiskRules();
        this.audit = new AuditService(dataDir);
        this.engine = new ContractEngine(store, idem, gate, rules, audit);
    }

    /** 默认变量：采购合同全套，付款 90 天、违约金 30% —— 故意留出风险 */
    public static Map<String, String> fullVars() {
        return Map.of(
                "partyA", "明泽工业集团",
                "partyB", "云端智造科技（上海）有限公司",
                "amount", "1,280,000",
                "payDays", "90",
                "deliveryDays", "30",
                "penaltyPct", "30",
                "jurisdiction", "乙方所在地",
                "contractTerm", "12");
    }

    public Contract newFilledChecked(String type) {
        Contract c = engine.createContract(type == null ? "采购合同" : type,
                "云端智造科技（上海）有限公司");
        engine.fillVariables(c.getId(), fullVars());
        engine.checkClauses(c.getId());
        return engine.require(c.getId());
    }

    public Contract newFilledChecked() {
        return newFilledChecked("采购合同");
    }

    public List<Checkpoint> checkpoints(String id) {
        return store.loadAll("RUN-" + id);
    }

    public void cleanup() {
        try {
            Path p = Path.of(dataDir);
            if (Files.exists(p)) {
                try (var walk = Files.walk(p)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(x -> {
                        try {
                            Files.deleteIfExists(x);
                        } catch (Exception ignore) {
                        }
                    });
                }
            }
        } catch (Exception ignore) {
        }
    }
}
