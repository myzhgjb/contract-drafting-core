/* 合同起草与条款校验 · 工作台前端
 * 纯原生 JS，无 CDN、无构建，离线可跑。
 */

const FLOW = [
    { key: 'DRAFT', label: '模板草稿' },
    { key: 'CLAUSE_CHECK', label: '条款校验' },
    { key: 'RISK_REVIEW', label: '风险复核' },
    { key: 'PENDING_SIGN', label: '待签署' },
    { key: 'SIGNED', label: '已签署' },
    { key: 'ARCHIVED', label: '已归档' }
];

const STATE_META = {
    DRAFT: ['gray', '草稿'],
    CLAUSE_CHECK: ['blue', '条款校验'],
    RISK_REVIEW: ['amber', '风险复核'],
    PENDING_SIGN: ['purple', '待签署'],
    SIGNED: ['green', '已签署'],
    ARCHIVED: ['gray', '已归档']
};

const SEV_META = {
    HIGH: ['red', '高风险'],
    MEDIUM: ['amber', '中风险'],
    LOW: ['blue', '低风险']
};

let VAR_LABELS = {
    partyA: '甲方（我方）', partyB: '乙方（对方）', amount: '合同金额（元）',
    payDays: '付款天数', deliveryDays: '交付天数', penaltyPct: '违约金比例（%）',
    jurisdiction: '管辖地', contractTerm: '合同期限（月）'
};

const state = {
    selectedId: null,
    selectedClause: null,
    contracts: [],
    detail: null,
    approvals: [],
    dashboard: null,
    diff: null
};

/* ---------------- 基础工具 ---------------- */

async function api(path, options = {}) {
    const opts = Object.assign({ headers: { 'Content-Type': 'application/json' } }, options);
    const res = await fetch(path, opts);
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch (e) { data = { message: text }; }
    if (!res.ok) throw new Error((data && data.message) || ('请求失败 ' + res.status));
    return data;
}

function toast(msg, isErr = false) {
    const el = document.getElementById('toast');
    el.textContent = msg;
    el.className = 'toast show' + (isErr ? ' err' : '');
    clearTimeout(el._timer);
    el._timer = setTimeout(() => { el.className = 'toast'; }, 3400);
}

function esc(s) {
    if (s === null || s === undefined) return '';
    return String(s).replace(/[&<>"']/g, c => ({
        '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
    })[c]);
}

function badge(text, color) {
    return `<span class="badge ${color}">${esc(text)}</span>`;
}

/* ---------------- 数据加载 ---------------- */

async function reload(preferredId = null) {
    const [dashboard, contracts, approvals, tpl] = await Promise.all([
        api('/api/dashboard'),
        api('/api/contracts'),
        api('/api/approvals'),
        api('/api/templates')
    ]);
    state.dashboard = dashboard;
    state.contracts = contracts;
    state.approvals = approvals;
    if (tpl && tpl.varLabels) VAR_LABELS = tpl.varLabels;

    if (preferredId && contracts.some(c => c.id === preferredId)) {
        state.selectedId = preferredId;
    } else if (!state.selectedId || !contracts.some(c => c.id === state.selectedId)) {
        const risky = contracts.find(c => c.state === 'RISK_REVIEW');
        const pending = contracts.find(c => c.state === 'PENDING_SIGN');
        state.selectedId = (risky || pending || contracts[0] || {}).id || null;
    }
    if (state.selectedId) {
        await loadDetail(state.selectedId);
    } else {
        state.detail = null;
    }
    render();
}

async function loadDetail(id) {
    state.detail = await api('/api/contracts/' + encodeURIComponent(id));
    const c = state.detail.contract;
    if (!state.selectedClause || !c.clauses.some(x => x.code === state.selectedClause)) {
        const risky = c.clauses.find(cl => (cl.missingVars || []).length);
        state.selectedClause = (risky || c.clauses[0] || {}).code || null;
    }
    await loadDiff(c);
}

async function loadDiff(c) {
    state.diff = null;
    if (!c || c.currentVersion < 2) return;
    const to = c.currentVersion;
    const from = Math.max(1, to - 1);
    try {
        state.diff = await api(`/api/contracts/${encodeURIComponent(c.id)}/diff?from=${from}&to=${to}`);
    } catch (e) {
        state.diff = null;
    }
}

