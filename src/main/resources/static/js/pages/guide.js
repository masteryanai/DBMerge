/* =============================================================================
 * 合并引导（/guide）
 * 三种方式：COPY（备份还原新副本）/ EXISTING（已有副本）/ HISTORY（历史比对结果）
 * 步骤：准备数据库 → 结构合并 → 数据合并 → 整体导出
 * 页面脚本通过 layout 的 content 片段加载，必须写成 IIFE 并等 DOMContentLoaded。
 * ========================================================================== */
(function () {
    'use strict';

    const $ = (id) => document.getElementById(id);
    const esc = (v) => DBM.escapeHtml(v === null || v === undefined ? '' : String(v));
    const num = (n) => DBM.fmtNumber(n);

    const MODES = {
        COPY: {
            icon: 'bi-files',
            title: '创建新的备份库进行合并',
            desc: '先把旧库（或任意库）备份还原成一个新副本，所有合并都在副本上演练；正式旧库永远只读。'
        },
        EXISTING: {
            icon: 'bi-database-check',
            title: '使用当前已有库进行合并',
            desc: '已经有一个可写的「旧库副本」连接时使用：直接选择它作为待升级库，再选择基准库。'
        },
        HISTORY: {
            icon: 'bi-clock-history',
            title: '使用历史比对结果进行合并',
            desc: '复用之前已经做过的结构比对 / 数据比对结果，直接进入合并步骤，不重新比对。'
        }
    };

    // 差异方向（与结构比对页一致）：基准库 = 基准库（期望），待升级库 = 本次要写入的目标库
    // ADDED  = 基准库没有、待升级库（目标库）有 → 待升级库多出，净操作是删除
    // REMOVED= 基准库有、待升级库没有        → 待升级库缺失，净操作是创建
    const CHANGE_LABEL = {
        ADDED: '待升级库多出·需删除',
        REMOVED: '待升级库缺失·需创建',
        MODIFIED: '定义不同·生成 ALTER'
    };

    const CHANGE_TEXT = { ADDED: '新增', REMOVED: '删除', MODIFIED: '修改', UNCHANGED: '一致' };

    const state = {
        profiles: [],
        guides: [],
        mode: 'COPY',
        guide: null,
        schemaDiff: null,
        dataDiff: null,
        schemaTables: new Map(),
        schemaIgnored: new Set(),
        schemaTab: 'diff',
        schemaSearch: '',
        schemaPage: 1,
        schemaPageSize: 'all',
        schemaInitFor: null,
        dataTables: new Map(),
        dataPage: 1,
        dataPageSize: 'all',
        sources: null,
        lastStructure: null,
        lastData: null,
        lastFinal: null,
        busy: false
    };

    /* ------------------------------------------------------------------ 基础 */

    function setBusy(btn, busy, label) {
        if (!btn) return;
        DBM.setBusy(btn, busy, label);
    }

    function patchGuide(id, body) {
        return DBM.api('/api/guide/' + encodeURIComponent(id), { method: 'PATCH', body: body || {} });
    }

    function loadProfiles() {
        return DBM.get('/api/connections').then((list) => {
            state.profiles = Array.isArray(list) ? list : [];
            return state.profiles;
        });
    }

    function profileById(id) {
        return state.profiles.find((p) => p.id === id) || null;
    }

    function optionList(items, selectedId, emptyLabel) {
        const rows = ['<option value="">' + esc(emptyLabel || '请选择…') + '</option>'];
        (items || []).forEach((p) => {
            const label = DBM.profileOptionLabel ? DBM.profileOptionLabel(p) : (p.name || p.id);
            rows.push('<option value="' + esc(p.id) + '"' + (p.id === selectedId ? ' selected' : '') + '>'
                + esc(label) + '</option>');
        });
        return rows.join('');
    }

    function baselineProfiles() {
        const news = state.profiles.filter((p) => p.role === 'NEW');
        return news.length ? news : state.profiles.filter((p) => !p.readOnly);
    }

    function mergeTargetProfiles() {
        return state.profiles.filter((p) => p.mergeTarget === true);
    }

    function stepHint(text) {
        return '<span class="muted fs-12">' + esc(text) + '</span>';
    }

    function openDownload(url) {
        if (!url) return;
        const a = document.createElement('a');
        a.href = url;
        a.download = '';
        document.body.appendChild(a);
        a.click();
        a.remove();
    }

    /* -------------------------------------------------------------- 模式选择 */

    function renderModes() {
        const box = $('modeCards');
        if (!box) return;
        box.innerHTML = Object.keys(MODES).map((key) => {
            const meta = MODES[key];
            return '<button type="button" class="guide-mode' + (state.mode === key ? ' is-selected' : '')
                + '" data-mode="' + esc(key) + '">'
                + '<span class="guide-mode__icon"><i class="bi ' + meta.icon + '"></i></span>'
                + '<span class="guide-mode__title">' + esc(meta.title) + '</span>'
                + '<span class="guide-mode__desc">' + esc(meta.desc) + '</span>'
                + '</button>';
        }).join('');
        box.querySelectorAll('.guide-mode').forEach((el) => {
            el.addEventListener('click', () => {
                state.mode = el.getAttribute('data-mode');
                renderModes();
                const hint = $('modeHint');
                if (hint) hint.textContent = '已选择：' + MODES[state.mode].title;
            });
        });
        const hint = $('modeHint');
        if (hint) hint.textContent = '已选择：' + MODES[state.mode].title;
    }

    /* ------------------------------------------------------------ 历史列表 */

    function loadGuides() {
        return DBM.get('/api/guides').then((list) => {
            state.guides = Array.isArray(list) ? list : [];
            renderHistory();
            return state.guides;
        });
    }

    function renderHistory() {
        const body = $('guideHistoryBody');
        if (!body) return;
        if (!state.guides.length) {
            body.innerHTML = '<tr><td colspan="8"><div class="guide-empty">还没有合并引导记录。'
                + '选择一种合并方式并点击「开始进行数据库合并」即可创建。</div></td></tr>';
            return;
        }
        body.innerHTML = state.guides.map((g) => {
            const stateLabel = g.exportedAt ? '已导出' : (g.stage === 'DONE' ? '已合并' : '进行中');
            const badge = g.exportedAt ? 'badge--ok' : (g.stage === 'DONE' ? 'badge--brand' : 'badge--muted');
            const actions = [
                '<button type="button" class="btn btn--xs btn--ghost" data-guide="' + esc(g.id) + '" data-act="open"><i class="bi bi-box-arrow-in-right"></i> 继续</button>'
            ];
            if (g.finalStatementCount) {
                actions.push('<a class="btn btn--xs btn--ghost" href="/api/guide/' + esc(g.id) + '/final"><i class="bi bi-download"></i> 最终脚本</a>');
            }
            actions.push('<button type="button" class="btn btn--xs btn--ghost btn--danger-text" data-guide="' + esc(g.id) + '" data-act="delete"><i class="bi bi-trash"></i></button>');
            return '<tr>'
                + '<td>' + esc(g.createdAtText || '-') + '</td>'
                + '<td>' + esc(g.modeLabel || g.mode || '-') + '</td>'
                + '<td>' + esc(g.baselineDatabase || '-') + '</td>'
                + '<td>' + esc(g.targetDatabase || '-') + '</td>'
                + '<td>' + num(g.schemaStatementCount) + '</td>'
                + '<td>' + num(g.dataStatementCount) + '</td>'
                + '<td><span class="badge ' + badge + '">' + esc(stateLabel) + '</span></td>'
                + '<td>' + actions.join(' ') + '</td>'
                + '</tr>';
        }).join('');

        body.querySelectorAll('button[data-guide]').forEach((btn) => {
            btn.addEventListener('click', () => {
                const id = btn.getAttribute('data-guide');
                if (btn.getAttribute('data-act') === 'delete') {
                    DBM.confirm({ title: '删除合并引导', message: '确定删除这条引导记录吗？已保存的脚本会一并删除。', tone: 'danger' })
                        .then((ok) => {
                            if (!ok) return;
                            DBM.api('/api/guide/' + encodeURIComponent(id), { method: 'DELETE' })
                                .then(() => { DBM.toast('已删除', 'ok'); loadGuides(); })
                                .catch(DBM.error);
                        });
                } else {
                    openGuide(id);
                }
            });
        });
    }

    /* ---------------------------------------------------------------- 开始 */

    function startGuide() {
        setBusy($('btnStart'), true);
        setBusy($('btnStartInline'), true);
        DBM.post('/api/guide/create', { mode: state.mode })
            .then((res) => {
                state.guide = res.guide;
                enterWizard();
            })
            .catch(DBM.error)
            .finally(() => {
                setBusy($('btnStart'), false);
                setBusy($('btnStartInline'), false);
            });
    }

    function openGuide(id) {
        DBM.get('/api/guide/' + encodeURIComponent(id))
            .then((guide) => {
                state.guide = guide;
                state.mode = guide.mode || 'COPY';
                state.schemaDiff = null;
                state.dataDiff = null;
                state.lastStructure = null;
                state.lastData = null;
                state.lastFinal = null;
                enterWizard();
            })
            .catch(DBM.error);
    }

    function enterWizard() {
        document.body.classList.add('guide-focus');
        $('introCard').classList.add('hidden');
        $('wizardCard').classList.remove('hidden');
        $('wizardTitle').textContent = '合并引导 · ' + (MODES[state.guide.mode] || {}).title || '合并引导';
        $('wizardModeBadge').textContent = (MODES[state.guide.mode] || {}).title || state.guide.mode;
        try { window.scrollTo({ top: 0, behavior: 'instant' }); } catch (e) { window.scrollTo(0, 0); }
        refreshGuide().catch(DBM.error);
    }

    function exitWizard() {
        hideBusy();
        state.guide = null;
        document.body.classList.remove('guide-focus');
        $('wizardCard').classList.add('hidden');
        $('introCard').classList.remove('hidden');
        loadGuides().catch(DBM.error);
    }

    function refreshGuide() {
        if (!state.guide) return Promise.resolve(null);
        return DBM.get('/api/guide/' + encodeURIComponent(state.guide.id)).then((guide) => {
            state.guide = guide;
            renderWizard();
            return guide;
        });
    }

    /* -------------------------------------------------------------- 步骤条 */

    function needStructureStep(guide) {
        if (guide.mode !== 'HISTORY') return true;
        // 历史模式下：选了结构比对就有结构步骤；只有数据比对时跳结构
        return !!guide.schemaDiffId || !guide.dataDiffId;
    }

    function stepsFor(guide) {
        const steps = [{ key: 'prepare', title: guide.mode === 'HISTORY' ? '选择历史结果' : '准备数据库' }];
        if (guide.mode !== 'HISTORY') steps.push({ key: 'baseline', title: '选择基准库' });
        if (needStructureStep(guide)) steps.push({ key: 'structure', title: '结构合并' });
        steps.push({ key: 'data', title: '数据合并' });
        steps.push({ key: 'done', title: '导出脚本' });
        return steps;
    }

    function activeKey(guide) {
        const steps = stepsFor(guide);
        const map = { PREPARE: 'prepare', BASELINE: 'baseline', STRUCTURE: 'structure', DATA: 'data', DONE: 'done' };
        let key = map[guide.stage] || 'prepare';
        if (key === 'structure' && !needStructureStep(guide)) key = 'data';
        if (!steps.some((s) => s.key === key)) key = steps[0].key;
        return key;
    }

    function stepDone(guide, key) {
        if (key === 'prepare') {
            return guide.mode === 'HISTORY'
                ? !!(guide.targetProfileId && guide.baselineProfileId)
                : !!guide.targetProfileId;
        }
        if (key === 'baseline') return !!(guide.targetProfileId && guide.baselineProfileId);
        if (key === 'structure') return !!(guide.schemaScriptReady || guide.schemaExecuted);
        if (key === 'data') return !!(guide.dataScriptReady || guide.dataExecuted);
        if (key === 'done') return !!guide.exportedAt;
        return false;
    }

    function stageForStep(key) {
        if (key === 'prepare') return 'PREPARE';
        if (key === 'baseline') return 'BASELINE';
        if (key === 'structure') return 'STRUCTURE';
        if (key === 'data') return 'DATA';
        return 'DONE';
    }

    function goBackTo(key) {
        const guide = state.guide;
        if (!guide || key === activeKey(guide)) return;
        const target = stepsFor(guide).find((s) => s.key === key);
        if (!target) return;
        const needCompare = key === 'structure' || key === 'data';
        const message = needCompare
            ? '回退会自动重新比对：旧的比对结果、已生成的脚本与最终脚本都会作废；如果此前已执行过合并，将以目标库当前状态重新比对。确认回退吗？'
            : (key === 'prepare'
                ? '回退到准备步骤会作废后续的结构/数据比对结果与脚本。确认回退吗？'
                : '回退到「' + target.title + '」会作废后续的结构/数据比对结果与脚本。确认回退吗？');
        DBM.confirm({
            title: '回退到「' + target.title + '」',
            message: message,
            tone: 'warn',
            confirmText: needCompare ? '回退并重新比对' : '确认回退'
        }).then((ok) => {
            if (!ok) return;
            showBusy('正在回退…', '旧比对结果与脚本作废中，请稍候。');
            return DBM.post('/api/guide/' + encodeURIComponent(guide.id) + '/back', { stage: stageForStep(key) })
                .then(() => refreshGuide())
                .then(() => {
                    hideBusy();
                    if (key === 'structure') return startSchemaDiff();
                    if (key === 'data') return startDataDiff();
                    return null;
                })
                .catch((e) => { hideBusy(); DBM.error(e); });
        });
    }

    function renderSteps() {
        const guide = state.guide;
        const steps = stepsFor(guide);
        const current = activeKey(guide);
        const idx = steps.findIndex((s) => s.key === current);
        $('guideSteps').innerHTML = steps.map((s, i) => {
            const done = stepDone(guide, s.key) || i < idx;
            const cls = s.key === current ? 'is-active' : (done ? 'is-done' : '');
            const canBack = i < idx && s.key !== 'prepare';
            const clickable = canBack ? ' is-clickable' : '';
            const no = done && s.key !== current ? '<i class="bi bi-check2"></i>' : String(i + 1);
            const attr = canBack ? ' data-step="' + s.key + '" title="回退到「' + esc(s.title) + '」"' : '';
            return '<span class="guide-step ' + cls + clickable + '"' + attr + '><span class="guide-step__no">' + no + '</span>' + esc(s.title) + '</span>';
        }).join('');
        $('guideSteps').querySelectorAll('.guide-step[data-step]').forEach((el) => {
            el.addEventListener('click', () => goBackTo(el.getAttribute('data-step')));
        });
    }

    function renderWizard() {
        renderSteps();
        const badge = $('wizardStatusBadge');
        if (badge) {
            const st = state.guide.exportedAt ? '已导出' : '进行中';
            badge.textContent = st;
            badge.className = 'badge ' + (state.guide.exportedAt ? 'badge--ok' : 'badge--muted');
        }
        const key = activeKey(state.guide);
        if (key === 'prepare') renderPrepare();
        else if (key === 'baseline') renderBaseline();
        else if (key === 'structure') renderStructure();
        else if (key === 'data') renderData();
        else renderDone();
    }

    /* ======================================================================
     * 步骤 1：准备数据库
     * ==================================================================== */

    function renderPrepare() {
        const guide = state.guide;
        if (guide.mode === 'COPY') renderPrepareCopy();
        else if (guide.mode === 'EXISTING') renderPrepareExisting();
        else renderPrepareHistory();
    }

    function renderPrepareCopy() {
        const guide = state.guide;
        const copyDone = !!guide.targetProfileId;
        const sources = state.profiles;
        const writable = state.profiles.filter((p) => !p.readOnly);
        // 默认把「正式旧库」作为备份源，减少一次选择；用户仍可改。
        const defaultSource = guide.sourceProfileId
            || ((state.profiles.find((p) => p.role === 'OLD') || {}).id)
            || '';
        const defaultSourceDb = guide.sourceDatabase
            || ((state.profiles.find((p) => p.id === defaultSource) || {}).database)
            || '';
        const copySource = copyDone
            ? '<div class="prepare-done">'
                + '<div class="prepare-done__icon"><i class="bi bi-check-lg"></i></div>'
                + '<div class="prepare-done__body">'
                + '  <div class="prepare-done__title">副本已就绪 · <b>' + esc(guide.targetProfileName || guide.targetProfileId) + '</b></div>'
                + '  <div class="muted fs-12">数据库 <span class="mono">' + esc(guide.targetDatabase || '-') + '</span>'
                + (guide.backupFilePath ? ' · 备份文件 <span class="mono">' + esc(guide.backupFilePath) + '</span>' : '')
                + '  </div>'
                + '</div>'
                + '</div>'
            : '';

        $('stepBody').innerHTML =
            '<div class="guide-panel guide-panel--prepare">'
            + '  <div class="guide-panel__title">① 备份还原出用于演练的副本' + (copyDone ? '<span class="badge badge--ok ml-8">已完成</span>' : '') + '</div>'
            + copySource
            + (copyDone ? '' :
                '<div class="guide-grid">'
                + '  <div class="guide-field"><label>源连接（被备份的库）<span class="req">*</span></label>'
                + '    <select class="select" id="gSourceProfile">' + optionList(sources, defaultSource, '请选择源连接') + '</select>'
                + '    <div class="muted">只读连接也可以作为备份源。</div></div>'
                + '  <div class="guide-field"><label>源数据库<span class="req">*</span></label>'
                + '    <select class="select" id="gSourceDatabase"><option value="">请选择源数据库…</option></select></div>'
                + '  <div class="guide-field"><label>副本创建位置（目标服务器）<span class="req">*</span></label>'
                + '    <select class="select" id="gTargetServer">' + optionList(writable, guide.copyProfileId || 'p2', '请选择可写连接') + '</select>'
                + '    <div class="muted">副本会还原到这台服务器上；源与目标必须在同一实例。</div></div>'
                + '  <div class="guide-field"><label>副本数据库名称<span class="req">*</span></label>'
                + '    <div class="flex-row" style="gap:8px">'
                + '      <input class="input input--mono" id="gNewDatabase" placeholder="例如 erp_upgrade_copy" value="' + esc(defaultSourceDb || '') + '_copy">'
                + '      <button type="button" class="btn btn--ghost" id="gBtnSuggestName">建议名称</button>'
                + '    </div></div>'
                + '  <div class="guide-field" style="grid-column:1/-1"><label>备份文件路径（服务器视角，可留空）</label>'
                + '    <input class="input input--mono" id="gBackupFilePath" placeholder="留空 = 实例默认备份目录\\dbmerge_<库名>_<时间戳>.bak" value="' + esc(guide.backupFilePath || '') + '">'
                + '    <div class="muted">物理备份还原（BACKUP WITH COPY_ONLY → RESTORE WITH MOVE），保留排序规则/文件组等设置。</div></div>'
                + '</div>')
            + '<div class="guide-actions guide-actions--split">'
            + '  <span class="guide-actions__hint" id="gCopyHint"></span>'
            + '  <div class="guide-actions__right">'
            + (copyDone
                ? '<button type="button" class="btn btn--primary" id="gBtnPrepareNext">下一步：选择基准库 <i class="bi bi-arrow-right"></i></button>'
                : '<button type="button" class="btn btn--ghost" id="gBtnPreflight"><i class="bi bi-clipboard-check"></i> 预检查</button>'
                  + '<button type="button" class="btn btn--primary" id="gBtnCopy"><i class="bi bi-files"></i> 开始备份还原</button>')
            + '  </div>'
            + '</div>'
            + (copyDone ? '' :
                '<div id="gCopyPlan"></div>'
                + '<div class="progress progress--thick hidden" id="gCopyProgress"><div class="progress__bar" id="gCopyBar" style="width:0%"></div></div>'
                + '<div class="muted fs-12" id="gCopyLog"></div>')
            + '</div>';

        bindPrepareCopy();
    }

    function bindPrepareCopy() {
        const guide = state.guide;
        const src = $('gSourceProfile');
        const initialDb = ((state.profiles.find((p) => p.id === (src ? src.value : '')) || {}).database) || '';
        const db = $('gSourceDatabase');
        const hint = $('gCopyHint');

        function loadDatabases() {
            const profileId = src.value;
            if (!profileId) return Promise.resolve();
            db.innerHTML = '<option value="">加载中…</option>';
            return DBM.get('/api/databases?profileId=' + encodeURIComponent(profileId)).then((list) => {
                const items = (list && list.databases) || list || [];
                db.innerHTML = '<option value="">请选择源数据库…</option>' + items.map((name) =>
                    '<option value="' + esc(name) + '"' + (name === (guide.sourceDatabase || initialDb) ? ' selected' : '') + '>'
                    + esc(name) + '</option>').join('');
            }).catch((e) => {
                db.innerHTML = '<option value="">加载失败</option>';
                DBM.error(e);
            });
        }

        if (src) {
            src.addEventListener('change', () => { loadDatabases(); });
            if (guide.sourceProfileId || src.value) loadDatabases();
        }
        if (db) db.addEventListener('change', () => {
            const name = $('gNewDatabase');
            if (name && !name.value.trim()) name.value = (db.value || '') + '_copy';
        });

        const suggest = $('gBtnSuggestName');
        if (suggest) suggest.addEventListener('click', () => {
            const srcName = (db && db.value) || guide.sourceDatabase || 'db';
            const t = new Date();
            const pad = (n) => String(n).padStart(2, '0');
            const suffix = '_copy_' + t.getFullYear() + pad(t.getMonth() + 1) + pad(t.getDate())
                + '_' + pad(t.getHours()) + pad(t.getMinutes());
            const name = (srcName + suffix).replace(/[^A-Za-z0-9_]/g, '_');
            if ($('gNewDatabase')) $('gNewDatabase').value = name;
        });

        const preflightBtn = $('gBtnPreflight');
        if (preflightBtn) preflightBtn.addEventListener('click', () => copyRequest(true));
        const copyBtn = $('gBtnCopy');
        if (copyBtn) copyBtn.addEventListener('click', () => copyRequest(false));

        function copyBody() {
            const sourceProfileId = src.value;
            const sourceDatabase = db.value;
            const targetProfileId = $('gTargetServer').value;
            const newDatabaseName = ($('gNewDatabase').value || '').trim();
            if (!sourceProfileId || !sourceDatabase) throw new Error('请选择源连接与源数据库。');
            if (!targetProfileId) throw new Error('请选择副本创建位置（可写连接）。');
            if (!newDatabaseName) throw new Error('请填写副本数据库名称。');
            if (!/^[A-Za-z_][A-Za-z0-9_]{0,119}$/.test(newDatabaseName)) throw new Error('副本名称只能包含字母、数字、下划线，且不能以数字开头。');
            return {
                sourceProfileId, sourceDatabase, targetProfileId, newDatabaseName,
                backupFilePath: ($('gBackupFilePath').value || '').trim() || null,
                dropIfExists: true
            };
        }

        function renderCopyBlockers(planBox, plan, hint) {
            const blockers = (plan && plan.plan && plan.plan.blockingProblems)
                || (plan && plan.blockingProblems) || [];
            const detail = blockers.length
                ? '<ul class="m-0 pl-16">' + blockers.map((b) => '<li>' + esc(b) + '</li>').join('') + '</ul>'
                : '<div>' + esc((plan && plan.message) || '预检查未通过') + '</div>';
            planBox.innerHTML = '<div class="alert alert--danger"><i class="bi bi-exclamation-octagon"></i>'
                + '<div><div class="alert__title">预检查未通过</div>' + detail + '</div></div>';
            if (hint) hint.textContent = '预检查未通过，请按下方提示处理后重试。';
        }

        function copyRequest(preflightOnly) {
            let body;
            try { body = copyBody(); } catch (e) { DBM.toast(e.message, 'warn'); return; }
            const planBox = $('gCopyPlan');
            if (hint) hint.textContent = preflightOnly ? '正在检查…' : '正在准备备份还原…';
            if (preflightOnly) setBusy(preflightBtn, true);
            else setBusy(copyBtn, true);

            DBM.post('/api/copy/prepare', body).then((plan) => {
                if (!plan.ok) {
                    renderCopyBlockers(planBox, plan, hint);
                    throw new Error('预检查未通过，原因见下方。');
                }
                planBox.innerHTML = '<div class="alert alert--info"><i class="bi bi-info-circle"></i><div>'
                    + '<strong>预检查通过。</strong> 方式：' + esc(plan.copyMethodLabel || plan.copyMethod || '-')
                    + ' · 表 ' + num(plan.tableCount) + ' / 视图 ' + num(plan.viewCount)
                    + (plan.estimatedBytes ? ' · 预计 ' + esc(DBM.fmtBytes(plan.estimatedBytes)) : '')
                    + (plan.backupFilePath ? '<div class="mt-4 fs-12">备份文件：<span class="mono">' + esc(plan.backupFilePath) + '</span></div>' : '')
                    + '</div></div>';
                if (preflightOnly) {
                    if (hint) hint.textContent = '预检查通过，可以开始备份还原。';
                    return null;
                }
                return DBM.post('/api/copy/execute', Object.assign({}, body, { token: plan.token }));
            }).then((res) => {
                if (!res) return null;
                if (!res.jobId) throw new Error(res.message || '备份还原任务提交失败');
                $('gCopyProgress').classList.remove('hidden');
                if (hint) hint.textContent = '备份还原执行中…';
                showBusy('正在备份还原副本…', '物理备份 + 还原通常几秒到几分钟，请勿关闭页面或重复点击。');
                DBM.watchJob(res.jobId, {
                    onUpdate: (job) => {
                        const pct = job.percent || 0;
                        $('gCopyBar').style.width = pct + '%';
                        $('gCopyLog').textContent = job.message || '';
                        updateBusy(job);
                    },
                    onDone: () => {
                        if ($('gCopyBar')) $('gCopyBar').style.width = '100%';
                        if (hint) hint.textContent = '备份还原完成，正在创建副本连接…';
                        return DBM.post('/api/copy/add-profile', {
                            targetProfileId: body.targetProfileId,
                            parentProfileId: body.sourceProfileId,
                            newDatabaseName: body.newDatabaseName,
                            copiedDatabase: body.sourceDatabase,
                            backupFilePath: planBackupPath(planBox)
                        }).then((created) => {
                            const profile = created.profile || {};
                            return patchGuide(guide.id, {
                                targetProfileId: profile.id,
                                copyProfileId: profile.id,
                                sourceProfileId: body.sourceProfileId,
                                sourceDatabase: body.sourceDatabase,
                                backupFilePath: profile.backupFilePath || null
                            });
                        }).then(() => {
                            DBM.toast('副本已创建并已关联为「旧库副本」连接', 'ok');
                            return loadProfiles();
                        }).then(() => refreshGuide()).then(hideBusy, (e) => { hideBusy(); DBM.error(e); });
                    },
                    onFail: (job) => {
                        hideBusy();
                        if (hint) hint.textContent = '备份还原失败';
                        DBM.toast('备份还原失败：' + (job.message || ''), 'error', 9000);
                    }
                });
            }).catch(DBM.error).finally(() => {
                setBusy(preflightBtn, false);
                setBusy(copyBtn, false);
            });
        }

        function planBackupPath(planBox) {
            const input = $('gBackupFilePath');
            if (input && input.value.trim()) return input.value.trim();
            const m = (planBox.textContent || '').match(/([A-Za-z]:\\[^\s<]+\.bak)/);
            return m ? m[1] : null;
        }

        const next = $('gBtnPrepareNext');
        if (next) next.addEventListener('click', () => {
            if (state.busy) { DBM.toast('正在处理中，请勿重复操作。', 'warn'); return; }
            if (!guide.targetProfileId) { DBM.toast('副本还没有准备好，请先完成备份还原。', 'warn'); return; }
            setBusy(next, true);
            patchGuide(guide.id, { stage: 'BASELINE' })
                .then(() => refreshGuide())
                .then(() => DBM.toast('副本已就绪，请选择用于比对的基准库。', 'ok'))
                .catch((e) => { setBusy(next, false); DBM.error(e); });
        });
    }

    function renderPrepareExisting() {
        const guide = state.guide;
        const targets = mergeTargetProfiles();
        $('stepBody').innerHTML =
            '<div class="guide-panel">'
            + '  <div class="guide-panel__title">① 选择待升级库（演练目标）</div>'
            + (targets.length ? '' : '<div class="alert alert--warn"><i class="bi bi-exclamation-triangle"></i><div>'
                + '还没有「旧库副本」连接。请先到「备份还原副本」生成副本，或在「连接管理」把可写的副本连接类型设为「旧库副本」。</div></div>')
            + '  <div class="guide-grid">'
            + '    <div class="guide-field"><label>待升级库（旧库副本）<span class="req">*</span></label>'
            + '      <select class="select" id="gTargetProfile">' + optionList(targets, guide.targetProfileId, '请选择旧库副本连接') + '</select>'
            + '      <div class="muted">只能是可写的「旧库副本」连接；正式旧库不允许直接合并。</div></div>'
            + '  </div>'
            + '  <div class="guide-actions">'
            + '    <button type="button" class="btn btn--primary" id="gBtnPrepareNext">下一步：选择基准库 <i class="bi bi-arrow-right"></i></button>'
            + '    <span class="guide-actions__hint">下一步选择用于比对的基准库（升级后的新库）。</span>'
            + '  </div>'
            + '</div>';

        const next = $('gBtnPrepareNext');
        if (next) next.addEventListener('click', () => {
            if (state.busy) { DBM.toast('正在处理中，请勿重复操作。', 'warn'); return; }
            const targetProfileId = $('gTargetProfile').value;
            if (!targetProfileId) { DBM.toast('请选择待升级库（旧库副本）。', 'warn'); return; }
            setBusy(next, true);
            patchGuide(guide.id, { targetProfileId, stage: 'BASELINE' })
                .then(() => refreshGuide())
                .then(() => DBM.toast('请选择用于比对的基准库。', 'ok'))
                .catch((e) => { setBusy(next, false); DBM.error(e); });
        });
    }

    function renderBaseline() {
        const guide = state.guide;
        const profiles = baselineProfiles();
        $('stepBody').innerHTML =
            '<div class="guide-panel">'
            + '  <div class="guide-panel__title">② 选择基准库<span class="badge badge--muted ml-8">期望状态</span></div>'
            + '  <div class="alert alert--info"><i class="bi bi-info-circle"></i><div>'
            + '    基准库是升级后的新库：工具只读取它，用它的结构作为「应该改成什么样」的期望；差异会生成可审阅的 ALTER / CREATE 脚本。'
            + '  </div></div>'
            + '  <div class="guide-grid">'
            + '    <div class="guide-field"><label>基准库连接<span class="req">*</span></label>'
            + '      <select class="select" id="gBaselineProfile">' + optionList(profiles, guide.baselineProfileId, '请选择基准库连接') + '</select>'
            + '      <div class="muted">通常选升级后的新库；该连接只读，不会被写入；没有可选项时请先到「连接管理」添加。</div></div>'
            + '  </div>'
            + '  <div class="guide-actions guide-actions--split">'
            + '    <button type="button" class="btn btn--ghost" id="gBtnBaselineBack"><i class="bi bi-arrow-left"></i> 上一步：准备数据库</button>'
            + '    <div class="guide-actions__right">'
            + '      <button type="button" class="btn btn--primary" id="gBtnBaselineNext">下一步：结构合并 <i class="bi bi-arrow-right"></i></button>'
            + '    </div>'
            + '  </div>'
            + '</div>';

        const back = $('gBtnBaselineBack');
        if (back) back.addEventListener('click', () => goBackTo('prepare'));
        const next = $('gBtnBaselineNext');
        if (next) next.addEventListener('click', () => {
            if (state.busy) { DBM.toast('正在处理中，请勿重复操作。', 'warn'); return; }
            const baselineProfileId = $('gBaselineProfile').value;
            if (!baselineProfileId) { DBM.toast('请选择基准库。', 'warn'); return; }
            setBusy(next, true);
            showBusy('正在准备结构比对…', '正在保存基准库并启动结构比对任务，请稍候。', false);
            patchGuide(guide.id, { baselineProfileId, stage: 'BASELINE' })
                .then(() => refreshGuide())
                .then(() => { DBM.toast('基准库已保存，开始结构比对…', 'ok'); return startSchemaDiff(); })
                .catch((e) => { hideBusy(); setBusy(next, false); DBM.error(e); });
        });
    }

    function renderPrepareHistory() {
        const guide = state.guide;
        $('stepBody').innerHTML =
            '<div class="guide-panel">'
            + '  <div class="guide-panel__title">① 选择历史比对结果</div>'
            + '  <div class="muted fs-12">复用已经做过的比对结果，不会重新读取数据库。'
            + '基准库与待升级库会自动从所选比对结果中带出。</div>'
            + '  <div class="guide-mode-row">'
            + '    <label class="switch"><input type="checkbox" id="gWantStructure"' + (guide.schemaDiffId || !guide.dataDiffId ? ' checked' : '') + '>'
            + '      <span class="switch__track"></span> 结构合并</label>'
            + '    <label class="switch"><input type="checkbox" id="gWantData"' + (guide.dataDiffId || !guide.schemaDiffId ? ' checked' : '') + '>'
            + '      <span class="switch__track"></span> 数据合并</label>'
            + '  </div>'
            + '  <div class="guide-field" id="gSchemaDiffField"><label>结构比对结果</label>'
            + '    <select class="select" id="gSchemaDiff"><option value="">加载中…</option></select></div>'
            + '  <div class="guide-field" id="gDataDiffField"><label>数据比对结果</label>'
            + '    <select class="select" id="gDataDiff"><option value="">加载中…</option></select></div>'
            + '  <div class="guide-actions">'
            + '    <button type="button" class="btn btn--primary" id="gBtnPrepareNext">下一步 <i class="bi bi-arrow-right"></i></button>'
            + '    <span class="guide-actions__hint" id="gHistoryHint"></span>'
            + '  </div>'
            + '</div>';

        const wantS = $('gWantStructure');
        const wantD = $('gWantData');
        function syncFields() {
            const s = wantS.checked;
            const d = wantD.checked;
            $('gSchemaDiffField').style.display = s ? '' : 'none';
            $('gDataDiffField').style.display = d ? '' : 'none';
            if (!s && !d) $('gHistoryHint').textContent = '请至少选择结构合并或数据合并中的一项。';
            else if (d && !s) $('gHistoryHint').textContent = '只做数据合并时，最终导出会允许你选一条历史结构脚本一起拼接。';
            else $('gHistoryHint').textContent = '';
        }
        wantS.addEventListener('change', syncFields);
        wantD.addEventListener('change', syncFields);

        DBM.get('/api/schema/diffs').then((list) => {
            const items = Array.isArray(list) ? list : [];
            $('gSchemaDiff').innerHTML = '<option value="">请选择结构比对结果…</option>' + items.map((d) =>
                '<option value="' + esc(d.id) + '"' + (d.id === guide.schemaDiffId ? ' selected' : '') + '>'
                + esc((d.createdAtText || '') + ' · ' + (d.oldProfileName || '') + ' → ' + (d.newProfileName || '')
                    + ' · 差异 ' + (d.totalChanges || 0) + ' 处') + '</option>').join('');
        }).catch(DBM.error);

        DBM.get('/api/data/diffs').then((list) => {
            const items = Array.isArray(list) ? list : [];
            $('gDataDiff').innerHTML = '<option value="">请选择数据比对结果…</option>' + items.map((d) =>
                '<option value="' + esc(d.id) + '"' + (d.id === guide.dataDiffId ? ' selected' : '') + '>'
                + esc((d.createdAtText || '') + ' · ' + (d.oldProfileName || '') + ' → ' + (d.newProfileName || '')
                    + ' · 差异 ' + (d.tablesWithDiff || 0) + ' 张表 / '
                    + DBM.fmtNumber(((d.totalInserted || 0) + (d.totalUpdated || 0) + (d.totalDeleted || 0))) + ' 行') + '</option>').join('');
        }).catch(DBM.error);

        syncFields();

        $('gBtnPrepareNext').addEventListener('click', () => {
            if (state.busy) { DBM.toast('正在处理中，请勿重复操作。', 'warn'); return; }
            const s = wantS.checked;
            const d = wantD.checked;
            if (!s && !d) { DBM.toast('请至少选择结构合并或数据合并中的一项。', 'warn'); return; }
            const body = {};
            if (s) body.schemaDiffId = $('gSchemaDiff').value;
            if (d) body.dataDiffId = $('gDataDiff').value;
            if (s && !body.schemaDiffId) { DBM.toast('请选择结构比对结果。', 'warn'); return; }
            if (d && !body.dataDiffId) { DBM.toast('请选择数据比对结果。', 'warn'); return; }
            body.stage = s ? 'STRUCTURE' : 'DATA';
            setBusy($('gBtnPrepareNext'), true);
            showBusy('正在保存选择…', '正在绑定所选比对结果，请稍候…', false);
            patchGuide(guide.id, body)
                .then(() => refreshGuide())
                .then(hideBusy)
                .catch((e) => { hideBusy(); DBM.error(e); });
        });
    }

    /* ======================================================================
     * 比对任务
     * ==================================================================== */

    /* ------------------------------------------------------------------
     * 长任务遮罩：防止重复点击 + 显示进度
     * ------------------------------------------------------------------ */

    function showBusy(title, hint, lock) {
        if (lock !== false) state.busy = true;
        const box = $('guideBusy');
        if (!box) return;
        const t = $('guideBusyTitle');
        if (t && title) t.textContent = title;
        const h = $('guideBusyHint');
        if (h && hint) h.textContent = hint;
        const bar = $('guideBusyBar');
        if (bar) bar.style.width = '0%';
        const pct = $('guideBusyPct');
        if (pct) pct.textContent = '0%';
        box.classList.remove('hidden');
        const exit = $('btnExitGuide');
        if (exit) exit.disabled = true;
    }

    function updateBusy(job) {
        if (!state.busy) return;
        const pct = Math.max(0, Math.min(100, Math.round((job && job.percent) || 0)));
        const bar = $('guideBusyBar');
        if (bar) bar.style.width = pct + '%';
        const pctEl = $('guideBusyPct');
        if (pctEl) pctEl.textContent = pct + '%';
        const hint = $('guideBusyHint');
        if (hint && job && job.message) hint.textContent = job.message;
    }

    function hideBusy() {
        state.busy = false;
        const box = $('guideBusy');
        if (box) box.classList.add('hidden');
        const exit = $('btnExitGuide');
        if (exit) exit.disabled = false;
    }

    function runJob(jobId, boxId, onDone) {
        const box = $(boxId);
        if (box) box.innerHTML = '<div class="progress progress--thick"><div class="progress__bar" style="width:0%"></div></div>'
            + '<div class="muted fs-12 mt-6"></div>';
        const bar = box ? box.querySelector('.progress__bar') : null;
        const log = box ? box.querySelector('.fs-12') : null;
        DBM.watchJob(jobId, {
            onUpdate: (job) => {
                if (bar) bar.style.width = (job.percent || 0) + '%';
                if (log) log.textContent = job.message || '';
                updateBusy(job);
            },
            onDone: (job) => {
                if (bar) bar.style.width = '100%';
                updateBusy({ percent: 100, message: '完成，正在载入结果…' });
                Promise.resolve()
                    .then(() => onDone(job))
                    .then(hideBusy)
                    .catch((err) => { hideBusy(); DBM.error(err); });
            },
            onFail: (job) => {
                hideBusy();
                DBM.toast('任务失败：' + (job.message || ''), 'error', 9000);
            }
        });
    }

    function startSchemaDiff() {
        if (state.busy) { DBM.toast('正在处理中，请勿重复操作。', 'warn'); return Promise.resolve(null); }
        const guide = state.guide;
        if (!guide.baselineProfileId || !guide.targetProfileId) {
            DBM.toast('请先选择基准库与待升级库。', 'warn');
            return Promise.resolve(null);
        }
        showBusy('正在比对表结构…', '首次比对约 20–60 秒，请勿关闭页面或重复点击。');
        return DBM.post('/api/schema/diff', {
            oldProfileId: guide.baselineProfileId,
            newProfileId: guide.targetProfileId
        }).then((res) => {
            runJob(res.jobId, 'gJobBox', (job) => {
                const diffId = job.resultId;
                return patchGuide(guide.id, { schemaDiffId: diffId, stage: 'STRUCTURE' })
                    .then(() => { DBM.toast('结构比对完成', 'ok'); return refreshGuide(); });
            });
        }).catch((e) => { hideBusy(); DBM.error(e); });
    }

    function startDataDiff() {
        if (state.busy) { DBM.toast('正在处理中，请勿重复操作。', 'warn'); return Promise.resolve(null); }
        const guide = state.guide;
        if (!guide.baselineProfileId || !guide.targetProfileId) {
            DBM.toast('请先选择基准库与待升级库。', 'warn');
            return Promise.resolve(null);
        }
        showBusy('正在比对数据…', '数据量大时可能需要几分钟，请勿关闭页面或重复点击。');
        return DBM.post('/api/data/diff', {
            oldProfileId: guide.baselineProfileId,
            newProfileId: guide.targetProfileId,
            ignoreTimestampOnly: true
        }).then((res) => {
            runJob(res.jobId, 'gJobBox', (job) => {
                return patchGuide(guide.id, { dataDiffId: job.resultId, stage: 'DATA' })
                    .then(() => { DBM.toast('数据比对完成', 'ok'); return refreshGuide(); });
            });
        }).catch((e) => { hideBusy(); DBM.error(e); });
    }

    /* ======================================================================
     * 步骤 2：结构合并
     * ==================================================================== */

    function renderStructure() {
        const guide = state.guide;
        if (!guide.schemaDiffId) {
            $('stepBody').innerHTML =
                '<div class="guide-panel">'
                + '  <div class="guide-panel__title">开始结构比对</div>'
                + '  <div class="muted fs-12">以「' + esc(guide.baselineProfileName || guide.baselineProfileId || '-')
                + '」为基准（期望），比对「' + esc(guide.targetProfileName || guide.targetProfileId || '-')
                + '」的结构差异。</div>'
                + '  <div class="guide-actions">'
                + '    <button type="button" class="btn btn--primary" id="gBtnRunSchemaDiff"><i class="bi bi-diagram-3"></i> 开始结构比对</button>'
                + '    <span class="guide-actions__hint">比对只读采集两侧结构，不会写入任何数据库。</span>'
                + '  </div>'
                + '  <div id="gJobBox"></div>'
                + '</div>';
            $('gBtnRunSchemaDiff').addEventListener('click', () => startSchemaDiff());
            return;
        }

        $('stepBody').innerHTML = '<div class="card" style="padding:14px 16px">' + DBM.skeleton('detail') + '</div>';
        DBM.get('/api/schema/diff/' + encodeURIComponent(guide.schemaDiffId)).then((diff) => {
            state.schemaDiff = diff;
            renderStructureDiff(diff);
        }).catch(DBM.error);
    }

    function changedSchemaTables(diff) {
        return (diff.tables || []).filter((t) => t.change && t.change !== 'UNCHANGED');
    }

    // 首次进入该结构比对时初始化选择状态：默认把「待升级库多出」（ADDED）的对象放进忽略清单
    function initSchemaSelection(diff) {
        if (state.schemaInitFor === diff.id) return;
        state.schemaInitFor = diff.id;
        state.schemaIgnored = new Set();
        state.schemaTables = new Map();
        state.schemaTab = 'diff';
        state.schemaSearch = '';
        changedSchemaTables(diff).forEach((t) => {
            const extra = t.change === 'ADDED';
            if (extra) state.schemaIgnored.add(t.key);
            state.schemaTables.set(t.key, false);
        });
        const saved = state.guide && state.guide.ignoredSchemaKeys;
        if (saved && saved.length) {
            state.schemaIgnored = new Set(saved);
            state.schemaTables = new Map();
            changedSchemaTables(diff).forEach((t) => state.schemaTables.set(t.key, false));
        }
    }

    function visibleSchemaTables(diff) {
        const q = (state.schemaSearch || '').trim().toLowerCase();
        const ignoredView = state.schemaTab === 'ignored';
        return changedSchemaTables(diff)
            .filter((t) => (ignoredView ? state.schemaIgnored.has(t.key) : !state.schemaIgnored.has(t.key)))
            .filter((t) => !q || String(t.key).toLowerCase().indexOf(q) >= 0)
            .sort((a, b) => String(a.key).localeCompare(String(b.key)));
    }

    let ignoredSyncTimer = null;
    function syncGuideIgnored() {
        const g = state.guide;
        if (!g || !g.id) return;
        clearTimeout(ignoredSyncTimer);
        ignoredSyncTimer = setTimeout(() => {
            const dataKeys = state.dataIgnoredKeys ? Array.from(state.dataIgnoredKeys) : [];
            DBM.post('/api/guide/' + encodeURIComponent(g.id) + '/ignored', {
                schemaKeys: Array.from(state.schemaIgnored),
                dataTableKeys: dataKeys
            }).catch(() => {});
        }, 300);
    }

    function setSchemaIgnored(keys, ignored) {
        (keys || []).forEach((key) => {
            if (ignored) {
                state.schemaIgnored.add(key);
                state.schemaTables.set(key, false);
            } else {
                state.schemaIgnored.delete(key);
                state.schemaTables.set(key, true);
            }
        });
        syncGuideIgnored();
    }

    function schemaSelectedKeys(diff) {
        return visibleSchemaTables(diff)
            .filter((t) => state.schemaTables.get(t.key) === true)
            .map((t) => t.key);
    }

    /* ------------------------------------------------------------ 列表分页 / 帮助 */

    const PAGE_SIZES = [10, 20, 50, 100];

    function paginate(list, sizeKey, pageKey) {
        const size = state[sizeKey] || 'all';
        const total = list.length;
        if (size === 'all') {
            state[pageKey] = 1;
            return { rows: list, total: total, page: 1, pages: 1, from: total ? 1 : 0, to: total };
        }
        const n = Math.max(1, parseInt(size, 10) || 10);
        const pages = Math.max(1, Math.ceil(total / n));
        const page = Math.min(Math.max(1, state[pageKey] || 1), pages);
        state[pageKey] = page;
        const start = (page - 1) * n;
        const rows = list.slice(start, start + n);
        return { rows: rows, total: total, page: page, pages: pages, from: total ? start + 1 : 0, to: start + rows.length };
    }

    function pagerHtml(sizeKey, containerId, pg) {
        // 数据合并步骤：按需求取消分页，全部数据由表格内部滚动展示。
        if (sizeKey === 'dataPageSize') return '';
        const size = state[sizeKey] || 'all';
        // 小数据集默认全量展示时，不渲染分页控件（避免在表尾多出一组控件显得割裂）
        if (String(size) === 'all' && pg.total <= 20) return '';
        const opts = PAGE_SIZES.map((n) => '<option value="' + n + '"'
            + (String(size) === String(n) ? ' selected' : '') + '>每页 ' + n + '</option>').join('')
            + '<option value="all"' + (size === 'all' ? ' selected' : '') + '>全部</option>';
        const info = (String(size) === 'all' || pg.pages <= 1)
            ? ('共 ' + pg.total + ' 条')
            : (pg.from + '–' + pg.to + ' / ' + pg.total);
        return '<div class="pager">'
            + '<select class="select pager__size" id="' + containerId + 'Size" title="每页显示数量">' + opts + '</select>'
            + '<span class="pager__info">' + info + '</span>'
            + '<button type="button" class="btn btn--xs btn--ghost" data-page="prev"' + (pg.page > 1 ? '' : ' disabled') + ' title="上一页"><i class="bi bi-chevron-left"></i></button>'
            + '<button type="button" class="btn btn--xs btn--ghost" data-page="next"' + (pg.page < pg.pages ? '' : ' disabled') + ' title="下一页"><i class="bi bi-chevron-right"></i></button>'
            + '</div>';
    }

    function bindPager(containerId, sizeKey, pageKey, rerender) {
        const box = $(containerId);
        if (!box) return;
        box.addEventListener('click', (event) => {
            const btn = event.target.closest('[data-page]');
            if (!btn || btn.disabled) return;
            const cur = state[pageKey] || 1;
            state[pageKey] = btn.getAttribute('data-page') === 'next' ? cur + 1 : Math.max(1, cur - 1);
            rerender();
        });
        box.addEventListener('change', (event) => {
            if (event.target.id !== containerId + 'Size') return;
            state[sizeKey] = event.target.value;
            state[pageKey] = 1;
            rerender();
        });
    }

    function openGuideHelp(topic) {
        const roleText = '<ul class="help-mini__list">'
            + '<li><b>基准库</b>（基准库）：期望状态的来源，只读采集，用来定义「应该改成什么样」。</li>'
            + '<li><b>待升级库</b>（旧库或副本）：本次要写入的目标；演练时选副本，正式执行时才指向正式旧库。</li>'
            + '<li><b>差异方向</b>：待升级库缺失 → 需创建；待升级库多出 → 需删除；定义不同 → 生成 ALTER。</li>'
            + '</ul>';
        const body = '<div class="help-mini">'
            + '<h4>角色与方向</h4>' + roleText
            + '<h4>「已忽略」是什么</h4>'
            + '<p>默认忽略「待升级库多出」的对象（净操作是删除，通常不属于本次升级要合并的内容）。可在「已忽略」页签里移出恢复；移出后若要真正 DROP，还需开启「允许删除对象」。</p>'
            + '<h4>筛选、分页与批量操作</h4>'
            + '<p>搜索只过滤当前页签；「全选 / 全不选」作用于当前搜索结果；右下角可选每页条数或「全部」。勾选后点「忽略已选 / 移出忽略」批量处理。</p>'
            + '<h4>执行 vs 仅保存脚本</h4>'
            + '<p>「仅生成并保存脚本」只生成、不执行，停留在本步骤；「在执行合并」= 先保存脚本，再在待升级库整体事务执行，任一条失败会全部回滚。</p>'
            + '<h4>正式交付</h4>'
            + '<p>演练验证通过后，在「导出脚本」步骤生成带操作步骤的正式脚本，交 DBA 在正式旧库执行。</p>'
            + '<div class="muted fs-11" style="margin-top:8px">完整说明见侧栏「使用说明」页。</div>'
            + '</div>';
        DBM.modal({
            title: '合并引导 · 使用帮助',
            icon: 'bi-question-circle',
            body: body,
            confirmText: '知道了'
        });
    }

    function renderStructureDiff(diff) {
        initSchemaSelection(diff);
        const guide = state.guide;
        const tables = changedSchemaTables(diff);
        const ignoredCount = tables.filter((t) => state.schemaIgnored.has(t.key)).length;
        const summary = diff.summary || {};
        const totalChanges = diff.totalChanges || summary.totalChanges || 0;
        const breaking = summary.breakingChanges || 0;

        $('stepBody').innerHTML =
            '<div class="guide-result">'
            + '  <div class="guide-result__row">'
            + '    <span class="guide-kpi">比对对象 <b>' + num(diff.tableCount || tables.length) + '</b></span>'
            + '    <span class="guide-kpi">差异 <b>' + num(totalChanges) + ' 处</b></span>'
            + '    <span class="guide-kpi">破坏性 <b>' + num(breaking) + '</b></span>'
            + '    <span class="badge badge--muted">' + esc(diff.oldProfileName || '基准') + ' → ' + esc(diff.newProfileName || '待升级') + '</span>'
            + (guide.schemaStatementCount
                ? '    <span class="guide-kpi">上次脚本 <b>' + num(guide.schemaStatementCount) + ' 条</b></span>'
                    + (guide.schemaExecuted ? '<span class="badge badge--ok">已在副本执行</span>' : '<span class="badge badge--muted">仅保存</span>')
                    + (guide.schemaScriptReady ? '<a class="link-download" href="/api/guide/' + esc(guide.id) + '/script/structure">下载</a>' : '')
                : '')
            + '  </div>'
            + '</div>'
            + '<div class="guide-panel">'
            + '  <div class="guide-tabs">'
            + '    <span class="guide-tabs__title">选择要合并的表</span>'
            + '      <div class="tabs tabs--card" id="gSchemaTabs">'
            + '        <button type="button" class="tab is-active" data-schema-tab="diff">差异清单 <span class="tab__count" id="gCntSchemaDiff">0</span></button>'
            + '        <button type="button" class="tab" data-schema-tab="ignored" title="默认忽略「待升级库多出」的对象，可在此查看并移出">已忽略 <span class="tab__count" id="gCntSchemaIgnored">0</span></button>'
            + '      </div>'
            + '  </div>'
            + '  <div class="guide-toolbar guide-toolbar--slim">'
            + '    <div class="guide-bulk">'
            + '      <button type="button" class="btn btn--xs btn--ghost" id="gBtnSchemaAll">全选</button>'
            + '      <button type="button" class="btn btn--xs btn--ghost" id="gBtnSchemaNone">全不选</button>'
            + '      <button type="button" class="btn btn--xs btn--ghost" id="gBtnSchemaIgnore"><i class="bi bi-slash-circle"></i> 忽略已选</button>'
            + '      <button type="button" class="btn btn--xs btn--ghost hidden" id="gBtnSchemaUnignore"><i class="bi bi-arrow-counterclockwise"></i> 移出忽略</button>'
            + '    </div>'
            + '    <div class="guide-toolbar__actions">'
            + '      <button type="button" class="btn btn--ghost guide-tool-btn" id="gBtnSchemaSave" title="仅生成并保存结构脚本，不执行；可先只保存，稍后再执行。"><i class="bi bi-download"></i> 仅生成并保存脚本</button>'
            + '      <button type="button" class="btn btn--primary guide-tool-btn" id="gBtnSchemaApply" title="先保存脚本，再在副本上整体事务执行（失败全部回滚）。"><i class="bi bi-play-circle"></i> 在待升级库执行结构合并</button>'
            + '    </div>'
            + '    <div class="guide-toolbar__right">'
            + '      <label class="switch switch--sm" title="待升级库多出的对象会生成 DROP"><input type="checkbox" id="gAllowDrops"><span class="switch__track"></span> 允许删除对象</label>'
            + '      <label class="switch switch--sm" title="索引 / 约束会先删除再重建"><input type="checkbox" id="gAllowBreaking" checked><span class="switch__track"></span> 允许破坏性变更</label>'
            + '      <input class="input input--sm guide-search" id="gSchemaSearch" type="search" placeholder="搜索表名 / 架构…" autocomplete="off">'
            + '      <button type="button" class="btn btn--xs btn--ghost guide-help" id="gSchemaHelp" title="本步骤帮助"><i class="bi bi-question-lg"></i></button>'
            + '    </div>'
            + '  </div>'
            + '  <div class="guide-tables guide-tables--task"><table><thead><tr><th style="width:28px"></th><th>表名</th><th>类型</th><th>差异</th><th>变更数</th><th>破坏性</th><th>操作</th></tr></thead>'
            + '<tbody id="gSchemaBody"><tr><td colspan="7">' + DBM.skeleton('table', 6) + '</td></tr></tbody></table></div>'
            + '  <div class="guide-tablefoot">'
            + '    <span class="guide-hint" id="gSchemaSelInfo">已选 0 张</span>'
            + '    <span id="gSchemaPager"></span>'
            + '  </div>'
            + '  <div id="gStructureResult"></div>'
            + '</div>'
            + '<div class="guide-actions guide-actions--next">'
            + '  <button type="button" class="btn btn--primary" id="gBtnToData">下一步：数据合并 <i class="bi bi-arrow-right"></i></button>'
            + '</div>';

        $('gSchemaTabs').addEventListener('click', (event) => {
            const tab = event.target.closest('[data-schema-tab]');
            if (!tab) return;
            state.schemaTab = tab.getAttribute('data-schema-tab');
            state.schemaPage = 1;
            refreshSchemaBody(diff);
        });
        $('gSchemaSearch').addEventListener('input', (event) => {
            state.schemaSearch = event.target.value || '';
            state.schemaPage = 1;
            refreshSchemaBody(diff);
        });
        bindPager('gSchemaPager', 'schemaPageSize', 'schemaPage', () => refreshSchemaBody(diff));
        $('gSchemaHelp').addEventListener('click', () => openGuideHelp('structure'));
        const body = $('gSchemaBody');
        body.addEventListener('change', (event) => {
            const cb = event.target.closest('.js-schema-table');
            if (!cb) return;
            state.schemaTables.set(cb.getAttribute('data-key'), cb.checked);
            refreshSchemaBody(diff);
        });
        body.addEventListener('click', (event) => {
            const detailBtn = event.target.closest('.js-schema-detail');
            if (detailBtn) {
                openSchemaDetail(diff, detailBtn.getAttribute('data-key'));
                return;
            }
            const unignoreBtn = event.target.closest('.js-schema-unignore');
            if (unignoreBtn) {
                setSchemaIgnored([unignoreBtn.getAttribute('data-key')], false);
                refreshSchemaBody(diff);
                DBM.toast('已移出忽略：' + unignoreBtn.getAttribute('data-key'), 'ok');
            }
        });
        $('gBtnSchemaAll').addEventListener('click', () => {
            visibleSchemaTables(diff).forEach((t) => state.schemaTables.set(t.key, true));
            refreshSchemaBody(diff);
        });
        $('gBtnSchemaNone').addEventListener('click', () => {
            visibleSchemaTables(diff).forEach((t) => state.schemaTables.set(t.key, false));
            refreshSchemaBody(diff);
        });
        $('gBtnSchemaIgnore').addEventListener('click', () => {
            const keys = schemaSelectedKeys(diff);
            if (!keys.length) { DBM.toast('请先勾选要忽略的对象。', 'warn'); return; }
            DBM.confirm({
                title: '把所选对象移入忽略',
                message: '将把 ' + keys.length + ' 个对象移入忽略列表；忽略后不参与脚本生成与合并，可在「已忽略」里移出。确认忽略吗？',
                confirmText: '确认忽略'
            }).then((ok) => {
                if (!ok) return;
                setSchemaIgnored(keys, true);
                refreshSchemaBody(diff);
                DBM.toast('已忽略 ' + keys.length + ' 个对象（可在「已忽略」里查看或移出）', 'ok');
            });
        });
        $('gBtnSchemaUnignore').addEventListener('click', () => {
            const keys = schemaSelectedKeys(diff);
            if (!keys.length) { DBM.toast('请先在「已忽略」里勾选要恢复的对象。', 'warn'); return; }
            setSchemaIgnored(keys, false);
            refreshSchemaBody(diff);
            DBM.toast('已移出忽略 ' + keys.length + ' 个对象', 'ok');
        });
        $('gBtnSchemaSave').addEventListener('click', () => submitStructure(diff, false));
        $('gBtnSchemaApply').addEventListener('click', () => {
            DBM.confirm({
                title: '确认在待升级库执行结构合并',
                message: '目标：' + (state.guide.targetProfileName || state.guide.targetDatabase)
                    + '。结构合并是整体事务，任一条失败会全部回滚。',
                tone: 'danger', confirmText: '确认执行'
            }).then((ok) => { if (ok) submitStructure(diff, true); });
        });
        $('gBtnToData').addEventListener('click', () => {
            if (!state.guide.schemaScriptReady && !state.guide.schemaExecuted) {
                DBM.toast('建议先生成结构合并脚本（或执行合并）再进入数据合并。', 'warn');
            }
            patchGuide(state.guide.id, { stage: 'DATA' }).then(() => refreshGuide()).catch(DBM.error);
        });

        refreshSchemaBody(diff);
        if (state.lastStructure) renderStructureResult(state.lastStructure);
    }

    function refreshSchemaBody(diff) {
        const body = $('gSchemaBody');
        if (!body) return;
        const ignoredView = state.schemaTab === 'ignored';
        const tables = changedSchemaTables(diff);
        const ignoredCount = tables.filter((t) => state.schemaIgnored.has(t.key)).length;
        const list = visibleSchemaTables(diff);
        const pg = paginate(list, 'schemaPageSize', 'schemaPage');

        body.innerHTML = pg.rows.length
            ? pg.rows.map((t) => {
                const ignored = state.schemaIgnored.has(t.key);
                const checked = state.schemaTables.get(t.key) === true;
                const changeClass = t.change === 'ADDED' ? 'badge--warn' : (t.change === 'REMOVED' ? 'badge--danger' : 'badge--muted');
                return '<tr data-key="' + esc(t.key) + '"' + (ignored ? ' class="is-dim"' : '') + '>'
                    + '<td style="width:28px"><input type="checkbox" class="js-schema-table" data-key="' + esc(t.key) + '"'
                    + (checked ? ' checked' : '') + '></td>'
                    + '<td class="mono">' + esc(t.key) + '</td>'
                    + '<td>' + esc(t.tableType || '-') + '</td>'
                    + '<td><span class="badge ' + changeClass + '">' + esc(CHANGE_LABEL[t.change] || t.change) + '</span></td>'
                    + '<td>' + num(t.changeCount) + '</td>'
                    + '<td>' + (t.hasBreakingChange ? '<span class="badge badge--danger">破坏性</span>' : '') + '</td>'
                    + '<td><button type="button" class="btn btn--xs btn--ghost js-schema-detail" data-key="' + esc(t.key) + '"><i class="bi bi-eye"></i> 查看差异</button>'
                    + (ignored
                        ? ' <button type="button" class="btn btn--xs btn--ghost js-schema-unignore" data-key="' + esc(t.key) + '"><i class="bi bi-arrow-counterclockwise"></i> 移出忽略</button>'
                        : '')
                    + '</td>'
                    + '</tr>';
            }).join('')
            : '<tr><td colspan="7"><div class="guide-empty">'
                + (ignoredView
                    ? '没有被忽略的对象。'
                    : (state.schemaSearch ? '没有匹配的表。'
                        : (tables.length ? '当前没有参与合并的对象：全部有差异的对象都在「已忽略」里，可切过去移出。'
                            : '结构没有差异，可直接进入数据合并。')))
                + '</div></td></tr>';

        $('gCntSchemaDiff').textContent = String(tables.length - ignoredCount);
        $('gCntSchemaIgnored').textContent = String(ignoredCount);
        document.querySelectorAll('#gSchemaTabs [data-schema-tab]').forEach((el) => {
            el.classList.toggle('is-active', el.getAttribute('data-schema-tab') === state.schemaTab);
        });
        $('gBtnSchemaIgnore').classList.toggle('hidden', ignoredView);
        $('gBtnSchemaUnignore').classList.toggle('hidden', !ignoredView);
        const selected = list.filter((t) => state.schemaTables.get(t.key) === true).length;
        $('gSchemaSelInfo').textContent = ignoredView ? '已选 ' + selected + ' 张（已忽略队列共 ' + ignoredCount + ' 张）' : '已选 ' + selected + ' 张 / 共 ' + (tables.length - ignoredCount) + ' 张（已忽略 ' + ignoredCount + ' 张）';
        const pager = $('gSchemaPager');
        if (pager) pager.innerHTML = pagerHtml('schemaPageSize', 'gSchemaPager', pg);
        const search = $('gSchemaSearch');
        if (search && search.value !== state.schemaSearch) search.value = state.schemaSearch;
    }

    function fieldChangesHtml(list) {
        const rows = (list || []).map((fc) => '<tr>'
            + '<td>' + esc(fc.label || fc.field) + '</td>'
            + '<td class="mono">' + esc(fc.oldValue === null || fc.oldValue === undefined || fc.oldValue === '' ? '—' : String(fc.oldValue)) + '</td>'
            + '<td class="mono">' + esc(fc.newValue === null || fc.newValue === undefined || fc.newValue === '' ? '—' : String(fc.newValue)) + '</td>'
            + '<td>' + (fc.breaking ? '<span class="badge badge--danger">破坏性</span>' : '') + '</td>'
            + '</tr>').join('');
        return rows
            ? '<table class="table table--dense field-changes"><thead><tr><th>属性</th><th>基准库（期望）</th><th>待升级库（当前）</th><th></th></tr></thead><tbody>' + rows + '</tbody></table>'
            : '<div class="muted fs-12">没有字段级差异。</div>';
    }

    function renderSchemaDetailHtml(table, detail) {
        const columns = (detail.columns || []).filter((c) => c.change && c.change !== 'UNCHANGED');
        const indexes = (detail.indexes || []).filter((i) => i.change && i.change !== 'UNCHANGED');
        const constraints = (detail.constraints || []).filter((c) => c.change && c.change !== 'UNCHANGED');
        const tableChanges = detail.tableChanges || [];

        let html = '<div class="guide-result"><div class="guide-result__row">'
            + '<span class="guide-kpi">整体变更 <b>' + esc(CHANGE_TEXT[table.change] || table.change || '-') + '</b></span>'
            + '<span class="guide-kpi">字段 <b>' + columns.length + '</b></span>'
            + '<span class="guide-kpi">索引 <b>' + indexes.length + '</b></span>'
            + '<span class="guide-kpi">约束 <b>' + constraints.length + '</b></span>'
            + '<span class="guide-kpi">基准库行数 <b>' + num(detail.oldRowCount == null ? 0 : detail.oldRowCount) + '</b></span>'
            + '<span class="guide-kpi">待升级库行数 <b>' + num(detail.newRowCount == null ? 0 : detail.newRowCount) + '</b></span>'
            + '</div></div>';

        html += '<div class="guide-panel"><div class="guide-panel__title">表属性</div>'
            + (tableChanges.length ? fieldChangesHtml(tableChanges) : '<div class="muted fs-12">无表属性差异（可能是整表新增或删除）。</div>')
            + '</div>';

        if (columns.length) {
            html += '<div class="guide-panel"><div class="guide-panel__title">字段差异（' + columns.length + '）</div>';
            columns.forEach((c) => {
                html += '<div class="guide-detail__item"><div class="guide-detail__head">'
                    + '<span class="mono">' + esc(c.name) + '</span>'
                    + '<span class="badge badge--muted">' + esc(CHANGE_TEXT[c.change] || c.change) + '</span>'
                    + '</div>' + fieldChangesHtml(c.fieldChanges) + '</div>';
            });
            html += '</div>';
        }
        if (indexes.length) {
            html += '<div class="guide-panel"><div class="guide-panel__title">索引差异（' + indexes.length + '）</div>';
            indexes.forEach((i) => {
                html += '<div class="guide-detail__item"><div class="guide-detail__head">'
                    + '<span class="mono">' + esc(i.name) + '</span>'
                    + '<span class="badge badge--muted">' + esc(CHANGE_TEXT[i.change] || i.change) + '</span>'
                    + '</div>' + fieldChangesHtml(i.fieldChanges) + '</div>';
            });
            html += '</div>';
        }
        if (constraints.length) {
            html += '<div class="guide-panel"><div class="guide-panel__title">约束差异（' + constraints.length + '）</div>';
            constraints.forEach((c) => {
                html += '<div class="guide-detail__item"><div class="guide-detail__head">'
                    + '<span class="mono">' + esc(c.name) + '</span>'
                    + '<span class="badge badge--muted">' + esc(c.type || '') + '</span>'
                    + '<span class="badge badge--muted">' + esc(CHANGE_TEXT[c.change] || c.change) + '</span>'
                    + '</div>' + fieldChangesHtml(c.fieldChanges) + '</div>';
            });
            html += '</div>';
        }
        return html;
    }

    function openSchemaDetail(diff, key) {
        const table = changedSchemaTables(diff).find((t) => t.key === key) || { key: key, change: 'MODIFIED' };
        const ignored = state.schemaIgnored.has(key);
        const holder = document.createElement('div');
        holder.innerHTML = DBM.skeleton('detail');
        DBM.modal({
            title: '查看差异 · ' + key,
            icon: 'bi-eye',
            size: 'modal--wide',
            body: holder,
            cancelText: '关闭',
            confirmText: ignored ? '移出忽略（恢复参与合并）' : '忽略此表',
            confirmClass: ignored ? 'btn--primary' : 'btn--ghost',
            onConfirm: (close) => {
                setSchemaIgnored([key], !ignored);
                refreshSchemaBody(diff);
                DBM.toast(ignored ? '已移出忽略：' + key : '已忽略：' + key + '（可在「已忽略」里移出）', 'ok');
                close();
                return false;
            }
        });
        DBM.get('/api/schema/diff/' + encodeURIComponent(diff.id) + '/table?key=' + encodeURIComponent(key))
            .then((detail) => { holder.innerHTML = renderSchemaDetailHtml(table, detail || {}); })
            .catch((e) => {
                holder.innerHTML = '<div class="alert alert--danger"><i class="bi bi-x-circle"></i><div>'
                    + esc(e.message) + '</div></div>';
            });
    }

    function schemaSelectionFromTable(diff) {
        return changedSchemaTables(diff)
            .filter((t) => !state.schemaIgnored.has(t.key))
            .filter((t) => state.schemaTables.get(t.key) === true)
            .map((t) => ({ tableKey: t.key }));
    }

    function submitStructure(diff, execute) {
        if (state.busy) { DBM.toast('正在处理中，请勿重复操作。', 'warn'); return; }
        const tables = schemaSelectionFromTable(diff);
        if (!tables.length) { DBM.toast('请先勾选要合并的表。', 'warn'); return; }
        const body = {
            schemaDiffId: diff.id,
            allowDrops: $('gAllowDrops').checked,
            allowBreaking: $('gAllowBreaking').checked,
            execute: !!execute,
            tableKeys: tables.map((t) => t.tableKey)
        };
        const btn = execute ? $('gBtnSchemaApply') : $('gBtnSchemaSave');
        setBusy(btn, true);
        showBusy(execute ? '正在执行结构合并…' : '正在生成结构脚本…',
            execute ? '结构合并整体事务执行中，任一条失败会全部回滚；请勿重复点击。' : '正在生成并保存结构脚本，请稍候…', true);
        const box = $('gStructureResult');
        if (box) box.innerHTML = '<div class="muted fs-12">' + (execute ? '正在执行结构合并…' : '正在生成脚本…') + '</div>';
        DBM.post('/api/guide/' + encodeURIComponent(state.guide.id) + '/structure', body)
            .then((res) => {
                state.lastStructure = res;
                state.guide = res.guide || state.guide;
                renderStructureResult(res);
                refreshGuide().then(() => {
                    if (state.lastStructure) renderStructureResult(state.lastStructure);
                }).catch(DBM.error);
                DBM.toast(execute ? '结构合并已完成' : '结构脚本已保存', 'ok');
            })
            .catch((e) => {
                if (box) box.innerHTML = '<div class="alert alert--danger"><i class="bi bi-x-circle"></i><div>' + esc(e.message) + '</div></div>';
                DBM.error(e);
            })
            .finally(() => { hideBusy(); setBusy(btn, false); });
    }

    function renderStructureResult(res) {
        const box = $('gStructureResult');
        if (!box || !res) return;
        const warnings = (res.warnings || []).slice(0, 5);
        box.innerHTML = '<div class="guide-result">'
            + '<div class="guide-result__row">'
            + '<span class="guide-kpi">语句 <b>' + num(res.statementCount) + '</b></span>'
            + '<span class="guide-kpi">高风险 <b>' + num(res.highRiskCount) + '</b></span>'
            + '<span class="badge ' + (res.executed ? 'badge--ok' : 'badge--muted') + '">'
            + (res.executed ? '已执行' : '仅保存脚本') + '</span>'
            + (res.downloadUrl ? ' · <a href="' + esc(res.downloadUrl) + '">下载结构脚本</a>' : '')
            + '</div>'
            + (warnings.length ? '<div class="muted fs-12">' + warnings.map(esc).join('<br>') + '</div>' : '')
            + '</div>';
    }

    /* ======================================================================
     * 步骤 3：数据合并
     * ==================================================================== */

    function renderData() {
        const guide = state.guide;
        if (!guide.dataDiffId) {
            $('stepBody').innerHTML =
                '<div class="guide-panel">'
                + '  <div class="guide-panel__title">开始数据比对</div>'
                + '  <div class="muted fs-12">以「' + esc(guide.baselineProfileName || '-') + '」为基准（期望数据），'
                + '比对「' + esc(guide.targetProfileName || '-') + '」的数据差异。默认只同步待插入 / 待更新行；'
                + '仅创建/修改时间不同的表会自动忽略。</div>'
                + '  <div class="guide-actions">'
                + '    <button type="button" class="btn btn--primary" id="gBtnRunDataDiff"><i class="bi bi-table"></i> 开始数据比对</button>'
                + '    <button type="button" class="btn btn--ghost" id="gBtnSkipData">跳过数据合并（只导出结构）</button>'
                + '  </div>'
                + '  <div id="gJobBox"></div>'
                + '</div>';
            $('gBtnRunDataDiff').addEventListener('click', () => startDataDiff());
            $('gBtnSkipData').addEventListener('click', () => {
                patchGuide(guide.id, { stage: 'DONE' }).then(() => refreshGuide()).catch(DBM.error);
            });
            return;
        }

        $('stepBody').innerHTML = '<div class="card" style="padding:14px 16px">' + DBM.skeleton('detail') + '</div>';
        DBM.get('/api/data/diff/' + encodeURIComponent(guide.dataDiffId)).then((diff) => {
            state.dataDiff = diff;
            renderDataDiff(diff);
        }).catch(DBM.error);
    }

    function dataTablesOf(diff) {
        return (diff.tables || []).filter((t) => t.hasDiff);
    }

    /** 表名后的匹配方式标签；旧结果没有 matchMode 时返回空串，不显示。 */
    function matchBadge(t) {
        const mode = t && t.matchMode;
        if (mode === 'BUSINESS_KEY') {
            const cols = (t.matchColumns || []).filter(Boolean);
            const name = t.matchIndex ? String(t.matchIndex) : (cols.join(', ') || '业务唯一键');
            const title = cols.length
                ? '按唯一键 ' + cols.join(', ') + ' 配对'
                : '按唯一索引 ' + name + ' 配对';
            return ' <span class="match-badge match-badge--uk" title="' + esc(title) + '">' +
                '匹配：唯一键 ' + esc(name) + '</span>';
        }
        if (mode === 'PRIMARY_KEY') {
            return ' <span class="match-badge match-badge--pk" title="无可用业务唯一键，IDENTITY 主键重排可能误判">' +
                '匹配：主键</span>';
        }
        return '';
    }

    function initDataSelection(diff) {
        if (state.dataInitFor === diff.id) return;
        state.dataInitFor = diff.id;
        state.dataTables = new Map();
        state.dataTab = 'diff';
        state.dataSearch = '';
        dataTablesOf(diff).forEach((t) => state.dataTables.set(t.key, false));
        state.dataIgnoredKeys = new Set(dataTablesOf(diff).filter((t) => t.ignored).map((t) => t.key));
    }

    function visibleDataTables(diff) {
        const q = (state.dataSearch || '').trim().toLowerCase();
        const ignoredView = state.dataTab === 'ignored';
        return dataTablesOf(diff)
            .filter((t) => (ignoredView ? !!t.ignored : !t.ignored))
            .filter((t) => !q || String(t.key).toLowerCase().indexOf(q) >= 0)
            .sort((a, b) => String(a.key).localeCompare(String(b.key)));
    }

    // 只有删除差异的表：关闭「待删除行」时该表实际不会被同步任何内容
    function onlyDeletesDiff(t) {
        return (t.deleted || 0) > 0 && (t.inserted || 0) === 0 && (t.updated || 0) === 0;
    }

    function includeDeletesOn() {
        const el = $('gIncDeletes');
        return !!(el && el.checked);
    }

    function isSkippedByDeletes(t) {
        return onlyDeletesDiff(t) && !includeDeletesOn();
    }

    function dataDiffParts(t) {
        const parts = [];
        if (t.inserted) parts.push('+' + DBM.fmtNumber(t.inserted));
        if (t.updated) parts.push('~' + DBM.fmtNumber(t.updated));
        if (t.deleted) parts.push('-' + DBM.fmtNumber(t.deleted));
        return parts.join(' · ') || '-';
    }

    function renderDataDiff(diff) {
        initDataSelection(diff);
        const guide = state.guide;
        const all = dataTablesOf(diff);
        const ignoredCount = all.filter((t) => t.ignored).length;
        const pkCount = all.filter((t) => t.matchMode === 'PRIMARY_KEY').length;

        $('stepBody').innerHTML =
            '<div class="guide-result">'
            + '  <div class="guide-result__row">'
            + '    <span class="guide-kpi">比对表 <b>' + num(diff.tablesCompared) + '</b></span>'
            + '    <span class="guide-kpi">有差异 <b>' + num(diff.tablesWithDiff) + '</b></span>'
            + '    <span class="guide-kpi">待插入 <b>' + num(diff.totalInserted) + '</b></span>'
            + '    <span class="guide-kpi">待更新 <b>' + num(diff.totalUpdated) + '</b></span>'
            + '    <span class="guide-kpi" id="gKpiDeletes">待删除 <b>' + num(diff.totalDeleted) + '</b><small class="kpi-suffix hidden">仅显示</small></span>'
            + '    <span class="guide-kpi is-off" id="gKpiConflicts">冲突行 <b>0</b></span>'
            + (ignoredCount ? '    <span class="badge badge--muted">已忽略 ' + num(ignoredCount) + ' 张</span>' : '')
            + (guide.dataStatementCount
                ? '    <span class="badge ' + (guide.dataExecuted ? 'badge--ok' : 'badge--muted') + '">'
                    + (guide.dataExecuted ? '已执行 ' + num(guide.dataAffectedRows) + ' 行' : '已保存脚本 ' + num(guide.dataStatementCount) + ' 条') + '</span>'
                : '')
            + (guide.dataScriptReady ? ' · <a href="/api/guide/' + esc(guide.id) + '/script/data">下载数据脚本</a>' : '')
            + '  </div>'
            + '</div>'
            + (pkCount
                ? '<div class="match-hint">' + num(pkCount) + ' 张表无可用业务唯一键，按主键匹配；若副本主键被重排可能误判。重新比对可消除。</div>'
                : '')
            + '<div class="guide-panel">'
            + '  <div class="guide-tabs">'
            + '    <span class="guide-tabs__title">选择要合并的数据表</span>'
            + '      <div class="tabs tabs--card" id="gDataTabs">'
            + '        <button type="button" class="tab is-active" data-data-tab="diff">差异清单 <span class="tab__count" id="gCntDataDiff">0</span></button>'
            + '        <button type="button" class="tab" data-data-tab="ignored" title="忽略状态保存在该次数据比对结果里，可在此查看并移出">已忽略 <span class="tab__count" id="gCntDataIgnored">0</span></button>'
            + '      </div>'
            + '  </div>'
            + '  <div class="guide-toolbar guide-toolbar--slim">'
            + '    <div class="guide-bulk">'
            + '      <button type="button" class="btn btn--xs btn--ghost" id="gBtnDataAll">全选</button>'
            + '      <button type="button" class="btn btn--xs btn--ghost" id="gBtnDataNone">全不选</button>'
            + '      <button type="button" class="btn btn--xs btn--ghost" id="gBtnDataIgnore"><i class="bi bi-slash-circle"></i> 忽略已选</button>'
            + '      <button type="button" class="btn btn--xs btn--ghost hidden" id="gBtnDataUnignore"><i class="bi bi-arrow-counterclockwise"></i> 移出忽略</button>'
            + '      <button type="button" class="btn btn--xs btn--danger-text hidden" id="gBtnConflicts" title="查看并裁决唯一键冲突"><i class="bi bi-exclamation-triangle"></i> 唯一键冲突裁决 <span class="badge badge--warn" id="gConflictBtnCount">0 组</span></button>'
            + '    </div>'
            + '    <div class="guide-toolbar__actions">'
            + '      <button type="button" class="btn btn--ghost guide-tool-btn" id="gBtnDataSave" title="仅生成并保存数据脚本，不执行；可先只保存，稍后再执行。"><i class="bi bi-download"></i> 仅生成并保存脚本</button>'
            + '      <button type="button" class="btn btn--primary guide-tool-btn" id="gBtnDataApply" title="先保存脚本，再在副本上执行；默认整库单事务，任一表失败会回滚本次全部数据。"><i class="bi bi-play-circle"></i> 在待升级库执行数据合并</button>'
            + '    </div>'
            + '    <div class="guide-toolbar__right">'
            + '      <label class="switch switch--sm"><input type="checkbox" id="gIncInserts" checked><span class="switch__track"></span> 待插入行</label>'
            + '      <label class="switch switch--sm"><input type="checkbox" id="gIncUpdates" checked><span class="switch__track"></span> 待更新行</label>'
            + '      <label class="switch switch--sm" title="高风险：会删除待升级库中多出的行"><input type="checkbox" id="gIncDeletes"><span class="switch__track"></span> 待删除行</label>'
            + '      <label class="switch switch--sm" title="默认开启：任一张表失败会回滚本次全部数据"><input type="checkbox" id="gSingleTx" checked><span class="switch__track"></span> 整库单事务</label>'
            + '      <input class="input input--sm guide-search" id="gDataSearch" type="search" placeholder="搜索表名…" autocomplete="off">'
            + '      <button type="button" class="btn btn--xs btn--ghost guide-help" id="gDataHelp" title="本步骤帮助"><i class="bi bi-question-lg"></i></button>'
            + '    </div>'
            + '  </div>'
            + '  <div class="guide-tables guide-tables--task"><table><thead><tr><th style="width:28px"></th><th>表</th><th>主键</th><th>差异</th><th>行数</th><th>操作</th></tr></thead>'
            + '<tbody id="gDataBody"><tr><td colspan="6">' + DBM.skeleton('table', 6) + '</td></tr></tbody></table></div>'
            + '  <div class="guide-tablefoot">'
            + '    <span class="guide-hint" id="gDataSelInfo">已选 0 张</span>'
            + '    <span id="gDataPager"></span>'
            + '  </div>'
            + '  <div id="gDataResult"></div>'
            + '</div>'
            + '<div class="guide-actions guide-actions--next">'
            + '  <button type="button" class="btn btn--primary" id="gBtnToDone">下一步：导出脚本 <i class="bi bi-arrow-right"></i></button>'
            + '</div>';

        $('gDataTabs').addEventListener('click', (event) => {
            const tab = event.target.closest('[data-data-tab]');
            if (!tab) return;
            state.dataTab = tab.getAttribute('data-data-tab');
            state.dataPage = 1;
            refreshDataBody(diff);
        });
        $('gDataSearch').addEventListener('input', (event) => {
            state.dataSearch = event.target.value || '';
            state.dataPage = 1;
            refreshDataBody(diff);
        });
        bindPager('gDataPager', 'dataPageSize', 'dataPage', () => refreshDataBody(diff));
        $('gDataHelp').addEventListener('click', () => openGuideHelp('data'));
        const body = $('gDataBody');
        body.addEventListener('change', (event) => {
            const cb = event.target.closest('.js-data-table');
            if (!cb) return;
            state.dataTables.set(cb.getAttribute('data-key'), cb.checked);
            refreshDataBody(diff);
        });
        body.addEventListener('click', (event) => {
            const detailBtn = event.target.closest('.js-data-detail');
            if (detailBtn) {
                openDataDetail(diff, detailBtn.getAttribute('data-key'));
                return;
            }
            const unignoreBtn = event.target.closest('.js-data-unignore');
            if (unignoreBtn) {
                setDataIgnored([unignoreBtn.getAttribute('data-key')], false);
            }
        });
        $('gBtnDataAll').addEventListener('click', () => {
            visibleDataTables(diff).filter((t) => !isSkippedByDeletes(t)).forEach((t) => state.dataTables.set(t.key, true));
            refreshDataBody(diff);
        });
        $('gBtnDataNone').addEventListener('click', () => {
            visibleDataTables(diff).forEach((t) => state.dataTables.set(t.key, false));
            refreshDataBody(diff);
        });
        $('gBtnDataIgnore').addEventListener('click', () => {
            const keys = visibleDataTables(diff)
                .filter((t) => !t.ignored && state.dataTables.get(t.key) === true)
                .map((t) => t.key);
            if (!keys.length) { DBM.toast('请先勾选要忽略的数据表。', 'warn'); return; }
            DBM.confirm({
                title: '把所选数据表移入忽略',
                message: '将把 ' + keys.length + ' 张数据表移入忽略列表；忽略后不参与数据脚本生成与合并（数据比对页同样生效），可在「已忽略」里移出。确认忽略吗？',
                confirmText: '确认忽略'
            }).then((ok) => {
                if (!ok) return;
                setDataIgnored(keys, true);
            });
        });
        $('gBtnDataUnignore').addEventListener('click', () => {
            const keys = visibleDataTables(diff)
                .filter((t) => t.ignored && state.dataTables.get(t.key) === true)
                .map((t) => t.key);
            if (!keys.length) { DBM.toast('请先在「已忽略」里勾选要恢复的表。', 'warn'); return; }
            setDataIgnored(keys, false);
        });
        $('gBtnDataSave').addEventListener('click', () => submitData(diff, false));
        $('gIncDeletes').addEventListener('change', () => refreshDataBody(diff));
        $('gBtnDataApply').addEventListener('click', () => {
            DBM.confirm({
                title: '确认在待升级库执行数据合并',
                message: '目标：' + (state.guide.targetProfileName || state.guide.targetDatabase)
                    + '。默认只插入/更新，不删除行。',
                tone: 'danger', confirmText: '确认执行'
            }).then((ok) => { if (ok) submitData(diff, true); });
        });
        $('gBtnToDone').addEventListener('click', () => {
            patchGuide(state.guide.id, { stage: 'DONE' }).then(() => refreshGuide()).catch(DBM.error);
        });
        $('gBtnConflicts').addEventListener('click', () => openConflictsModal());

        refreshDataBody(diff);
        if (state.lastData) renderDataResult(state.lastData);
        loadConflicts();
    }

    // ---------------------------------------------------- 唯一键冲突裁决面板

    let conflictGroupsCache = [];
    let conflictViewCache = null;

    const CONFLICT_MODE_LABEL = {
        UPDATE_BY_UK: '按唯一键更新',
        REMAP_PK: '主键重映射'
    };

    const CONFLICT_PANEL_HTML =
        '<div id="gConflictPanel" class="gconf">'
        + '<div class="gconf-head">'
        + '  <span class="gconf-title">唯一键冲突裁决</span>'
        + '  <span class="badge badge--warn" id="gConflictBadge"></span>'
        + '</div>'
        + '<div class="gconf-hint" id="gConflictHint"></div>'
        + '<div class="gconf-tablewrap"><table class="gconf-table"><colgroup>'
        + '  <col style="width:19%"><col style="width:22%"><col style="width:8%"><col style="width:25%"><col style="width:14%"><col style="width:12%">'
        + '</colgroup><thead><tr>'
        + '  <th>表</th><th>唯一索引</th><th class="num">冲突行</th><th>样例键值</th><th>状态</th><th>操作</th>'
        + '</tr></thead><tbody id="gConflictBody"></tbody></table></div>'
        + '<div id="gConflictStale" class="gconf-stale"></div>'
        + '</div>';

    function loadConflicts() {
        if (!state.guide || !state.guide.id) return Promise.resolve();
        return DBM.get('/api/guide/' + encodeURIComponent(state.guide.id) + '/conflicts')
            .then((view) => applyConflictView(view))
            .catch(() => applyConflictView({ summary: {}, groups: [], staleDecisions: [] }));
    }

    /** 更新 KPI/按钮/执行守卫，并在裁决弹窗打开时重绘其内容。 */
    function applyConflictView(view) {
        conflictViewCache = view || { summary: {}, groups: [], staleDecisions: [] };
        const summary = conflictViewCache.summary || {};
        const groups = conflictViewCache.groups || [];
        const stale = conflictViewCache.staleDecisions || [];
        conflictGroupsCache = groups;
        const totalRows = summary.conflictRows
            || groups.reduce((sum, g) => sum + (g.conflictRows || 0), 0);
        const undecided = summary.undecidedGroups || 0;

        const kpi = $('gKpiConflicts');
        if (kpi) {
            kpi.querySelector('b').textContent = num(totalRows);
            kpi.classList.toggle('is-off', totalRows === 0);
            kpi.classList.toggle('is-warn', totalRows > 0 && undecided > 0);
        }
        const btn = $('gBtnConflicts');
        if (btn) {
            btn.classList.toggle('hidden', groups.length === 0 && stale.length === 0);
            btn.classList.toggle('is-alert', undecided > 0);
            const cnt = $('gConflictBtnCount');
            if (cnt) {
                cnt.textContent = groups.length + ' 组 / ' + num(totalRows) + ' 行';
                cnt.className = 'badge ' + (undecided > 0 ? 'badge--warn' : 'badge--success');
            }
        }
        updateConflictGuard(undecided);
        renderConflictsInto();
    }

    function renderConflictsInto() {
        const body = $('gConflictBody');
        if (!body) return; // 裁决弹窗未打开
        const view = conflictViewCache || {};
        const summary = view.summary || {};
        const groups = view.groups || [];
        const stale = view.staleDecisions || [];
        const undecided = summary.undecidedGroups || 0;
        const badge = $('gConflictBadge');
        if (badge) {
            badge.textContent = groups.length + ' 组 · '
                + (summary.conflictRows || 0).toLocaleString('zh-CN') + ' 行';
            badge.className = 'badge ' + (undecided > 0 ? 'badge--warn' : 'badge--success');
        }
        const hint = $('gConflictHint');
        if (hint) {
            hint.textContent = undecided > 0
                ? ('还有 ' + undecided + ' 组未裁决，执行合并会被阻止；可整组或逐行裁决。')
                : '全部冲突已裁决；脚本会把对应 INSERT 改写为更新或重映射。';
        }
        body.innerHTML = groups.map(conflictGroupRow).join('');
        bindConflictEvents();
        const staleEl = $('gConflictStale');
        if (staleEl) {
            staleEl.textContent = stale.length
                ? ('失效裁决 ' + stale.length + ' 条（本次比对找不到对应键值，需复核）：'
                    + stale.map((s) => s.table + ' / ' + s.indexName + ' / ' + s.keyValue).join('；'))
                : '';
        }
    }

    function openConflictsModal() {
        const view = conflictViewCache || {};
        const groups = view.groups || [];
        const stale = view.staleDecisions || [];
        if (groups.length === 0 && stale.length === 0) {
            DBM.toast('本次比对没有需要裁决的唯一键冲突。', 'ok');
            return;
        }
        DBM.modal({
            title: '唯一键冲突裁决',
            icon: 'bi-exclamation-triangle',
            size: 'modal--wide',
            body: '<div class="gconf-modal">' + CONFLICT_PANEL_HTML + '</div>',
            showFooter: false
        });
        renderConflictsInto();
    }

    function conflictGroupRow(group) {
        const keys = group.keys || [];
        const shown = keys.slice(0, 3);
        const rest = keys.length - shown.length;
        const keyHtml = shown.map((entry) => conflictKeyChip(entry)).join('')
            + (rest > 0 ? '<span class="gconf-key gconf-key--more">+' + rest + ' 键</span>' : '')
            + (group.remainingUndecidedRows > 0
                ? '<span class="gconf-key gconf-key--more">另 ' + group.remainingUndecidedRows + ' 行未取样</span>'
                : '');
        const modeLabel = esc(CONFLICT_MODE_LABEL[group.batchMode] || group.batchMode || '');
        const status = group.decided
            ? '<span class="badge badge--success">已裁决</span>'
                + (group.batchMode ? '<span class="gconf-sub" title="整组 · ' + modeLabel + '">整组 · ' + modeLabel + '</span>' : '')
            : '<span class="badge badge--warn">未裁决</span>'
                + '<span class="gconf-sub">' + (group.undecidedKeys || []).length + ' / ' + keys.length + ' 键</span>';
        return '<tr data-table="' + esc(group.table) + '" data-index="' + esc(group.indexName) + '">'
            + '<td class="mono">' + esc(group.table) + '</td>'
            + '<td class="gconf-index"><span class="mono">' + esc(group.indexName) + '</span>'
            + '<span class="gconf-cols">' + esc((group.columns || []).join(', ')) + '</span></td>'
            + '<td class="num">' + (group.conflictRows || 0).toLocaleString('zh-CN') + '</td>'
            + '<td><div class="gconf-keys">' + keyHtml + '</div></td>'
            + '<td><div class="gconf-status">' + status + '</div></td>'
            + '<td><div class="gconf-actions">'
            + '<button type="button" class="btn btn--xs" data-conflict-mode="UPDATE_BY_UK" data-batch="1">整组更新</button>'
            + '<button type="button" class="btn btn--xs" data-conflict-mode="REMAP_PK" data-batch="1">整组重映射</button>'
            + (keys.length ? '<button type="button" class="btn btn--xs btn--ghost" data-conflict-keys="1">逐行裁决</button>' : '')
            + (group.batchMode ? '<button type="button" class="btn btn--xs btn--ghost" data-conflict-clear="1">撤销整组</button>' : '')
            + '</div></td>'
            + '</tr>';
    }

    function conflictKeyChip(entry) {
        const key = entry.keyValue == null ? '（空）' : entry.keyValue;
        const decided = entry.mode
            ? '<span class="gconf-mode">' + esc(CONFLICT_MODE_LABEL[entry.mode] || entry.mode) + '</span>'
            : '';
        return '<span class="gconf-key" title="' + esc(entry.keyValue == null ? '' : entry.keyValue) + '">'
            + '<span class="gconf-keyvalue mono">' + esc(key) + '</span>' + decided + '</span>';
    }

    /** 逐行裁决弹窗：列出该组所有样例键值，可单键裁决/撤销。 */
    function openConflictKeys(table, indexName, group) {
        const keys = group.keys || [];
        const rows = keys.map((entry) => {
            const decided = entry.mode;
            const ops = decided
                ? '<button type="button" class="btn btn--xs btn--ghost" data-modal-clear="1" data-key-value="' + esc(entry.keyValue) + '">撤销</button>'
                : '<button type="button" class="btn btn--xs" data-modal-mode="UPDATE_BY_UK" data-key-value="' + esc(entry.keyValue) + '">按唯一键更新</button>'
                    + '<button type="button" class="btn btn--xs btn--ghost" data-modal-mode="REMAP_PK" data-key-value="' + esc(entry.keyValue) + '">主键重映射</button>';
            return '<tr><td class="mono" style="overflow-wrap:anywhere">' + esc(entry.keyValue) + '</td>'
                + '<td>' + (decided ? '<span class="badge badge--success">' + esc(CONFLICT_MODE_LABEL[entry.mode] || entry.mode) + '</span>' : '<span class="badge badge--warn">未裁决</span>') + '</td>'
                + '<td class="gconf-modal-ops">' + ops + '</td></tr>';
        }).join('');
        const html = '<div class="fs-12 muted" style="margin-bottom:6px">'
            + esc(table) + ' / ' + esc(indexName) + ' · 冲突 ' + (group.conflictRows || 0).toLocaleString('zh-CN')
            + ' 行；单键裁决优先于整组裁决。' + (group.remainingUndecidedRows > 0
                ? '另有 ' + group.remainingUndecidedRows + ' 行未取样，需整组裁决。' : '') + '</div>'
            + '<div class="table-wrap" style="max-height:52vh"><table class="table"><thead><tr>'
            + '<th>唯一键值</th><th style="width:130px">状态</th><th style="width:230px">操作</th></tr></thead>'
            + '<tbody>' + rows + '</tbody></table></div>';
        const dlg = DBM.modal({ title: '逐行裁决 · ' + table, size: 'modal--wide', body: html, showFooter: false });
        dlg.body.addEventListener('click', (event) => {
            const btn = event.target.closest('button');
            if (!btn) return;
            const keyValue = btn.getAttribute('data-key-value');
            if (btn.hasAttribute('data-modal-clear')) {
                clearConflict(table, indexName, keyValue).then(() => dlg.close());
                return;
            }
            const mode = btn.getAttribute('data-modal-mode');
            if (!mode) return;
            decideConflict(table, indexName, mode, keyValue, false).then(() => dlg.close());
        });
    }

    function updateConflictGuard(undecided) {
        const btn = $('gBtnDataApply');
        if (!btn) return;
        btn.disabled = undecided > 0;
        btn.title = undecided > 0
            ? ('还有 ' + undecided + ' 组唯一键冲突未裁决，处理后才能执行合并（可先「仅生成并保存脚本」）')
            : '先保存脚本，再在副本上执行；默认整库单事务，任一表失败会回滚本次全部数据。';
    }

    function decideConflict(table, indexName, mode, keyValue, batch) {
        const body = { table: table, indexName: indexName, mode: mode };
        if (batch) {
            body.batch = true;
        } else {
            body.keyValues = [keyValue];
        }
        return DBM.post('/api/guide/' + encodeURIComponent(state.guide.id) + '/conflicts/decide', body)
            .then((view) => {
                applyConflictView(view);
                DBM.toast(batch ? '已整组裁决：' + (CONFLICT_MODE_LABEL[mode] || mode)
                    : '已裁决该键值：' + (CONFLICT_MODE_LABEL[mode] || mode), 'ok');
            })
            .catch(DBM.error);
    }

    function clearConflict(table, indexName, keyValue) {
        const body = { table: table, indexName: indexName };
        if (keyValue != null) body.keyValue = keyValue;
        return DBM.post('/api/guide/' + encodeURIComponent(state.guide.id) + '/conflicts/clear', body)
            .then((view) => {
                applyConflictView(view);
                DBM.toast('已撤销裁决' + (view.removed ? '（' + view.removed + ' 条）' : ''), 'ok');
            })
            .catch(DBM.error);
    }

    function bindConflictEvents() {
        const body = $('gConflictBody');
        if (!body || body.dataset.bound === '1') return;
        body.dataset.bound = '1';
        body.addEventListener('click', (event) => {
            const btn = event.target.closest('button');
            if (!btn) return;
            const tr = btn.closest('tr');
            if (!tr) return;
            const table = tr.getAttribute('data-table');
            const indexName = tr.getAttribute('data-index');
            if (!table || !indexName) return;
            if (btn.hasAttribute('data-conflict-keys')) {
                const group = conflictGroupsCache.find((g) => g.table === table && g.indexName === indexName);
                if (group) openConflictKeys(table, indexName, group);
                return;
            }
            if (btn.hasAttribute('data-conflict-clear')) {
                clearConflict(table, indexName, btn.getAttribute('data-key-value'));
                return;
            }
            const mode = btn.getAttribute('data-conflict-mode');
            if (!mode) return;
            const keyValue = btn.getAttribute('data-key-value');
            decideConflict(table, indexName, mode, keyValue, btn.getAttribute('data-batch') === '1');
        });
    }

    function refreshDataBody(diff) {
        const body = $('gDataBody');
        if (!body) return;
        const ignoredView = state.dataTab === 'ignored';
        const all = dataTablesOf(diff);
        const ignoredCount = all.filter((t) => t.ignored).length;
        const list = visibleDataTables(diff);
        const pg = paginate(list, 'dataPageSize', 'dataPage');

        body.innerHTML = pg.rows.length
            ? pg.rows.map((t) => {
                const ignored = !!t.ignored;
                const skipped = !ignored && isSkippedByDeletes(t);
                const checked = !skipped && state.dataTables.get(t.key) === true;
                const total = (t.inserted || 0) + (t.updated || 0) + (t.deleted || 0);
                return '<tr data-key="' + esc(t.key) + '"' + (ignored ? ' class="is-dim"' : (skipped ? ' class="is-skip"' : '')) + '>'
                    + '<td style="width:28px"><input type="checkbox" class="js-data-table" data-key="' + esc(t.key) + '"'
                    + (checked ? ' checked' : '') + (skipped ? ' disabled' : '') + '></td>'
                    + '<td class="mono">' + esc(t.key) + matchBadge(t) + '</td>'
                    + '<td>' + (t.hasKey ? '主键' : '<span class="badge badge--warn">无主键</span>') + '</td>'
                    + '<td>' + esc(dataDiffParts(t))
                    + (skipped ? ' <span class="badge badge--muted" title="当前未开启「待删除行」同步，该表只显示删除差异，不会同步任何内容">未开启删除同步 · 仅显示</span>' : '')
                    + '</td>'
                    + '<td>' + num(total) + '</td>'
                    + '<td><button type="button" class="btn btn--xs btn--ghost js-data-detail" data-key="' + esc(t.key) + '"><i class="bi bi-eye"></i> 查看差异</button>'
                    + (ignored
                        ? ' <button type="button" class="btn btn--xs btn--ghost js-data-unignore" data-key="' + esc(t.key) + '"><i class="bi bi-arrow-counterclockwise"></i> 移出忽略</button>'
                        : '')
                    + '</td>'
                    + '</tr>';
            }).join('')
            : '<tr><td colspan="6"><div class="guide-empty">'
                + (ignoredView
                    ? '没有被忽略的数据表。'
                    : (state.dataSearch
                        ? '没有匹配的表。'
                        : (all.length ? '全部有差异的数据表都在「已忽略」里，可切过去移出。' : '没有需要合并的数据差异。')))
                + '</div></td></tr>';

        $('gCntDataDiff').textContent = String(all.length - ignoredCount);
        $('gCntDataIgnored').textContent = String(ignoredCount);
        document.querySelectorAll('#gDataTabs [data-data-tab]').forEach((el) => {
            el.classList.toggle('is-active', el.getAttribute('data-data-tab') === state.dataTab);
        });
        $('gBtnDataIgnore').classList.toggle('hidden', ignoredView);
        $('gBtnDataUnignore').classList.toggle('hidden', !ignoredView);
        const skippedTotal = all.filter((t) => !t.ignored && isSkippedByDeletes(t)).length;
        const selectableTotal = all.length - ignoredCount - skippedTotal;
        const visible = visibleDataTables(diff);
        const selectable = visible.filter((t) => !isSkippedByDeletes(t));
        const selected = selectable.filter((t) => state.dataTables.get(t.key) === true).length;
        $('gDataSelInfo').textContent = ignoredView
            ? '已选 ' + selected + ' 张（已忽略队列共 ' + ignoredCount + ' 张）'
            : '已选 ' + selected + ' 张 / 可同步 ' + selectableTotal + ' 张（已忽略 ' + ignoredCount + ' 张'
                + (skippedTotal ? ' · 删除同步未开启 ' + skippedTotal + ' 张' : '') + '）';
        const pager = $('gDataPager');
        if (pager) pager.innerHTML = pagerHtml('dataPageSize', 'gDataPager', pg);
        const kpi = $('gKpiDeletes');
        if (kpi) {
            const on = includeDeletesOn();
            kpi.classList.toggle('is-off', !on);
            const suffix = kpi.querySelector('.kpi-suffix');
            if (suffix) suffix.classList.toggle('hidden', on);
        }
        const search = $('gDataSearch');
        if (search && search.value !== state.dataSearch) search.value = state.dataSearch;
    }

    function reloadDataDiff() {
        const g = state.guide;
        return DBM.get('/api/data/diff/' + encodeURIComponent(g.dataDiffId)).then((diff) => {
            state.dataDiff = diff;
            renderDataDiff(diff);
        });
    }

    function setDataIgnored(keys, ignored) {
        if (!keys || !keys.length) return;
        const g = state.guide;
        const url = '/api/data/diff/' + encodeURIComponent(g.dataDiffId) + '/tables/' + (ignored ? 'ignore' : 'unignore');
        DBM.post(url, { tableKeys: keys }).then((res) => {
            keys.forEach((key) => state.dataTables.set(key, !ignored));
            if (!state.dataIgnoredKeys) state.dataIgnoredKeys = new Set();
            keys.forEach((key) => { if (ignored) state.dataIgnoredKeys.add(key); else state.dataIgnoredKeys.delete(key); });
            syncGuideIgnored();
            if (res && typeof res.ignoredTables === 'number') {
                // 以服务端返回为准，稍后重新拉取 diff 刷新
            }
            return reloadDataDiff();
        }).then(() => {
            DBM.toast(ignored ? '已忽略 ' + keys.length + ' 张表（数据比对页同样生效）' : '已移出忽略 ' + keys.length + ' 张表', 'ok');
        }).catch(DBM.error);
    }

    function dataRowsUrl(diffId, key, change, offset, limit) {
        return '/api/data/diff/' + encodeURIComponent(diffId) + '/rows?table=' + encodeURIComponent(key)
            + '&change=' + change
            + '&offset=' + (offset || 0)
            + '&limit=' + (limit || detailState.size);
    }

    function shortValue(v) {
        const s = (v === null || v === undefined) ? '' : String(v);
        return s.length > 60 ? s.slice(0, 60) + '…' : s;
    }

    function sampleColumns(list) {
        const cols = [];
        (list || []).forEach((r) => {
            Object.keys(r.newRow || {}).forEach((col) => { if (cols.indexOf(col) < 0) cols.push(col); });
            Object.keys(r.oldRow || {}).forEach((col) => { if (cols.indexOf(col) < 0) cols.push(col); });
        });
        if (!cols.length) ((list && list[0] && list[0].keyColumns) || []).forEach((col) => cols.push(col));
        return cols;
    }

    function estimatedWidth(list, cols) {
        // 预估列宽：表头长度决定可读下限，值长度决定上限；超宽时表格横向滚动。
        const widths = {};
        cols.forEach((col) => {
            let max = 8;
            list.forEach((r) => {
                [r.newRow, r.oldRow].forEach((row) => {
                    if (!row) return;
                    const v = row[col];
                    if (v !== null && v !== undefined) max = Math.max(max, Math.min(48, String(v).length));
                });
            });
            const byHeader = String(col || "").length * 8.2 + 18;
            widths[col] = Math.min(380, Math.max(92, Math.round(Math.max(byHeader, max * 7.4))));
        });
        return widths;
    }

    function charUnits(str) {
        let n = 0;
        const s = String(str === null || str === undefined ? '' : str);
        for (let i = 0; i < s.length; i++) {
            n += /[\u3000-\u9fff\uff00-\uffef]/.test(s.charAt(i)) ? 2 : 1;
        }
        return n;
    }

    function truncateUnits(str, limit) {
        const s = String(str === null || str === undefined ? '' : str);
        let n = 0;
        for (let i = 0; i < s.length; i++) {
            n += /[\u3000-\u9fff\uff00-\uffef]/.test(s.charAt(i)) ? 2 : 1;
            if (n > limit) return { text: s.slice(0, i) + '…', truncated: true };
        }
        return { text: s, truncated: false };
    }

    function cellValueHtml(fullText, extraClass, oldText) {
        const cut = truncateUnits(fullText, 50);
        let main = '<span class="cell-text">' + esc(cut.text) + '</span>';
        if (cut.truncated) {
            main += '<button type="button" class="cell-open js-cell-open" data-full="' + esc(String(fullText)) + '" title="查看完整值"><i class="bi bi-arrows-angle-expand"></i></button>';
        }
        let html = '<div class="cell-main" data-full="' + esc(String(fullText === null || fullText === undefined ? '' : fullText)) + '">' + main + '</div>';
        if (oldText !== null && oldText !== undefined && oldText !== '') {
            html += '<div class="cell-old">' + esc(truncateUnits(String(oldText), 50).text) + '</div>';
        }
        return '<td class="mono cell-one-line' + (extraClass || '') + '">' + html + '</td>';
    }

    // 渲染后再检查：被列宽截断（ellipsis）的单元格补一个「查看完整值」按钮
    function decorateTruncated(root) {
        if (!root || !root.querySelectorAll) return;
        root.querySelectorAll('.cell-main').forEach((main) => {
            if (main.querySelector('.cell-open')) return;
            const text = main.querySelector('.cell-text');
            if (!text) return;
            if (text.scrollWidth <= text.clientWidth + 1) return;
            const full = main.getAttribute('data-full');
            if (full === null || full === '') return;
            const btn = document.createElement('button');
            btn.type = 'button';
            btn.className = 'cell-open js-cell-open';
            btn.setAttribute('data-full', full);
            btn.title = '查看完整值';
            btn.innerHTML = '<i class="bi bi-arrows-angle-expand"></i>';
            main.appendChild(btn);
        });
    }

    const detailState = { data: null, page: { ins: 1, upd: 1, del: 1 }, totals: { ins: 0, upd: 0, del: 0 }, size: 20, diffId: null };
    let currentDetailTable = null;

    function diffPagerHtml(key, total) {
        const pages = Math.max(1, Math.ceil(total / detailState.size));
        const pg = Math.min(detailState.page[key] || 1, pages);
        if (total <= 0) return '';
        return '<div class="diff-pager">'
            + '<span class="muted">共 ' + num(total) + ' 条 · 每页 ' + detailState.size + ' 条</span>'
            + '<button type="button" class="btn btn--xs btn--ghost diff-page" data-block="' + key + '" data-page="' + (pg - 1) + '"' + (pg <= 1 ? ' disabled' : '') + '><i class="bi bi-chevron-left"></i></button>'
            + '<span class="diff-page-info">' + pg + ' / ' + pages + '</span>'
            + '<button type="button" class="btn btn--xs btn--ghost diff-page" data-block="' + key + '" data-page="' + (pg + 1) + '"' + (pg >= pages ? ' disabled' : '') + '><i class="bi bi-chevron-right"></i></button>'
            + '</div>';
    }

    function dataSampleTable(rows, key) {
        const all = rows || [];
        if (!all.length) return '';
        const list = all;
        const allCols = sampleColumns(list);
        const keyCols = (list[0] && list[0].keyColumns) || [];
        // 主键列已经单独展示，字段列里不再重复主键，避免「主键」「PK」两列同值
        const cols = allCols.filter((c) => keyCols.indexOf(c) < 0);
        const widths = estimatedWidth(list, cols);
        const changedCols = {};
        list.forEach((r) => { (r.changes || []).forEach((ch) => { changedCols[ch.column] = true; }); });
        const colgroup = '<colgroup><col style="width:34px"><col style="width:150px">'
            + cols.map((col) => '<col style="width:' + widths[col] + 'px">').join('') + '</colgroup>';
        const head = '<tr><th>#</th><th>主键</th>'
            + cols.map((col) => '<th' + (changedCols[col] ? ' class="th-changed"' : '') + '>' + esc(col) + '</th>').join('') + '</tr>';
        const body = list.map((r, i) => {
            const changed = {};
            (r.changes || []).forEach((ch) => { changed[ch.column] = true; });
            const keyText = (r.keyValues || []).join(' / ') || '—';
            const keyCell = cellValueHtml(keyText, '', null);
            const cells = cols.map((col) => {
                const isChanged = !!changed[col];
                const oldVal = r.oldRow ? r.oldRow[col] : null;
                const newVal = r.newRow ? r.newRow[col] : null;
                const shown = (newVal !== null && newVal !== undefined) ? newVal : oldVal;
                const text = (shown === null || shown === undefined) ? '' : String(shown);
                const oldShown = (isChanged && r.change !== 'INSERT' && oldVal !== null && oldVal !== undefined) ? String(oldVal) : null;
                if (text === '') {
                    return cellValueHtml('', isChanged ? ' diff-cell' : '', oldShown);
                }
                return cellValueHtml(text, isChanged ? ' diff-cell' : '', oldShown);
            }).join('');
            return '<tr class="' + (Object.keys(changed).length ? 'diff-row' : '') + '"><td>' + (i + 1) + '</td>' + keyCell + cells + '</tr>';
        }).join('');
        const tableHtml = '<div class="table-wrap diff-sample-wrap"><table class="table table--dense diff-sample">' + colgroup + '<thead>' + head + '</thead><tbody>' + body + '</tbody></table></div>';
        return tableHtml + (key ? diffPagerHtml(key, (detailState.totals && detailState.totals[key]) || all.length) : '');
    }

    function renderDataDetailHtml(table, ins, upd, del) {
        const cols = (table.updatedColumns || []);
        let html = '<div class="guide-result"><div class="guide-result__row">'
            + '<span class="guide-kpi">主键 <b>' + ((table.keyColumns || []).join(' / ') || (table.hasKey ? '有' : '无（全行匹配）')) + '</b></span>'
            + '<span class="guide-kpi">待插入 <b>' + num(table.inserted) + '</b></span>'
            + '<span class="guide-kpi">待更新 <b>' + num(table.updated) + '</b></span>'
            + '<span class="guide-kpi">待删除 <b>' + num(table.deleted) + '</b>' + (includeDeletesOn() ? '' : '<small class="kpi-suffix">仅显示</small>') + '</span>'
            + '<span class="guide-kpi">未变化 <b>' + num(table.unchanged) + '</b></span>'
            + '</div>'
            + (cols.length
                ? '<div class="guide-result__row muted fs-12">发生变化的列：' + cols.slice(0, 12).map((c) => '<span class="mono">' + esc(c) + '</span>').join('、')
                    + (cols.length > 12 ? ' 等 ' + cols.length + ' 列' : '') + '（表格中高亮显示，灰色小字为该行旧值）</div>'
                : '')
            + '</div>';

        const section = (title, rows, key) => {
            const list = (rows && rows.rows) || [];
            const total = (rows && typeof rows.total === 'number') ? rows.total : list.length;
            if (key) detailState.totals[key] = total;
            if (!list.length) return '';
            const change = key === 'ins' ? 'INSERT' : (key === 'upd' ? 'UPDATE' : 'DELETE');
            const exportUrl = '/api/data/diff/' + encodeURIComponent(detailState.diffId) + '/rows.csv?table='
                + encodeURIComponent(currentDetailTable.key) + '&change=' + change;
            return '<div class="guide-panel"><div class="guide-panel__title">' + title + '（共 ' + num(total) + ' 条）'
                + '<a class="btn btn--xs btn--ghost diff-export" href="' + exportUrl + '" download><i class="bi bi-download"></i> 导出全部</a>'
                + '</div>' + dataSampleTable(list, key) + '</div>';
        };

        detailState.data = { ins: ins, upd: upd, del: del };
        html += section('待插入行', ins, 'ins');
        html += section('待更新行', upd, 'upd');
        html += section('待删除行' + (includeDeletesOn() ? '' : '（仅展示 · 未开启同步）'), del, 'del');
        html += '<div class="muted fs-12">以下为该类变更行（每页 ' + detailState.size + ' 条，可翻页；展示该表全部字段）；高亮单元格表示该字段有差异，灰色小字为旧值。忽略该表后不参与脚本生成 / 同步 / 合并，可在「已忽略」里随时移出。</div>';
        return html;
    }

    function openDataDetail(diff, key) {
        const table = dataTablesOf(diff).find((t) => t.key === key) || { key: key };
        currentDetailTable = table;
        detailState.diffId = diff.id;
        detailState.page = { ins: 1, upd: 1, del: 1 };
        detailState.totals = { ins: 0, upd: 0, del: 0 };
        const ignored = !!table.ignored;
        const holder = document.createElement('div');
        holder.innerHTML = DBM.skeleton('detail');
        DBM.modal({
            title: '查看差异 · ' + key,
            icon: 'bi-table',
            size: 'modal--wide',
            body: holder,
            cancelText: '关闭',
            confirmText: ignored ? '移出忽略（恢复参与合并）' : '忽略此表',
            confirmClass: ignored ? 'btn--primary' : 'btn--ghost',
            onConfirm: (close) => {
                setDataIgnored([key], !ignored);
                close();
                return false;
            }
        });
        Promise.all([
            DBM.get(dataRowsUrl(diff.id, key, 'INSERT', 0, detailState.size)),
            DBM.get(dataRowsUrl(diff.id, key, 'UPDATE', 0, detailState.size)),
            DBM.get(dataRowsUrl(diff.id, key, 'DELETE', 0, detailState.size))
        ]).then((res) => {
            holder.innerHTML = renderDataDetailHtml(table, res[0], res[1], res[2]);
            decorateTruncated(holder);
        }).catch((e) => {
            holder.innerHTML = '<div class="alert alert--danger"><i class="bi bi-x-circle"></i><div>' + esc(e.message) + '</div></div>';
        });
    }

    function dataSelectionFromTable(diff) {
        return dataTablesOf(diff)
            .filter((t) => !t.ignored && !isSkippedByDeletes(t) && state.dataTables.get(t.key) === true)
            .map((t) => t.key);
    }

    function submitData(diff, execute) {
        if (state.busy) { DBM.toast('正在处理中，请勿重复操作。', 'warn'); return; }
        const keys = dataSelectionFromTable(diff);
        if (!keys.length) { DBM.toast('请先勾选要合并的数据表。', 'warn'); return; }
        if (!$('gIncInserts').checked && !$('gIncUpdates').checked && !$('gIncDeletes').checked) {
            DBM.toast('请至少勾选一种同步类型（待插入 / 待更新 / 待删除）。', 'warn');
            return;
        }
        const body = {
            dataDiffId: diff.id,
            execute: !!execute,
            tableKeys: keys,
            includeInserts: $('gIncInserts').checked,
            includeUpdates: $('gIncUpdates').checked,
            includeDeletes: $('gIncDeletes').checked,
            singleTransaction: $('gSingleTx').checked
        };
        if (!execute) {
            postData(body, false);
            return;
        }
        const preBtn = $('gBtnDataApply');
        if (!$('gIncInserts').checked) {
            // 没勾「待插入」时不会插入新行，唯一键预检没有意义。
            postData(body, true);
            return;
        }
        setBusy(preBtn, true);
        DBM.post('/api/guide/' + encodeURIComponent(state.guide.id) + '/precheck-data', body)
            .then((pre) => {
                setBusy(preBtn, false);
                const remaining = (pre && pre.conflicts) ? pre.conflicts.length : 0;
                const decidedRows = (pre && Number(pre.decidedRows || 0)) || 0;
                if (!pre || (!remaining && !decidedRows)) {
                    if (pre && pre.truncated) {
                        DBM.toast('唯一键预检只覆盖了部分表（' + num(pre.checkedTables) + '/' + num(pre.candidateTables) + ' 张），仍可能有冲突。', 'warn', 8000);
                    }
                    postData(body, true);
                    return;
                }
                DBM.precheckConflict({
                    pre: pre,
                    confirmText: remaining ? '仍然继续执行' : '继续执行',
                    intro: '以下表的待插入行，其唯一键值在待升级库中已存在（数据比对按主键匹配，无法在比对阶段发现）：'
                }).then((ok) => {
                    if (ok) {
                        if (remaining) {
                            body.ignoreUniqueConflicts = true;
                        }
                        postData(body, true);
                    }
                });
            })
            .catch((e) => {
                setBusy(preBtn, false);
                DBM.toast('唯一键预检未完成：' + e.message + '；继续执行仍可能遇到唯一键冲突。', 'warn', 8000);
                postData(body, true);
            });
    }

    function postData(body, execute) {
        const btn = execute ? $('gBtnDataApply') : $('gBtnDataSave');
        setBusy(btn, true);
        showBusy(execute ? '正在执行数据合并…' : '正在生成数据脚本…',
            execute ? '数据合并执行中；' + (body.singleTransaction ? '整库单事务，任一表失败会回滚本次全部数据' : '按表提交，失败的表会单独回滚') + '；请勿重复点击。'
                : '正在生成并保存数据脚本，请稍候…', true);
        const box = $('gDataResult');
        if (box) box.innerHTML = '<div class="muted fs-12">' + (execute ? '正在执行数据合并…' : '正在生成脚本…') + '</div>';
        DBM.post('/api/guide/' + encodeURIComponent(state.guide.id) + '/data', body)
            .then((res) => {
                state.lastData = res;
                state.guide = res.guide || state.guide;
                renderDataResult(res);
                refreshGuide().then(() => {
                    if (state.lastData) renderDataResult(state.lastData);
                }).catch(DBM.error);
                DBM.toast(execute ? '数据合并已完成' : '数据脚本已保存', 'ok');
            })
            .catch((e) => {
                if (box) box.innerHTML = '<div class="alert alert--danger"><i class="bi bi-x-circle"></i><div>' + esc(e.message) + '</div></div>';
                DBM.error(e);
            })
            .finally(() => { hideBusy(); setBusy(btn, false); });
    }

    function renderDataResult(res) {
        const box = $('gDataResult');
        if (!box || !res) return;
        box.innerHTML = '<div class="guide-result">'
            + '<div class="guide-result__row">'
            + '<span class="guide-kpi">语句 <b>' + num(res.statementCount) + '</b></span>'
            + (res.executed ? '<span class="guide-kpi">影响行 <b>' + num(res.affectedRows) + '</b></span>' : '')
            + '<span class="badge ' + (res.executed ? 'badge--ok' : 'badge--muted') + '">'
            + (res.executed ? '已执行' : '仅保存脚本') + '</span>'
            + (res.downloadUrl ? ' · <a href="' + esc(res.downloadUrl) + '">下载数据脚本</a>' : '')
            + '</div>'
            + ((res.warnings || []).length ? '<div class="muted fs-12">' + esc((res.warnings || []).slice(0, 3).join('；')) + '</div>' : '')
            + '</div>';
    }

    /* ======================================================================
     * 步骤 4：整体导出
     * ==================================================================== */

    function renderDone() {
        const guide = state.guide;
        const defaultTarget = guide.finalTargetDatabase || guide.targetDatabase || '';
        $('stepBody').innerHTML =
            '<div class="guide-result">'
            + '  <div class="guide-result__row"><span class="guide-kpi">基准库 <b>' + esc(guide.baselineProfileName || guide.baselineDatabase || '-') + '</b></span>'
            + '    <span class="guide-kpi">待升级库 <b>' + esc(guide.targetProfileName || guide.targetDatabase || '-') + '</b></span></div>'
            + '  <div class="guide-result__row">结构合并：'
            + (guide.schemaScriptReady || guide.schemaExecuted
                ? '<b>' + num(guide.schemaStatementCount) + '</b> 条语句'
                    + (guide.schemaExecuted ? '（已在副本执行）' : '（仅脚本）')
                    + (guide.schemaScriptReady ? ' · <a href="/api/guide/' + esc(guide.id) + '/script/structure">下载</a>' : '')
                : '<span class="badge badge--warn">未生成脚本</span>')
            + '  </div>'
            + '  <div class="guide-result__row">数据合并：'
            + (guide.dataScriptReady || guide.dataExecuted
                ? '<b>' + num(guide.dataStatementCount) + '</b> 条语句'
                    + (guide.dataExecuted ? '（已执行 ' + num(guide.dataAffectedRows) + ' 行）' : '（仅脚本）')
                    + (guide.dataScriptReady ? ' · <a href="/api/guide/' + esc(guide.id) + '/script/data">下载</a>' : '')
                : '<span class="badge badge--warn">未生成脚本</span>')
            + '  </div>'
            + '</div>'
            + '<div class="guide-panel">'
            + '  <div class="guide-panel__title">导出整体合并脚本</div>'
            + '  <div class="guide-grid">'
            + '    <div class="guide-field"><label>目标数据库名称（正式旧库）</label>'
            + '      <input class="input input--mono" id="gFinalTargetDatabase" value="' + esc(defaultTarget) + '" placeholder="例如 ERP_OLD">'
            + '      <div class="muted">会写进脚本头部注释；勾选下方开关时还会生成 USE 语句。</div></div>'
            + '    <div class="guide-field"><label>选项</label>'
            + '      <label class="switch"><input type="checkbox" id="gUseDatabaseName"' + (guide.finalUseDatabaseName ? ' checked' : '') + '>'
            + '        <span class="switch__track"></span> 在脚本开头加 USE [目标库名];</label>'
            + '      <div class="muted">由 DBA 直接连到目标实例执行时更省事；如果由人工逐段执行可不勾。</div></div>'
            + '  </div>'
            + (guide.schemaScriptReady || guide.schemaExecuted ? '' :
                '  <div class="guide-field" id="gExtraStructField"><label>拼接历史结构合并脚本（本次只做了数据合并时使用，可选）</label>'
                + '    <select class="select" id="gExtraStructureSource"><option value="">不拼接（只导出数据脚本）</option></select></div>')
            + ((guide.dataScriptReady || guide.dataExecuted) ? '' :
                '  <div class="alert alert--warn" style="margin-top:10px"><i class="bi bi-exclamation-triangle"></i><div>数据合并脚本尚未生成：请先回到「数据合并」步骤，点击「仅生成并保存脚本」或「执行数据合并」，再回来合并最终脚本。</div></div>')
            + '  <div class="guide-actions">'
            + '    <button type="button" class="btn btn--primary" id="gBtnFinalize"><i class="bi bi-box-arrow-down"></i> 执行脚本合并</button>'
            + '    <button type="button" class="btn btn--ghost" id="gBtnFinish">完成</button>'
            + '    <span class="guide-actions__hint">合并结构与数据两段脚本（含中文步骤说明与外键保护语句），生成后在下方下载。</span>'
            + '  </div>'
            + '</div>'
            + '<div id="gFinalResult"></div>';

        const sources = $('gExtraStructureSource');
        if (sources) {
            DBM.get('/api/guide/structure-sources').then((list) => {
                const items = Array.isArray(list) ? list : [];
                sources.innerHTML = '<option value="">不拼接（只导出数据脚本）</option>' + items.map((s) =>
                    '<option value="' + esc(s.id) + '"' + (s.id === guide.extraStructureSourceId ? ' selected' : '') + '>'
                    + esc((s.createdAtText || '') + ' · ' + (s.label || s.id)) + '</option>').join('');
            }).catch(DBM.error);
        }

        $('gBtnFinalize').addEventListener('click', () => {
            const body = {
                targetDatabase: ($('gFinalTargetDatabase').value || '').trim() || null,
                useDatabaseName: $('gUseDatabaseName').checked
            };
            if (sources && sources.value) body.extraStructureSourceId = sources.value;
            const dataReady = !!(guide.dataScriptReady || guide.dataExecuted);
            const go = () => {
            setBusy($('gBtnFinalize'), true);
            DBM.post('/api/guide/' + encodeURIComponent(guide.id) + '/finalize', body)
                .then((res) => {
                    state.lastFinal = res;
                    state.guide = res.guide || state.guide;
                    renderFinalResult(res);
                    refreshGuide().then(() => { if (state.lastFinal) renderFinalResult(state.lastFinal); }).catch(DBM.error);
                    DBM.toast('最终合并脚本已生成', 'ok');
                })
                .catch(DBM.error)
                .finally(() => setBusy($('gBtnFinalize'), false));
            };
            if (dataReady) { go(); return; }
            DBM.confirm({
                title: '当前没有数据合并脚本',
                message: '数据步骤还没有生成/执行脚本，继续只会合并结构脚本（数据 0 条）。建议先回「数据合并」生成脚本后再来。仍要继续吗？',
                tone: 'warn', confirmText: '只合并结构脚本'
            }).then((ok) => { if (ok) go(); });
        });
        $('gBtnFinish').addEventListener('click', () => {
            patchGuide(guide.id, { stage: 'DONE' })
                .then(() => { DBM.toast('合并引导已完成', 'ok'); exitWizard(); loadGuides(); })
                .catch(DBM.error);
        });

        if (state.lastFinal) renderFinalResult(state.lastFinal);
    }

    function renderFinalResult(res) {
        const box = $('gFinalResult');
        if (!box) return;
        box.innerHTML = '<div class="guide-panel">'
            + '<div class="guide-panel__title">最终合并脚本 <span class="badge badge--ok" style="margin-left:8px">已生成</span></div>'
            + '<div class="guide-result">'
            + '<div class="guide-result__row">'
            + '<span class="guide-kpi">目标库 <b>' + esc(res.targetDatabase || '-') + '</b></span>'
            + '<span class="guide-kpi">结构 <b>' + num(res.structureStatements) + ' 条</b></span>'
            + '<span class="guide-kpi">数据 <b>' + num(res.dataStatements) + ' 条</b></span>'
            + '<span class="guide-kpi">大小 <b>' + esc(DBM.fmtBytes(res.bytes)) + '</b></span>'
            + (res.useDatabaseName ? '<span class="badge badge--brand">含 USE 语句</span>' : '')
            + '</div>'
            + '<div class="guide-actions">'
            + '<a class="btn btn--primary" href="' + esc(res.downloadUrl) + '"><i class="bi bi-download"></i> 下载最终合并脚本</a>'
            + '<span class="guide-actions__hint">交给 DBA 在正式旧库执行；执行前请先备份。</span>'
            + '</div>'
            + '</div>'
            + '</div>';
    }

    /* ------------------------------------------------------------------ 启动 */

    function bind() {
        const start = () => startGuide();
        if ($('btnStart')) $('btnStart').addEventListener('click', start);
        if ($('btnStartInline')) $('btnStartInline').addEventListener('click', start);
        if ($('btnPageHelp')) $('btnPageHelp').addEventListener('click', () => openGuideHelp('page'));
        if ($('btnRefresh')) $('btnRefresh').addEventListener('click', () => loadGuides().catch(DBM.error));
        if ($('btnExitGuide')) $('btnExitGuide').addEventListener('click', exitWizard);
    }

    function boot() {
        bind();
        renderModes();
        Promise.all([loadProfiles(), loadGuides()]).then(() => {
            // 深链：/guide?guide=<id> 直接打开某一条引导（便于从地址/历史继续）
            const id = new URLSearchParams(location.search).get('guide');
            if (id) openGuide(id);
        }).catch(DBM.error);
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', boot);
    } else {
        boot();
    }
    function showFullValue(text) {
        DBM.modal({ title: '完整值', body: '<pre class="diff-full mono">' + esc(text) + '</pre>' });
    }

    document.addEventListener('click', function (ev) {
        const pageBtn = ev.target.closest ? ev.target.closest('.diff-page') : null;
        if (pageBtn && detailState.data) {
            ev.preventDefault();
            const key = pageBtn.getAttribute('data-block');
            const pg = parseInt(pageBtn.getAttribute('data-page'), 10);
            if (key && pg >= 1 && detailState.diffId) {
                const change = key === 'ins' ? 'INSERT' : (key === 'upd' ? 'UPDATE' : 'DELETE');
                const offset = (pg - 1) * detailState.size;
                pageBtn.disabled = true;
                DBM.get(dataRowsUrl(detailState.diffId, currentDetailTable.key, change, offset, detailState.size)).then((res) => {
                    detailState.page[key] = pg;
                    detailState.data[key] = res;
                    detailState.totals[key] = res.total || 0;
                    const body = document.querySelector('.modal .modal__body');
                    if (body) {
                        body.innerHTML = renderDataDetailHtml(currentDetailTable, detailState.data.ins, detailState.data.upd, detailState.data.del);
                        decorateTruncated(body);
                    }
                }).catch(DBM.error);
            }
            return;
        }
        const btn = ev.target.closest ? ev.target.closest('.js-cell-open') : null;
        if (!btn) return;
        ev.preventDefault();
        showFullValue(btn.getAttribute('data-full') || '');
    });

})();

