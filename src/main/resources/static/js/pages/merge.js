/* 合并向导页面：准备 → 审阅并执行 → 导出正式合并脚本。 */
(function () {
    'use strict';

    const DBM = window.DBM;
    const $ = (id) => document.getElementById(id);
    const PAGE = window.PAGE || {};
    const profiles = Array.isArray(PAGE.profiles) ? PAGE.profiles : [];

    const state = {
        profiles,
        schemaDiffs: [],
        dataDiffs: [],
        run: null,
        token: null,
        ttlSeconds: 0,
        job: null,
        watcher: null
    };

    const STEP_STATUS = {
        PENDING: { label: '待执行', cls: 'badge--muted' },
        RUNNING: { label: '执行中', cls: 'badge--brand' },
        SUCCESS: { label: '已完成', cls: 'badge--soft-ok' },
        FAILED: { label: '失败', cls: 'badge--soft-danger' },
        SKIPPED: { label: '已跳过', cls: 'badge--soft-warn' }
    };
    const RUN_STATUS = {
        DRAFT: { label: '待执行', cls: 'badge--muted' },
        RUNNING: { label: '执行中', cls: 'badge--brand' },
        SUCCESS: { label: '成功', cls: 'badge--soft-ok' },
        FAILED: { label: '失败', cls: 'badge--soft-danger' },
        CANCELLED: { label: '已取消', cls: 'badge--soft-warn' }
    };

    function esc(value) {
        return DBM.escapeHtml(value == null ? '' : String(value));
    }

    function fmtTime(value) {
        if (!value) return '—';
        const text = String(value).replace('T', ' ');
        const match = text.match(/(\d{4}-\d{2}-\d{2})[ T](\d{2}:\d{2}:\d{2})/);
        return match ? match[1] + ' ' + match[2] : text;
    }

    function profileLabel(profile) {
        if (DBM.profileOptionLabel) return DBM.profileOptionLabel(profile);
        return profile.name || profile.id;
    }

    function findProfile(id) {
        return state.profiles.find((item) => item.id === id) || null;
    }

    // 合并演练只允许写到「旧库副本」：正式旧库（升级目标）不允许直接合并
    function mergeTargetProfiles() {
        return state.profiles.filter((item) => item.mergeTarget === true);
    }

    // ------------------------------------------------------------------ 初始化

    function fillProfileSelect() {
        const select = $('targetProfileId');
        const list = mergeTargetProfiles();
        if (!list.length) {
            select.innerHTML = '<option value="">（没有「旧库副本」连接：请先在「备份还原副本」生成副本，再到「连接管理」把副本类型设为旧库副本并绑定来源正式旧库）</option>';
            return;
        }
        select.innerHTML = list.map((profile) =>
            `<option value="${esc(profile.id)}">${esc(profileLabel(profile))}</option>`).join('');
        select.value = list[0].id;
    }

    // 导出脚本时自动写入的「正式执行目标」：由副本关联的来源正式旧库带出
    function formalTargetText(targetProfileId) {
        const target = state.profiles.find((item) => item.id === targetProfileId);
        if (!target) {
            return '';
        }
        const parent = target.parentProfileId
            ? state.profiles.find((item) => item.id === target.parentProfileId)
            : null;
        if (parent) {
            return (parent.database || parent.name) + '（正式旧库，由 DBA 执行；执行前请先备份）';
        }
        const old = state.profiles.find((item) => item.role === 'OLD');
        return old ? (old.database || old.name) + '（正式旧库，由 DBA 执行；执行前请先备份）' : '';
    }

    function diffLabel(item, kind) {
        const time = fmtTime(item.createdAt);
        if (kind === 'schema') {
            const changes = item.totalChanges == null ? 0 : item.totalChanges;
            return `${time} · ${item.oldProfileName || '?'} → ${item.newProfileName || '?'} · 差异 ${changes} 处`;
        }
        const rows = (item.totalInserted || 0) + (item.totalUpdated || 0) + (item.totalDeleted || 0);
        const tables = item.tablesWithDiff == null ? 0 : item.tablesWithDiff;
        return `${time} · ${item.oldProfileName || '?'} → ${item.newProfileName || '?'} · ${tables} 张表 / ${DBM.fmtNumber(rows)} 行`;
    }

    async function loadDiffs() {
        const [schemas, datas] = await Promise.all([
            DBM.get('/api/schema/diffs').catch(() => []),
            DBM.get('/api/data/diffs').catch(() => [])
        ]);
        state.schemaDiffs = Array.isArray(schemas) ? schemas : [];
        state.dataDiffs = Array.isArray(datas) ? datas : [];
        const schemaSelect = $('schemaDiffId');
        schemaSelect.innerHTML = '<option value="">（不使用结构比对）</option>'
            + state.schemaDiffs.map((item) =>
                `<option value="${esc(item.id)}">${esc(diffLabel(item, 'schema'))}</option>`).join('');
        const dataSelect = $('dataDiffId');
        dataSelect.innerHTML = '<option value="">（不使用数据比对）</option>'
            + state.dataDiffs.map((item) =>
                `<option value="${esc(item.id)}">${esc(diffLabel(item, 'data'))}</option>`).join('');
        if (state.schemaDiffs.length) {
            schemaSelect.value = state.schemaDiffs[0].id;
        }
        if (state.dataDiffs.length) {
            dataSelect.value = state.dataDiffs[0].id;
        }
        syncTargetFromDiff();
    }

    /** 选中的比对结果决定默认的待升级库（比对里的 new 侧）。 */
    function syncTargetFromDiff() {
        const schema = state.schemaDiffs.find((item) => item.id === $('schemaDiffId').value);
        const data = state.dataDiffs.find((item) => item.id === $('dataDiffId').value);
        const source = schema || data;
        if (!source) return;
        const targetId = source.newProfileId;
        const profile = findProfile(targetId);
        if (profile && profile.mergeTarget === true) {
            $('targetProfileId').value = profile.id;
        }
    }

    // ------------------------------------------------------------------ 准备

    async function prepare() {
        const schemaDiffId = $('schemaDiffId').value || null;
        const dataDiffId = $('dataDiffId').value || null;
        if (!schemaDiffId && !dataDiffId) {
            DBM.toast('请至少选择一个结构比对或数据比对结果。', 'warn');
            return;
        }
        const targetProfileId = $('targetProfileId').value;
        if (!targetProfileId) {
            DBM.toast('请选择待升级库的连接。', 'warn');
            return;
        }
        const button = $('btnPrepare');
        DBM.setBusy(button, true, '生成中…');
        try {
            const result = await DBM.post('/api/merge/prepare', {
                schemaDiffId: schemaDiffId,
                dataDiffId: dataDiffId,
                targetProfileId: targetProfileId,
                targetDatabase: $('targetDatabase').value.trim() || null,
                schemaSelection: schemaDiffId ? {
                    allowDrops: $('optAllowDrops').checked,
                    allowBreaking: $('optAllowBreaking').checked
                } : null,
                dataSelection: dataDiffId ? {
                    includeInserts: true,
                    includeUpdates: true,
                    includeDeletes: false,
                    singleTransaction: $('optDataSingleTx') ? $('optDataSingleTx').checked : false
                } : null
            });
            state.run = result.run;
            state.token = result.token;
            state.ttlSeconds = result.ttlSeconds;
            renderReview();
            $('reviewCard').classList.remove('hidden');
            $('resultCard').classList.add('hidden');
            $('reviewCard').scrollIntoView({ behavior: 'smooth', block: 'start' });
        } catch (error) {
            DBM.error(error);
        } finally {
            DBM.setBusy(button, false);
        }
    }

    function renderReview() {
        const run = state.run;
        $('reviewSub').textContent = run.title;
        $('reviewBadge').innerHTML = `<span class="badge ${RUN_STATUS[run.status] ? RUN_STATUS[run.status].cls : 'badge--muted'}">${RUN_STATUS[run.status] ? RUN_STATUS[run.status].label : run.status}</span>`;
        const alerts = [];
        alerts.push(`<div class="alert alert--info"><i class="bi bi-shield-check"></i><div class="alert__body">
            <div class="alert__title">写入位置：${esc(run.targetProfileName || '')} · 数据库 ${esc(run.targetDatabase || '')}</div>
            基准库（期望状态）是 ${esc(run.baselineProfileName || '—')}${run.baselineDatabase ? ' · ' + esc(run.baselineDatabase) : ''}，
            它全程只读；所有写入只发生在待升级库。结构合并整体回滚，数据合并${run.dataSingleTransaction ? '已勾选「整库单事务」：任一表失败将全部回滚。' : '按表独立提交。'}
            ${formalTargetText(run.targetProfileId) ? '<div class="fs-12 mt-8">导出脚本时自动写入的「正式执行目标」：<b>' + esc(formalTargetText(run.targetProfileId)) + '</b></div>' : ''}</div></div>`);
        if (run.warnings && run.warnings.length) {
            alerts.push(`<div class="alert alert--warn"><i class="bi bi-exclamation-triangle"></i><div class="alert__body">
                <div class="alert__title">注意事项 ${run.warnings.length} 条</div>
                <ul class="m-0" style="padding-left:18px">${run.warnings.map((item) => `<li>${esc(item)}</li>`).join('')}</ul>
            </div></div>`);
        }
        $('reviewAlerts').innerHTML = alerts.join('');

        $('reviewSteps').innerHTML = (run.steps || []).map((step) => {
            const meta = STEP_STATUS[step.status] || STEP_STATUS.PENDING;
            return `<div class="diff-item">
                <div class="diff-item__head">
                    <span class="badge badge--brand">步骤 ${esc(step.index)}</span>
                    <span class="fw-600">${esc(step.title)}</span>
                    <span class="badge ${meta.cls}">${meta.label}</span>
                    <span class="spacer"></span>
                    <span class="muted fs-12">${step.phase === 'SCHEMA' ? '结构' : '数据'} · ${DBM.fmtNumber(step.statementCount)} ${step.phase === 'SCHEMA' ? '条语句' : '行'}</span>
                </div>
                <div class="diff-item__body muted fs-12">${esc(step.description)}</div>
            </div>`;
        }).join('');

        $('reviewHint').textContent = `确认令牌 ${state.token ? '已生成' : '未生成'} · 有效 ${Math.max(0, Math.round((state.ttlSeconds || 0) / 60))} 分钟`;
        $('prepareHint').textContent = '已生成合并步骤，请在下方审阅。';
    }

    // ------------------------------------------------------------------ 执行

    async function executeRun() {
        const run = state.run;
        if (!run || !state.token) {
            DBM.toast('请先生成合并步骤。', 'warn');
            return;
        }
        const ok = await DBM.confirm({
            title: '确认在待升级库执行合并',
            message: `即将在 ${run.targetProfileName || ''} · 数据库 ${run.targetDatabase || ''} 上执行以下步骤：`,
            details: (run.steps || []).map((step) => `步骤 ${step.index}：${step.title}`),
            tone: 'danger',
            confirmText: '开始执行合并',
            requireTyping: run.targetDatabase,
            ackText: '我已确认目标库是副本 / 非正式库，并完成备份'
        });
        if (!ok) return;
        const button = $('btnExecute');
        DBM.setBusy(button, true, '执行中…');
        try {
            const result = await DBM.post('/api/merge/execute', { runId: run.id, token: state.token });
            watchJob(result.jobId);
        } catch (error) {
            DBM.error(error);
        } finally {
            DBM.setBusy(button, false);
        }
    }

    function watchJob(jobId) {
        $('jobCard').classList.remove('hidden');
        $('jobCard').scrollIntoView({ behavior: 'smooth', block: 'nearest' });
        setJobProgress(0, '准备执行…');
        if (state.watcher) {
            state.watcher.stop();
        }
        state.watcher = DBM.watchJob(jobId, {
            interval: 900,
            onUpdate(job) {
                const percent = typeof job.percent === 'number' && job.percent >= 0
                    ? job.percent
                    : (job.total > 0 ? Math.round((job.progress || 0) * 100 / job.total) : 0);
                setJobProgress(percent, job.message || '执行中…');
            },
            onDone() {
                $('jobCard').classList.add('hidden');
                DBM.toast('合并执行完成', 'ok');
                reloadRun().then(refreshHistory);
            },
            onFail(job) {
                $('jobCard').classList.add('hidden');
                DBM.toast('合并执行失败：' + (job.message || ''), 'error', 9000);
                reloadRun().then(refreshHistory);
            },
            onCancel() {
                $('jobCard').classList.add('hidden');
                DBM.toast('合并已取消', 'warn');
                reloadRun().then(refreshHistory);
            }
        });
    }

    function setJobProgress(percent, message) {
        const value = Math.max(0, Math.min(100, percent || 0));
        $('jobBar').style.width = value + '%';
        $('jobPct').textContent = value + '%';
        $('jobMessage').textContent = message;
    }

    async function reloadRun() {
        if (!state.run) return;
        try {
            state.run = await DBM.get('/api/merge/run/' + encodeURIComponent(state.run.id));
            state.token = null;
            renderReview();
            renderResult();
        } catch (error) {
            DBM.error(error);
        }
    }

    function renderResult() {
        const run = state.run;
        const meta = RUN_STATUS[run.status] || RUN_STATUS.DRAFT;
        $('resultBadge').innerHTML = `<span class="badge ${meta.cls}">${meta.label}</span>`;
        const alerts = [];
        if (run.status === 'SUCCESS') {
            const message = String(run.message || '').replace(/^合并完成[：:]\s*/, '');
            alerts.push(`<div class="alert alert--ok"><i class="bi bi-check-circle"></i><div class="alert__body">
                <div class="alert__title">合并完成${message ? '：' + esc(message) : ''}</div>
                建议马上回到「表结构比对 / 数据比对」，用同样的两个库再比对一次，确认差异已归零；
                用 WCS 等业务系统验证功能完整后，再用下方按钮导出正式脚本，交由 DBA 在正式旧库执行。</div></div>`);
        } else if (run.status === 'FAILED') {
            alerts.push(`<div class="alert alert--danger"><i class="bi bi-x-circle"></i><div class="alert__body">
                <div class="alert__title">合并失败</div>${esc(run.message || '')}
                <div class="fs-12 mt-8">结构合并是全部回滚的；数据合并会回滚失败的当张表。请修正问题后重新准备一次合并。</div></div></div>`);
        } else if (run.status === 'DRAFT') {
            alerts.push(`<div class="alert alert--info"><i class="bi bi-info-circle"></i><div class="alert__body">
                <div class="alert__title">等待执行</div>在上方点「在待升级库执行合并」；执行成功并通过业务系统验证后，才能导出正式脚本。</div></div>`);
        }
        // 导出按钮只在合并成功后出现：流程要求「先合并 → 业务验证 → 再导出正式脚本」
        $('btnExportDone').classList.toggle('hidden', run.status !== 'SUCCESS');
        $('resultAlert').innerHTML = alerts.join('');
        $('resultSteps').innerHTML = (run.steps || []).map((step) => {
            const metaStep = STEP_STATUS[step.status] || STEP_STATUS.PENDING;
            const detail = step.phase === 'SCHEMA'
                ? `语句 ${DBM.fmtNumber(step.statementCount)} 条`
                : `影响 ${DBM.fmtNumber(step.affectedRows)} 行`;
            return `<div class="diff-item">
                <div class="diff-item__head">
                    <span class="badge badge--brand">步骤 ${esc(step.index)}</span>
                    <span class="fw-600">${esc(step.title)}</span>
                    <span class="badge ${metaStep.cls}">${metaStep.label}</span>
                    <span class="spacer"></span>
                    <span class="muted fs-12">${detail} · ${DBM.fmtDuration(step.durationMs || 0)}</span>
                </div>
                <div class="diff-item__body muted fs-12">${esc(step.message || step.description)}</div>
            </div>`;
        }).join('');
        $('resultHint').innerHTML = [
            run.durationMs ? `共耗时 ${DBM.fmtDuration(run.durationMs)}` : '',
            run.status === 'SUCCESS'
                ? `<a href="javascript:void(0)" class="js-report" data-id="${esc(run.id)}"><i class="bi bi-file-earmark-text"></i> 下载演练报告</a>`
                : ''
        ].filter(Boolean).join(' · ');
        $('resultCard').classList.remove('hidden');
    }

    // ------------------------------------------------------------------ 报告

    /** 报告格式选择：默认 Markdown，也可选 HTML / Word，提示操作人员按需选择。 */
    function reportFormatModal(runId) {
        if (!runId) return;
        const modal = DBM.modal({
            title: '导出演练报告',
            icon: 'bi-file-earmark-text',
            size: 'wide',
            body: `
                <div class="alert alert--info"><i class="bi bi-info-circle"></i><div class="alert__body">
                    <div class="alert__title">默认使用 Markdown（.md）</div>
                    Markdown 便于归档、比对与再次编辑；如需给不做技术的同事看、或要打印签字，可选择 HTML 或 Word。
                </div></div>
                <div class="kv-list" style="margin-top:4px">
                    <div class="kv"><span class="kv__k">Markdown（默认）</span><span class="kv__v">.md，纯文本，适合归档与版本比对</span></div>
                    <div class="kv"><span class="kv__k">HTML</span><span class="kv__v">.html，浏览器直接打开，可打印或「另存为 PDF」</span></div>
                    <div class="kv"><span class="kv__k">Word 文档</span><span class="kv__v">.doc，可用 Word/WPS 打开后继续编辑、签字</span></div>
                </div>
                <div class="flex-row mt-16" style="gap:10px;flex-wrap:wrap">
                    <a class="btn btn--primary btn--sm js-report-format" data-id="${esc(runId)}" data-format="md" href="javascript:void(0)">
                        <i class="bi bi-download"></i> Markdown（默认）
                    </a>
                    <a class="btn btn--ghost btn--sm js-report-format" data-id="${esc(runId)}" data-format="html" href="javascript:void(0)">
                        <i class="bi bi-filetype-html"></i> HTML
                    </a>
                    <a class="btn btn--ghost btn--sm js-report-format" data-id="${esc(runId)}" data-format="doc" href="javascript:void(0)">
                        <i class="bi bi-file-earmark-word"></i> Word（.doc）
                    </a>
                </div>`,
            confirmText: '关闭',
            cancelText: '',
            showFooter: true
        });
        modal.element.querySelectorAll('.js-report-format').forEach((link) => {
            link.addEventListener('click', () => {
                const format = link.getAttribute('data-format');
                window.location.href = '/api/merge/run/' + encodeURIComponent(runId) + '/report?format=' + format;
            });
        });
    }

    // ------------------------------------------------------------------ 导出

    async function exportScript(event) {
        if (!state.run) return;
        if (state.run.status !== 'SUCCESS') {
            DBM.toast('请先在待升级库执行合并，验证通过后再导出正式脚本。', 'warn');
            return;
        }
        const button = (event && event.currentTarget) || null;
        if (button) DBM.setBusy(button, true, '生成中…');
        try {
            const result = await DBM.post('/api/merge/run/' + encodeURIComponent(state.run.id) + '/export', {});
            const run = state.run;
            const body = `
                <div class="alert alert--ok"><i class="bi bi-check-circle"></i><div class="alert__body">
                    <div class="alert__title">正式合并脚本已生成</div>
                    脚本与「在待升级库上执行的步骤」完全一致：包含步骤顺序、每步操作说明与执行后校验方式。
                </div></div>
                <div class="summary-grid mt-16">
                    <div class="summary-cell"><div class="summary-cell__label">目标库</div><div class="summary-cell__value">${esc(run.targetDatabase || '—')}</div></div>
                    <div class="summary-cell"><div class="summary-cell__label">文件行数</div><div class="summary-cell__value">${DBM.fmtNumber(result.lines)}</div></div>
                    <div class="summary-cell"><div class="summary-cell__label">语句数</div><div class="summary-cell__value">${DBM.fmtNumber(result.statementCount)}</div></div>
                    <div class="summary-cell"><div class="summary-cell__label">大小</div><div class="summary-cell__value">${DBM.fmtBytes(result.bytes)}</div></div>
                </div>
                <div class="flex-row mt-16" style="gap:12px;align-items:center;flex-wrap:wrap">
                    <button type="button" class="btn btn--ghost btn--sm js-report-modal" data-id="${esc(run.id)}">
                        <i class="bi bi-file-earmark-text"></i> 下载演练报告
                    </button>
                    <span class="muted fs-12">报告含演练步骤、结构/数据差异摘要、合并后复验与签字栏，建议随脚本一起归档。</span>
                </div>
                <div class="muted fs-12 mt-16">导出后可在「历史合并记录」里随时重新下载脚本或报告。</div>`;
            const modal = DBM.modal({
                title: '导出正式合并脚本',
                icon: 'bi-download',
                size: 'wide',
                body: body,
                confirmText: '下载 .sql',
                cancelText: '关闭',
                onConfirm() {
                    window.location.href = result.downloadUrl;
                }
            });
            modal.element.classList.add('modal--wide');
            modal.element.querySelectorAll('.js-report-modal').forEach((button) => {
                button.addEventListener('click', () => reportFormatModal(button.getAttribute('data-id')));
            });
        } catch (error) {
            DBM.error(error);
        } finally {
            if (button) DBM.setBusy(button, false);
        }
    }

    // ------------------------------------------------------------------ 历史

    async function refreshHistory() {
        try {
            const runs = await DBM.get('/api/merge/runs');
            renderHistory(Array.isArray(runs) ? runs : []);
        } catch (error) {
            // 历史加载失败不打断主流程
        }
    }

    /** 已勾选的合并记录 id（只有执行成功的记录才能被勾选）。 */
    function selectedRunIds() {
        return Array.from(document.querySelectorAll('#historyBody input.js-run-check:checked'))
            .map((el) => el.getAttribute('data-id'))
            .filter(Boolean);
    }

    // 「合并导出」按钮：把多次演练串成一份完整脚本（后端会校验同目标库/同基准库，且全部成功）
    function refreshCombinedButton() {
        const button = $('btnExportCombined');
        if (!button) return;
        const ids = selectedRunIds();
        button.classList.toggle('hidden', !document.querySelector('#historyBody input.js-run-check'));
        button.disabled = !ids.length;
        button.innerHTML = `<i class="bi bi-collection"></i> 合并导出脚本（已选 ${ids.length} 条）`;
    }

    // 「合并导出」按钮：把多次演练串成一份完整脚本，并落盘为可追溯的「批次记录」
    async function exportCombined() {
        const ids = selectedRunIds();
        if (!ids.length) {
            DBM.toast('请先勾选要合并导出的演练记录（只能选执行成功的记录）。', 'warn');
            return;
        }
        const button = $('btnExportCombined');
        if (button) DBM.setBusy(button, true, '生成中…');
        try {
            const result = await DBM.post('/api/merge/batches', { runIds: ids });
            DBM.toast('已生成合并导出批次 ' + result.batch.id + '（' + result.batch.segmentCount + ' 段，'
                + DBM.fmtNumber(result.batch.statementCount) + ' 条语句）', 'ok');
            refreshBatches();
            window.location.href = result.downloadUrl;
        } catch (error) {
            DBM.error(error);
        } finally {
            if (button) DBM.setBusy(button, false);
        }
    }

    // ------------------------------------------------------------------ 批次

    async function refreshBatches() {
        try {
            const list = await DBM.get('/api/merge/batches');
            renderBatches(Array.isArray(list) ? list : []);
        } catch (error) {
            // 批次列表加载失败不打断主流程
        }
    }

    function renderBatches(batches) {
        const body = $('batchBody');
        if (!body) return;
        if (!batches.length) {
            body.innerHTML = `<tr><td colspan="7"><div class="empty">
                <div class="empty__icon"><i class="bi bi-collection"></i></div>
                <div class="empty__title">还没有合并导出批次</div>
                <div class="empty__desc">在上方历史记录里勾选多次成功的演练，点「合并导出脚本」后会在这里留下批次记录，可再次下载。</div>
            </div></td></tr>`;
            return;
        }
        body.innerHTML = batches.map((batch) => `<tr>
            <td class="nowrap">${esc(fmtTime(batch.createdAt))}</td>
            <td class="ellipsis" title="${esc((batch.runIds || []).join('、'))}">${DBM.fmtNumber(batch.segmentCount)} 段</td>
            <td class="fs-12">${esc(batch.baselineLabel || '—')} → ${esc(batch.targetLabel || '—')}</td>
            <td class="fs-12">${esc(batch.formalTargetLabel || '—')}</td>
            <td class="num">${DBM.fmtNumber(batch.statementCount)}</td>
            <td class="num">${DBM.fmtBytes(batch.charCount || 0)}</td>
            <td class="text-right nowrap">
                <button class="btn btn--xs btn--ghost" data-action="download" data-id="${esc(batch.id)}"><i class="bi bi-download"></i> 下载</button>
                <button class="btn btn--xs btn--ghost" data-action="delete" data-id="${esc(batch.id)}"><i class="bi bi-trash"></i></button>
            </td>
        </tr>`).join('');
    }

    async function deleteBatch(id) {
        const ok = await DBM.confirm({
            title: '删除合并导出批次',
            message: '只删除本地保存的批次记录与脚本文件，不会影响任何数据库，也不会删除原始演练记录。',
            tone: 'warn',
            confirmText: '删除批次'
        });
        if (!ok) return;
        try {
            await DBM.post('/api/merge/batch/' + encodeURIComponent(id) + '/delete', {});
            DBM.toast('已删除合并导出批次', 'ok');
            refreshBatches();
        } catch (error) {
            DBM.error(error);
        }
    }

    function renderHistory(runs) {
        const body = $('historyBody');
        if (!runs.length) {
            body.innerHTML = `<tr><td colspan="9"><div class="empty">
                <div class="empty__icon"><i class="bi bi-list-check"></i></div>
                <div class="empty__title">还没有合并记录</div>
                <div class="empty__desc">选择比对结果并生成合并步骤后，这里会记录每一次演练。</div>
            </div></td></tr>`;
            refreshCombinedButton();
            return;
        }
        body.innerHTML = runs.map((run) => {
            const meta = RUN_STATUS[run.status] || RUN_STATUS.DRAFT;
            const selectable = run.status === 'SUCCESS';
            const actions = [`<button class="btn btn--xs btn--soft" data-action="open" data-id="${esc(run.id)}"><i class="bi bi-eye"></i> 查看</button>`,
                `<button class="btn btn--xs btn--ghost" data-action="export" data-id="${esc(run.id)}"><i class="bi bi-download"></i> 脚本</button>`,
                `<button class="btn btn--xs btn--ghost" data-action="report" data-id="${esc(run.id)}" title="下载演练报告"><i class="bi bi-file-earmark-text"></i> 报告</button>`];
            if (run.status !== 'RUNNING') {
                actions.push(`<button class="btn btn--xs btn--ghost" data-action="delete" data-id="${esc(run.id)}"><i class="bi bi-trash"></i></button>`);
            }
            return `<tr>
                <td class="text-center">
                    <input type="checkbox" class="js-run-check" data-id="${esc(run.id)}"
                           title="${selectable ? '勾选后可与其他成功记录合并导出成一份脚本' : '只有执行成功的记录才能合并导出'}"
                           ${selectable ? '' : 'disabled'}>
                </td>
                <td class="nowrap">${esc(fmtTime(run.createdAt))}</td>
                <td class="ellipsis" title="${esc(run.title)}">${esc(run.title)}</td>
                <td class="fs-12">${esc(run.baselineDatabase || '—')} → ${esc(run.targetDatabase || '—')}</td>
                <td class="num">${DBM.fmtNumber(run.schemaStatementCount || 0)}</td>
                <td class="num">${DBM.fmtNumber(run.dataStatementCount || 0)}</td>
                <td><span class="badge ${meta.cls}">${meta.label}</span></td>
                <td class="fs-12 muted ellipsis" title="${esc(run.message || '')}">${esc(run.message || '—')}</td>
                <td class="text-right nowrap">${actions.join(' ')}</td>
            </tr>`;
        }).join('');
        refreshCombinedButton();
    }

    async function openRun(id) {
        try {
            state.run = await DBM.get('/api/merge/run/' + encodeURIComponent(id));
            state.token = null;
            renderReview();
            renderResult();
            if (state.run.status === 'DRAFT') {
                $('resultCard').classList.add('hidden');
            }
            $('reviewCard').classList.remove('hidden');
            $('reviewCard').scrollIntoView({ behavior: 'smooth', block: 'start' });
        } catch (error) {
            DBM.error(error);
        }
    }

    async function exportRun(id) {
        try {
            const result = await DBM.post('/api/merge/run/' + encodeURIComponent(id) + '/export', {});
            window.location.href = result.downloadUrl;
        } catch (error) {
            DBM.error(error);
        }
    }

    async function deleteRun(id) {
        const ok = await DBM.confirm({
            title: '删除合并记录',
            message: '只删除本地保存的合并记录与脚本，不会影响任何数据库。',
            tone: 'warn',
            confirmText: '删除记录'
        });
        if (!ok) return;
        try {
            await DBM.post('/api/merge/run/' + encodeURIComponent(id) + '/delete', {});
            DBM.toast('已删除合并记录', 'ok');
            if (state.run && state.run.id === id) {
                state.run = null;
                $('reviewCard').classList.add('hidden');
                $('resultCard').classList.add('hidden');
            }
            refreshHistory();
        } catch (error) {
            DBM.error(error);
        }
    }

    // ------------------------------------------------------------------ 说明

    function showGuide() {
        DBM.modal({
            title: '合并向导 · 操作说明',
            icon: 'bi-question-circle',
            size: 'wide',
            body: `
                <ol class="m-0" style="padding-left:20px;line-height:2">
                    <li><b>备份出副本</b>：到「备份还原副本」，选源连接 + 源数据库（任意库），在目标服务器还原成一个新副本库。</li>
                    <li><b>为副本建连接</b>：还原完成后点「为副本创建连接配置」，回到「连接管理」测试连通性。</li>
                    <li><b>先比对</b>：到「表结构比对 / 数据比对」，基准库，待升级库 = 该副本，生成比对结果。</li>
                    <li><b>准备合并</b>：回到本页，选择刚生成的比对结果与待升级库，点「生成合并步骤」。</li>
                    <li><b>审阅并执行</b>：确认步骤与目标库无误后，在副本上执行；结构整体回滚，数据默认整库单事务。</li>
                    <li><b>复核</b>：重新做一次比对，确认差异归零；然后交给业务方用新版本系统做测试。</li>
                    <li><b>导出正式脚本</b>：测试通过后导出带步骤说明的 .sql，交由 DBA 在正式旧库按步骤执行（与副本上执行的步骤一致）。</li>
                </ol>
                <div class="alert alert--info mt-16"><i class="bi bi-shield-check"></i><div class="alert__body">
                    <div class="alert__title">安全边界</div>
                    基准库永远只读；所有写入只发生在你指定的待升级库；正式旧库只能通过导出的脚本由 DBA 手工执行。
                </div></div>`,
            confirmText: '知道了',
            cancelText: '',
            showFooter: true
        });
    }

    // ------------------------------------------------------------------ 绑定

    function bindEvents() {
        $('btnPrepare').addEventListener('click', prepare);
        $('btnExecute').addEventListener('click', executeRun);
        $('btnExportDone').addEventListener('click', exportScript);
        $('btnReset').addEventListener('click', () => {
            $('reviewCard').classList.add('hidden');
            $('resultCard').classList.add('hidden');
            $('prepareCard').scrollIntoView({ behavior: 'smooth', block: 'start' });
        });
        $('btnRefreshHistory').addEventListener('click', refreshHistory);
        $('btnGuide').addEventListener('click', showGuide);
        if ($('btnExportCombined')) {
            $('btnExportCombined').addEventListener('click', exportCombined);
        }
        if ($('historyCheckAll')) {
            $('historyCheckAll').addEventListener('change', (event) => {
                const checked = event.target.checked;
                document.querySelectorAll('#historyBody input.js-run-check:not([disabled])')
                    .forEach((box) => {
                        box.checked = checked;
                    });
                refreshCombinedButton();
            });
        }
        $('historyBody').addEventListener('change', (event) => {
            if (event.target.closest('input.js-run-check')) {
                refreshCombinedButton();
            }
        });
        $('schemaDiffId').addEventListener('change', syncTargetFromDiff);
        $('dataDiffId').addEventListener('change', syncTargetFromDiff);
        $('historyBody').addEventListener('click', (event) => {
            const button = event.target.closest('button[data-action]');
            if (!button) return;
            const action = button.getAttribute('data-action');
            const id = button.getAttribute('data-id');
            if (action === 'open') openRun(id);
            if (action === 'export') exportRun(id);
            if (action === 'report') reportFormatModal(id);
            if (action === 'delete') deleteRun(id);
        });
        // 合并结果区的「下载演练报告」：走格式选择弹窗
        $('resultHint').addEventListener('click', (event) => {
            const link = event.target.closest('.js-report');
            if (link) reportFormatModal(link.getAttribute('data-id'));
        });
        // 合并导出批次列表：下载 / 删除
        if ($('batchBody')) {
            $('batchBody').addEventListener('click', (event) => {
                const button = event.target.closest('button[data-action]');
                if (!button) return;
                const action = button.getAttribute('data-action');
                const id = button.getAttribute('data-id');
                if (action === 'download') {
                    window.location.href = '/api/merge/batch/' + encodeURIComponent(id) + '/script';
                }
                if (action === 'delete') deleteBatch(id);
            });
        }
    }

    document.addEventListener('DOMContentLoaded', () => {
        fillProfileSelect();
        bindEvents();
        loadDiffs().then(() => {
            refreshHistory();
            refreshBatches();
        });
    });
})();