async function refreshDiff(from, to) {
    if (!state.selectedId) return;
    try {
        state.diff = await api(`/api/contracts/${encodeURIComponent(state.selectedId)}/diff?from=${from}&to=${to}`);
        render();
    } catch (e) { toast(e.message, true); }
}

/* ---------------- 渲染 ---------------- */

function render() {
    renderKpis();
    renderList();
    renderDetail();
    const d = state.dashboard || {};
    document.getElementById('ruleBadge').textContent = '风险规则 ' + (d.ruleVersion || '--');
    document.getElementById('cpBadge').textContent = '检查点 run ' + (d.checkpointRuns || 0);
    document.getElementById('listCount').textContent = (state.contracts || []).length + ' 份';
}

function renderKpis() {
    const d = state.dashboard || {};
    const items = [
        { label: '合同总数', value: d.totalContracts || 0, foot: '模板生成，条款随类型而定', cls: '' },
        { label: '条款总数', value: d.totalClauses || 0, foot: '每份合同 9-10 条必备条款', cls: '' },
        { label: '高风险条款', value: d.highRiskClauses || 0, foot: '无限责任 / 单方解除 / 违约金畸高', cls: 'danger' },
        { label: '待人工复核', value: d.pendingReview || 0, foot: '高风险未清不得提交签署', cls: 'warn' },
        { label: '已签署', value: d.signed || 0, foot: '累计版本 ' + (d.versionCount || 0) + ' 个留痕', cls: 'ok' }
    ];
    document.getElementById('kpis').innerHTML = items.map(i => `
        <div class="kpi ${i.cls}">
            <div class="label">${esc(i.label)}</div>
            <div class="value">${esc(i.value)}</div>
            <div class="foot">${esc(i.foot)}</div>
        </div>`).join('');
}

function renderList() {
    const box = document.getElementById('contractList');
    if (!state.contracts.length) {
        box.innerHTML = '<div class="empty">还没有合同，点右上角「一键演示」生成 4 份</div>';
        return;
    }
    box.innerHTML = state.contracts.map(c => {
        const meta = STATE_META[c.state] || ['gray', c.state];
        const active = c.id === state.selectedId ? ' active' : '';
        return `<div class="list-item${active}" data-id="${esc(c.id)}">
            <div class="row1">
                <span class="name">${esc(c.counterparty)}</span>
                ${badge(meta[1], meta[0])}
            </div>
            <div class="meta">
                <span>${esc(c.type)}</span>
                <span>${c.clauseCount} 条</span>
                <span>v${c.currentVersion}</span>
                ${c.highRiskCount > 0 ? badge(c.highRiskCount + ' 高危', 'red') : ''}
            </div>
        </div>`;
    }).join('');
    box.querySelectorAll('.list-item').forEach(el => {
        el.addEventListener('click', async () => {
            state.selectedId = el.dataset.id;
            state.selectedClause = null;
            await loadDetail(state.selectedId);
            render();
        });
    });
}

function renderFlow(current) {
    const idx = FLOW.findIndex(f => f.key === current);
    return `<div class="flow">` + FLOW.map((f, i) => {
        let cls = 'flow-step';
        if (idx >= 0 && i < idx) cls += ' done';
        if (i === idx) cls += ' current';
        if (current === 'ARCHIVED' && i === FLOW.length - 1) cls = 'flow-step done current';
        return `<div class="${cls}">
            <div class="dot">${i + 1}</div>
            <div class="lbl">${esc(f.label)}</div>
            <div class="flow-line"></div>
        </div>`;
    }).join('') + `</div>`;
}

function missingVarsOf(c) {
    const set = [];
    (c.clauses || []).forEach(cl => (cl.missingVars || []).forEach(v => {
        if (!set.includes(v)) set.push(v);
    }));
    return set;
}

