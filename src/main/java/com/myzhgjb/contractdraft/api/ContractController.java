package com.myzhgjb.contractdraft.api;

import com.myzhgjb.contractdraft.approval.ApprovalGate;
import com.myzhgjb.contractdraft.engine.ContractEngine;
import com.myzhgjb.contractdraft.rules.VersionedRiskRules;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 合同起草工作台接口。
 *
 * <p>读接口给前端初始化，写接口全部走明确的业务方法：不接受"传一段文本直接改库"，
 * 也不接受跳过状态机的一步到位。</p>
 */
@RestController
@RequestMapping("/api")
public class ContractController {

    private final ContractEngine engine;
    private final ApprovalGate approvalGate;
    private final VersionedRiskRules riskRules;

    public ContractController(ContractEngine engine, ApprovalGate approvalGate,
                              VersionedRiskRules riskRules) {
        this.engine = engine;
        this.approvalGate = approvalGate;
        this.riskRules = riskRules;
    }

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard() {
        return engine.dashboard();
    }

    @GetMapping("/contracts")
    public List<Map<String, Object>> contracts() {
        return engine.listViews();
    }

    @GetMapping("/contracts/{id}")
    public Map<String, Object> contract(@PathVariable String id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("contract", engine.require(id).toView());
        m.put("checkpoints", engine.checkpointsOf(id));
        m.put("versions", engine.listVersions(id));
        return m;
    }

    public record CreateRequest(String type, String counterparty) {
    }

    @PostMapping("/contracts")
    public Map<String, Object> create(@RequestBody CreateRequest req) {
        return Map.of("contract", engine.createContract(
                req == null ? null : req.type(),
                req == null ? null : req.counterparty()).toView());
    }

    @PostMapping("/contracts/{id}/fill")
    public Map<String, Object> fill(@PathVariable String id,
                                    @RequestBody Map<String, String> vars) {
        return engine.fillVariables(id, vars);
    }

    @PostMapping("/contracts/{id}/check")
    public Map<String, Object> check(@PathVariable String id) {
        return engine.checkClauses(id);
    }

    @PostMapping("/contracts/{id}/rescan")
    public Map<String, Object> rescan(@PathVariable String id) {
        return Map.of("contract", engine.rescanRisk(id));
    }

    public record ReviseRequest(String clauseCode, String body, String summary, String operator) {
    }

    @PostMapping("/contracts/{id}/revise")
    public Map<String, Object> revise(@PathVariable String id, @RequestBody ReviseRequest req) {
        return engine.revise(id, req.clauseCode(), req.body(), req.summary(),
                req.operator() == null ? "法务" : req.operator());
    }

    @GetMapping("/contracts/{id}/versions")
    public List<Map<String, Object>> versions(@PathVariable String id) {
        return engine.listVersions(id);
    }

    @GetMapping("/contracts/{id}/diff")
    public Map<String, Object> diff(@PathVariable String id,
                                    @RequestParam(defaultValue = "1") int from,
                                    @RequestParam(defaultValue = "2") int to) {
        return engine.diff(id, from, to);
    }

    @PostMapping("/contracts/{id}/submit")
    public Map<String, Object> submit(@PathVariable String id,
                                      @RequestParam(defaultValue = "法务-张敏") String operator) {
        return engine.submitForSign(id, operator);
    }

    @PostMapping("/contracts/{id}/archive")
    public Map<String, Object> archive(@PathVariable String id) {
        return Map.of("contract", engine.archive(id).toView());
    }

    /** 模拟进程重启：丢弃内存上下文，之后 resume 从磁盘检查点重建 */
    @PostMapping("/contracts/{id}/restart")
    public Map<String, Object> restart(@PathVariable String id) {
        return engine.simulateRestart(id);
    }

    @PostMapping("/contracts/{id}/resume")
    public Map<String, Object> resume(@PathVariable String id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("contract", engine.resume(id).toView());
        m.put("checkpoints", engine.checkpointsOf(id));
        return m;
    }

    @GetMapping("/approvals")
    public List<Map<String, Object>> approvals() {
        return approvalGate.viewPending();
    }

    public record DecisionRequest(String operator, String comment) {
    }

    @PostMapping("/approvals/{id}/approve")
    public Map<String, Object> approve(@PathVariable String id,
                                       @RequestBody(required = false) DecisionRequest req) {
        return engine.approve(id, req == null || req.operator() == null ? "法务总监" : req.operator(),
                req == null ? null : req.comment());
    }

    @PostMapping("/approvals/{id}/reject")
    public Map<String, Object> reject(@PathVariable String id,
                                      @RequestBody(required = false) DecisionRequest req) {
        return engine.reject(id, req == null || req.operator() == null ? "法务总监" : req.operator(),
                req == null || req.comment() == null ? "条款风险需重新评估" : req.comment());
    }

    @GetMapping("/rules")
    public Map<String, Object> rules() {
        return engine.rulesView();
    }

    @PostMapping("/rules/publish")
    public Map<String, Object> publish(@RequestParam String version,
                                       @RequestParam(defaultValue = "15") int penaltyCapPct,
                                       @RequestParam(defaultValue = "60") int paymentDaysCap) {
        return riskRules.publish(version, penaltyCapPct, paymentDaysCap).toView();
    }

    @GetMapping("/templates")
    public Map<String, Object> templates() {
        return engine.templates();
    }

    @PostMapping("/demo")
    public Map<String, Object> demo() {
        return engine.seedDemo();
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        engine.resetAll();
        return Map.of("ok", true, "message", "演示数据已重置");
    }

    @ExceptionHandler
    public ResponseEntity<Map<String, Object>> handle(Exception e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getClass().getSimpleName());
        body.put("message", e.getMessage());
        return ResponseEntity.badRequest().body(body);
    }
}