function renderVarForm(c) {
    const missing = missingVarsOf(c);
    const editable = c.state === 'DRAFT' || c.state === 'CLAUSE_CHECK';
    const fields = Object.keys(VAR_LABELS).map(name => {
        const val = (c.vars || {})[name] || '';
        const isMissing = missing.includes(name);
        return `<div class="field ${isMissing ? 'missing' : ''}">
            <label>${esc(VAR_LABELS[name])}${isMissing ? ' · 缺失' : ''}</label>
            <input name="${esc(name)}" value="${esc(val)}" ${editable ? '' : 'disabled'}
                   placeholder="${esc(name)}"/>
        </div>`;
    }).join('');
    return `<div class="section">
        <div class="section-title">合同变量
            <span class="tag">${missing.length ? '缺少 ' + missing.length + ' 个变量，正文保留占位符' : '变量填充完整'}</span>
        </div>
        <div class="form-grid">${fields}</div>
        ${editable ? `<div class="form-actions">
            <button class="btn blue" id="btnFill">保存并填充</button>
            ${c.state === 'CLAUSE_CHECK' ? '<button class="btn green" id="btnCheck">执行条款校验</button>' : ''}
            <span class="spacer"></span>
            <span class="chip blue">填充后会生成一个版本快照</span>
        </div>` : ''}
        ${missing.length ? `<div class="hint-bar">缺变量时正文会保留 <code>\${var}</code> 占位符，不会用空串冒充；补齐后才能进入条款校验。</div>` : ''}
    </div>`;
}

function renderClauses(c) {
    const byChapter = new Map();
    (c.clauses || []).forEach(cl => {
        if (!byChapter.has(cl.chapter)) byChapter.set(cl.chapter, []);
        byChapter.get(cl.chapter).push(cl);
    });
    const findingByClause = {};
    (c.findings || []).forEach(f => {
        (findingByClause[f.clauseCode] = findingByClause[f.clauseCode] || []).push(f);
    });

    let html = '';
    for (const [chapter, clauses] of byChapter) {
        html += `<div class="chapter">
            <div class="chapter-head"><span>${esc(chapter)}</span><span>${clauses.length} 条</span></div>`;
        html += clauses.map(cl => {
            const fs = findingByClause[cl.code] || [];
            const high = fs.some(f => f.severity === 'HIGH');
            const med = fs.some(f => f.severity === 'MEDIUM');
            let cls = 'clause';
            if (cl.code === state.selectedClause) cls += ' active';
            if (high) cls += ' risky'; else if (med) cls += ' warn';
            return `<div class="${cls}" data-code="${esc(cl.code)}">
                <div class="cl-head">
                    <span class="cl-code">${esc(cl.code)}</span>
                    <span class="cl-title">${esc(cl.title)}</span>
                    ${fs.length ? badge(fs.length + ' 项风险', high ? 'red' : 'amber') : badge('通过', 'green')}
                </div>
                <div class="cl-body">${esc(cl.body)}</div>
                ${(cl.missingVars || []).length ? `<div class="cl-vars">未填变量：${esc(cl.missingVars.join(', '))}</div>` : ''}
            </div>`;
        }).join('');
        html += `</div>`;
    }
    return html;
}

function renderRiskPanel(c) {
    const findings = c.findings || [];
    const high = findings.filter(f => f.severity === 'HIGH').length;
    const mid = findings.filter(f => f.severity === 'MEDIUM').length;
    const body = findings.length ? findings.map(f => {
        const meta = SEV_META[f.severity] || ['gray', f.severity];
        return `<div class="risk-item ${f.severity === 'HIGH' ? 'high' : 'medium'}">
            <div class="ri-top">
                <span class="ri-name">${esc(f.name)}</span>
                ${badge(meta[1], meta[0])}
            </div>
            <div class="ri-clause">${esc(f.clauseCode)} · ${esc(f.clauseTitle)} ｜ 规则 ${esc(f.ruleVersion)}</div>
            <div class="ri-ev">${esc(f.evidence)}</div>
            <div class="ri-fix">建议：${esc(f.suggestion)}</div>
        </div>`;
    }).join('') : '<div class="empty">本版本未命中风险规则</div>';

    return `<div class="risk-panel">
        <div class="risk-head">
            <b>风险面板</b>
            <span>${badge('高危 ' + high, 'red')} ${badge('中危 ' + mid, 'amber')}</span>
        </div>
        <div class="risk-body">${body}</div>
    </div>`;
}

function renderEditor(c) {
    const cl = (c.clauses || []).find(x => x.code === state.selectedClause);
    if (!cl) return '';
    const editable = c.state === 'DRAFT' || c.state === 'CLAUSE_CHECK' || c.state === 'RISK_REVIEW';
    if (!editable) {
        return `<div class="section">
            <div class="section-title">条款 ${esc(cl.code)} · ${esc(cl.title)}</div>
            <div class="info-box">${esc(cl.body)}</div>
        </div>`;
    }
    return `<div class="section">
        <div class="section-title">修订条款 ${esc(cl.code)} · ${esc(cl.title)}
            <span class="tag">保存后会生成新版本并重跑风险扫描</span>
        </div>
        <textarea class="body-editor" id="clauseBody">${esc(cl.body)}</textarea>
        <div class="form-actions">
            <button class="btn blue" id="btnRevise">保存修订</button>
            <span class="chip">重复提交相同内容不会多出版本（幂等）</span>
            <span class="spacer"></span>
            ${c.state === 'RISK_REVIEW' ? '<button class="btn green" id="btnSubmit">提交签署</button>' : ''}
        </div>
    </div>`;
}

function renderDiff(c) {
    const versions = c.versions || [];
    if (versions.length < 2) {
        return `<div class="section">
            <div class="section-title">版本对比</div>
            <div class="empty">当前只有 v${c.currentVersion}，修订条款后可对比版本差异</div>
        </div>`;
    }
    const opts = versions.map(v => `<option value="${v.version}" ${v.version === c.currentVersion ? 'selected' : ''}>v${v.version} · ${esc(v.summary)}</option>`).join('');
    const d = state.diff;
    let table = '<div class="empty">选择版本后自动加载对比</div>';
    if (d) {
        table = `<table class="data-table">
            <thead><tr><th>条款</th><th style="width:38%">修订前</th><th style="width:38%">修订后</th><th style="width:60px">结论</th></tr></thead>
            <tbody>` + d.rows.filter(r => r.changed).map(r => `
                <tr>
                    <td class="narrow"><b>${esc(r.code)}</b><br/><span style="font-size:11px;color:#64748b">${esc(r.title)}</span></td>
                    <td style="color:#9b1c1c">${esc(r.oldBody || '—')}</td>
                    <td style="color:#14532d">${esc(r.newBody || '—')}</td>
                    <td>${badge('变更', 'red')}</td>
                </tr>`).join('') + `</tbody></table>`;
        if (!d.changedClauses) {
            table = '<div class="empty">这两个版本的条款正文完全一致</div>';
        }
    }
    return `<div class="section">
        <div class="section-title">版本对比
            <span class="tag">${d ? '变更 ' + d.changedClauses + ' 条（' + esc(d.fromSummary || '') + ' → ' + esc(d.toSummary || '') + '）' : ''}</span>
        </div>
        <div class="form-actions" style="margin-bottom:10px">
            <div class="field" style="min-width:220px"><label>对比起点</label>
                <select id="diffFrom">${opts}</select></div>
            <div class="field" style="min-width:220px"><label>对比终点</label>
                <select id="diffTo">${opts}</select></div>
            <button class="btn" id="btnDiff" style="align-self:flex-end">重新对比</button>
        </div>
        ${table}
    </div>`;
}

function renderVersions(c) {
    const versions = c.versions || [];
    if (!versions.length) return '<div class="empty">暂无版本</div>';
    return `<div class="timeline">` + versions.slice().reverse().map(v => `
        <div class="tl-item ${v.version === c.currentVersion ? 'hi' : ''}">
            <div class="tl-top">
                <span class="tl-step">v${v.version} · ${esc(v.summary)}</span>
                ${badge('高危 ' + v.highRisk, v.highRisk > 0 ? 'red' : 'green')}
                <span class="tl-time">${esc((v.createdAt || '').replace('T', ' ').slice(5, 19))}</span>
            </div>
            <div class="tl-detail">修改人 ${esc(v.operator)} · ${v.clauseCount} 条条款快照</div>
        </div>`).join('') + `</div>`;
}

function renderApproval(c) {
    const ap = state.approvals.find(a => a.subjectId === c.id && a.decision === 'PENDING');
    if (!ap) {
        if (c.state === 'PENDING_SIGN') {
            return `<div class="section"><div class="hint-bar red">合同处于待签署，但审批队列里没有对应记录——检查审批队列是否持久化。</div></div>`;
        }
        return '';
    }
    return `<div class="section">
        <div class="approval-card">
            <div class="ac-title">🔒 签署人工审批门禁 ${badge('待决策', 'amber')}
                <span class="chip red">风险等级 ${esc(ap.riskLevel)}</span>
            </div>
            <div class="ac-sum">${esc(ap.summary)}（审批号 ${esc(ap.approvalId)}，检查点 #${ap.checkpointSeq}）</div>
            <div class="ac-actions">
                <input id="approveComment" placeholder="审批意见（可选）"/>
                <button class="btn green" id="btnApprove" data-id="${esc(ap.approvalId)}">批准并签署</button>
                <button class="btn red" id="btnReject" data-id="${esc(ap.approvalId)}">驳回</button>
            </div>
        </div>
    </div>`;
}

function renderCheckpoints(cps) {
    if (!cps || !cps.length) return '<div class="empty">暂无检查点</div>';
    return `<div class="timeline">` + cps.map((cp, i) => `
        <div class="tl-item ${i === cps.length - 1 ? 'hi' : ''}">
            <div class="tl-top">
                <span class="tl-step">#${cp.seq} ${esc(cp.step)}</span>
                ${badge(cp.state, 'gray')}
                <span class="tl-time">${esc((cp.createdAt || '').replace('T', ' ').slice(11, 19))}</span>
            </div>
        </div>`).join('') + `</div>`;
}

function renderAudit(events, id) {
    const list = (events || []).filter(e => e.subjectId === id);
    if (!list.length) return '<div class="empty">暂无审计记录</div>';
    return `<div class="timeline">` + list.slice().reverse().map(e => `
        <div class="tl-item ${e.result === 'ok' ? 'ok' : (e.result === 'rejected' ? 'bad' : '')}">
            <div class="tl-top">
                <span class="tl-step">${esc(e.action)}</span>
                <span class="tl-time">${esc(e.actor)} · ${esc((e.at || '').replace('T', ' ').slice(11, 19))}</span>
            </div>
            <div class="tl-detail">${esc(e.detail || '')}${e.durationMs ? ' · ' + e.durationMs + 'ms' : ''}</div>
        </div>`).join('') + `</div>`;
}

function renderDetail() {
    const box = document.getElementById('detail');
    if (!state.detail || !state.detail.contract) {
        box.innerHTML = `<div class="empty big"><div class="empty-icon">◷</div><p>选择左侧合同查看条款树、风险结论与版本对比</p></div>`;
        return;
    }
    const c = state.detail.contract;
    const cps = state.detail.checkpoints || [];
    const meta = STATE_META[c.state] || ['gray', c.state];
    const events = (state.dashboard && state.dashboard.events) || [];
    const missing = missingVarsOf(c);

    box.innerHTML = `
        <div class="detail-head">
            <div class="detail-title">
                <h3>${esc(c.counterparty)}
                    <span style="font-size:12px;color:#64748b;font-weight:500">${esc(c.type)}</span>
                </h3>
                <div class="sub">
                    <span>${esc(c.id)}</span>
                    <span>当前版本 v${c.currentVersion}</span>
                    <span>风险规则 ${esc(c.riskRuleVersion || '--')}</span>
                    <span>风险分 ${c.riskScore}</span>
                    ${missing.length ? `<span style="color:#dc2626">缺 ${missing.length} 个变量</span>` : ''}
                </div>
            </div>
            <div class="detail-actions">
                ${badge(meta[1], meta[0])}
                ${badge('风险 ' + (c.riskLevel === 'NONE' ? '无' : c.riskLevel), c.riskLevel === 'HIGH' ? 'red' : (c.riskLevel === 'MEDIUM' ? 'amber' : 'green'))}
                ${c.state === 'RISK_REVIEW' ? '<button class="btn" id="btnRescan">重跑风险扫描</button>' : ''}
                ${c.state === 'SIGNED' ? '<button class="btn green" id="btnArchive">归档</button>' : ''}
                <button class="btn" id="btnRestart">模拟进程重启</button>
                <button class="btn" id="btnResume">从检查点恢复</button>
            </div>
        </div>

        <div class="section">
            <div class="section-title">起草流程</div>
            ${renderFlow(c.state)}
        </div>

        ${renderVarForm(c)}

        <div class="work-grid">
            <div>
                <div class="section-title">条款树
                    <span class="tag">${c.clauseCount} 条 / ${missing.length ? '点击条款可看正文' : '点击条款可修订'}</span>
                </div>
                ${renderClauses(c)}
                ${renderEditor(c)}
            </div>
            ${renderRiskPanel(c)}
        </div>

        ${renderApproval(c)}
        ${renderDiff(c)}

        <div class="grid-2" style="margin-top:20px">
            <div>
                <div class="section-title">版本留痕（${(c.versions || []).length} 个）</div>
                ${renderVersions(c)}
            </div>
            <div>
                <div class="section-title">检查点与审计（${cps.length} 条）</div>
                ${renderCheckpoints(cps)}
                <div style="margin-top:12px">${renderAudit(events, c.id)}</div>
            </div>
        </div>
    `;

    bindDetail(c);
}

/* ---------------- 交互 ---------------- */

function collectVars() {
    const vars = {};
    document.querySelectorAll('#detail .form-grid input[name]').forEach(el => {
        vars[el.name] = el.value.trim();
    });
    return vars;
}

function bindDetail(c) {
    document.querySelectorAll('#detail .clause').forEach(el => {
        el.addEventListener('click', () => {
            state.selectedClause = el.dataset.code;
            renderDetail();
        });
    });

    const fill = document.getElementById('btnFill');
    if (fill) fill.addEventListener('click', async () => {
        try {
            const r = await api(`/api/contracts/${encodeURIComponent(c.id)}/fill`, {
                method: 'POST', body: JSON.stringify(collectVars())
            });
            await loadDetail(c.id);
            render();
            if (r.missingVars && r.missingVars.length) {
                toast('仍缺少变量：' + r.missingVars.join('、'), true);
            } else {
                toast(r.movedToClauseCheck ? '变量填充完整，已进入条款校验' : '变量已保存');
            }
        } catch (e) { toast(e.message, true); }
    });

    const check = document.getElementById('btnCheck');
    if (check) check.addEventListener('click', async () => {
        try {
            const r = await api(`/api/contracts/${encodeURIComponent(c.id)}/check`, { method: 'POST' });
            await loadDetail(c.id);
            render();
            if (r.passed) {
                toast(`条款校验通过，风险扫描命中 ${r.contract.findings.length} 项，高风险 ${r.contract.highRiskCount}`);
            } else {
                toast('校验未通过：' + (r.problems || []).join('；'), true);
            }
        } catch (e) { toast(e.message, true); }
    });

    const revise = document.getElementById('btnRevise');
    if (revise) revise.addEventListener('click', async () => {
        const body = (document.getElementById('clauseBody') || {}).value || '';
        try {
            const r = await api(`/api/contracts/${encodeURIComponent(c.id)}/revise`, {
                method: 'POST',
                body: JSON.stringify({
                    clauseCode: state.selectedClause, body,
                    summary: '人工修订条款 ' + state.selectedClause, operator: '法务-张敏'
                })
            });
            await loadDetail(c.id);
            render();
            toast(r.duplicate ? '内容未变化，未生成新版本' : '已生成版本 v' + r.version + '，风险已重扫');
        } catch (e) { toast(e.message, true); }
    });

    const submit = document.getElementById('btnSubmit');
    if (submit) submit.addEventListener('click', async () => {
        try {
            const r = await api(`/api/contracts/${encodeURIComponent(c.id)}/submit?operator=${encodeURIComponent('法务-张敏')}`, { method: 'POST' });
            await reload(c.id);
            toast('已提交签署，审批号 ' + r.approval.approvalId);
        } catch (e) { toast(e.message, true); }
    });

    const rescan = document.getElementById('btnRescan');
    if (rescan) rescan.addEventListener('click', async () => {
        try {
            await api(`/api/contracts/${encodeURIComponent(c.id)}/rescan`, { method: 'POST' });
            await loadDetail(c.id);
            render();
            toast('已按当前规则版本重扫');
        } catch (e) { toast(e.message, true); }
    });

    const archive = document.getElementById('btnArchive');
    if (archive) archive.addEventListener('click', async () => {
        try {
            await api(`/api/contracts/${encodeURIComponent(c.id)}/archive`, { method: 'POST' });
            await reload(c.id);
            toast('合同已归档');
        } catch (e) { toast(e.message, true); }
    });

    document.getElementById('btnRestart').addEventListener('click', async () => {
        try {
            const r = await api(`/api/contracts/${encodeURIComponent(c.id)}/restart`, { method: 'POST' });
            await reload(c.id);
            toast(`已模拟重启：内存丢弃，磁盘保留 ${r.checkpointSeq} 条检查点`);
        } catch (e) { toast(e.message, true); }
    });

    document.getElementById('btnResume').addEventListener('click', async () => {
        try {
            await api(`/api/contracts/${encodeURIComponent(c.id)}/resume`, { method: 'POST' });
            await reload(c.id);
            toast('已从检查点恢复上下文');
        } catch (e) { toast(e.message, true); }
    });

    const btnDiff = document.getElementById('btnDiff');
    if (btnDiff) btnDiff.addEventListener('click', () => {
        const from = Number(document.getElementById('diffFrom').value);
        const to = Number(document.getElementById('diffTo').value);
        refreshDiff(from, to);
    });

    const btnApprove = document.getElementById('btnApprove');
    if (btnApprove) btnApprove.addEventListener('click', async () => {
        const comment = (document.getElementById('approveComment') || {}).value || '';
        try {
            const r = await api(`/api/approvals/${btnApprove.dataset.id}/approve`, {
                method: 'POST', body: JSON.stringify({ operator: '法务总监-王颖', comment })
            });
            await reload(c.id);
            toast('审批通过，签署编号 ' + r.signedNo);
        } catch (e) { toast(e.message, true); }
    });

    const btnReject = document.getElementById('btnReject');
    if (btnReject) btnReject.addEventListener('click', async () => {
        const comment = (document.getElementById('approveComment') || {}).value || '条款风险需重新评估';
        try {
            await api(`/api/approvals/${btnReject.dataset.id}/reject`, {
                method: 'POST', body: JSON.stringify({ operator: '法务总监-王颖', comment })
            });
            await reload(c.id);
            toast('已驳回，回到风险复核');
        } catch (e) { toast(e.message, true); }
    });
}

/* ---------------- 顶栏动作 ---------------- */

document.getElementById('btnNew').addEventListener('click', async () => {
    try {
        const r = await api('/api/contracts', {
            method: 'POST',
            body: JSON.stringify({ type: '采购合同', counterparty: '新签相对方（演示）' })
        });
        state.selectedId = r.contract.id;
        state.selectedClause = null;
        await reload(r.contract.id);
        toast('已按模板生成合同草稿');
    } catch (e) { toast(e.message, true); }
});

document.getElementById('btnDemo').addEventListener('click', async () => {
    const btn = document.getElementById('btnDemo');
    btn.disabled = true; btn.textContent = '生成中…';
    try {
        await api('/api/demo', { method: 'POST' });
        state.selectedId = null;
        await reload();
        toast('已生成 4 份不同阶段的演示合同');
    } catch (e) {
        toast(e.message, true);
    } finally {
        btn.disabled = false; btn.textContent = '一键演示';
    }
});

document.getElementById('btnReset').addEventListener('click', async () => {
    try {
        await api('/api/reset', { method: 'POST' });
        state.selectedId = null;
        state.selectedClause = null;
        await reload();
        toast('演示数据已重置');
    } catch (e) { toast(e.message, true); }
});

/* ---------------- 启动 ---------------- */

(async function boot() {
    try {
        const hashId = decodeURIComponent((location.hash || '').replace('#', ''));
        await reload(hashId || null);
    } catch (e) {
        toast('初始化失败：' + e.message, true);
    }
})();
