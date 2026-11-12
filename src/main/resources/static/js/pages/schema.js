/* ============================================================================
 * 表结构比对页面
 * 说明：app.js 在 body 末尾加载，因此所有逻辑必须在 DOMContentLoaded 后启动。
 * ========================================================================== */
(function () {
    'use strict';

    const PAGE = window.PAGE || { profiles: [] };
    const profiles = Array.isArray(PAGE.profiles) ? PAGE.profiles : [];

    const $ = (id) => document.getElementById(id);
    const esc = (v) => DBM.escapeHtml(v == null ? '' : String(v));
    const num = (v) => DBM.fmtNumber(v == null ? 0 : v);

    /* ------------------------------------------------------------------ 状态 */
    const state = {
        diffId: null,
        brief: null,
        tables: [],              // tableBrief 列表
        selected: new Set(),      // 参与同步的表 key
        detailCache: new Map(),   // key -> TableDiff
        excluded: new Map(),      // key -> {columns:Set, indexes:Set, constraints:Set}
        activeKey: null,           // 当前选中的表 key
        activeDetail: null,        // 当前选中的表详情
        tab: 'columns',
        tabAuto: true,             // 切换到新表时自动定位到第一个有差异的页签
        filter: 'changed',
        search: '',
        objTab: 'diff',            // 差异清单 / 已忽略
        ignoreExtra: true,         // 默认忽略「待升级库多出」的对象
        restoredExtra: new Set(),  // 手动移出忽略的对象 key
        page: 1,                   // 对象清单当前页
        pageSize: 50,              // 每页条数，'all' = 全部
        listSig: '',               // 当前清单过滤条件签名（用于筛选变更时回到第 1 页）
        currentRows: [],           // 当前清单（过滤后、分页前）的全部行
        job: null
    };
    const PAGE_SIZES = [20, 50, 100, 200];

    /* --------------------------------------------------------------- 展示辅助 */
    const CHANGE_META = {
        UNCHANGED: { label: '一致', badge: 'badge--muted', row: '' },
        REMOVED: { label: '目标库缺失', badge: 'badge--soft-warn', row: 'row-removed' },
        ADDED: { label: '目标库多出', badge: 'badge--soft-danger', row: 'row-added' },
        MODIFIED: { label: '定义不同', badge: 'badge--brand', row: 'row-modified' }
    };

    // 某类差异的紧凑计数：缺 = 基准有/目标缺（需补），多 = 目标多出（需删），改 = 定义不同（需改）
    function countText(counts) {
        const c = counts || {};
        const parts = [];
        if (c.removed) parts.push('缺 ' + c.removed);
        if (c.added) parts.push('多 ' + c.added);
        if (c.modified) parts.push('改 ' + c.modified);
        return parts.join(' ');
    }

    function changeMeta(change, breaking) {
        const meta = CHANGE_META[change] || { label: change || '-', badge: 'badge--muted', row: '' };
        if (breaking && change !== 'UNCHANGED') {
            return { label: meta.label + ' · 破坏性', badge: 'badge--danger', row: meta.row };
        }
        return meta;
    }

    /* ------------------------------------------------ 忽略「待升级库多出」对象 */
    // 说明：ADDED = 待升级库（目标库）多出来的对象，净操作是删除，默认不参与清单与脚本；
    // 操作人员可在「已忽略」标签页手动移出忽略，恢复后仍需开启「允许删除对象」才会生成 DROP。
    function isExtraObject(t) {
        return t.change === 'ADDED';
    }

    function isIgnoredObject(t) {
        return isExtraObject(t) && state.ignoreExtra && !state.restoredExtra.has(t.key);
    }

    function matchesTableSearch(t, q) {
        if (!q) return true;
        return (t.key || '').toLowerCase().includes(q) || (t.name || '').toLowerCase().includes(q);
    }

    function ignoredObjects() {
        const q = state.search.trim().toLowerCase();
        return state.tables
            .filter(t => isIgnoredObject(t) && matchesTableSearch(t, q))
            .sort((a, b) => (a.key || '').localeCompare(b.key || ''));
    }

    function fmtTime(iso) {
        if (!iso) return '—';
        const d = new Date(iso);
        if (isNaN(d.getTime())) return String(iso);
        const p = (n) => (n < 10 ? '0' + n : '' + n);
        return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate()) +
            ' ' + p(d.getHours()) + ':' + p(d.getMinutes()) + ':' + p(d.getSeconds());
    }

    function columnSummary(col) {
        if (!col) return '—';
        const parts = [col.rawType || col.dataType || ''];
        parts.push(col.nullable ? 'NULL' : 'NOT NULL');
        if (col.identity) parts.push('IDENTITY');
        if (col.computed) parts.push('COMPUTED');
        if (col.defaultValue != null && col.defaultValue !== '') {
            parts.push('DEFAULT ' + col.defaultValue);
        }
        return parts.filter(Boolean).join(' ');
    }

    function shortSignature(kind, def) {
        if (!def) return '—';
        if (kind === 'index') {
            const cols = (def.columns || []).map(c =>
                (def.clustered && c.name) ? c.name : c.name).join(', ');
            const tags = [];
            if (def.primary) tags.push('PK');
            else if (def.unique) tags.push('UNIQUE');
            if (def.clustered) tags.push('CLUSTERED');
            return (tags.length ? tags.join(' ') + ' ' : '') + '(' + cols + ')';
        }
        if (kind === 'constraint') {
            const cols = (def.columns || []).join(', ');
            let text = (def.type || '') + ' (' + cols + ')';
            if (def.refTable) {
                text += ' → ' + (def.refSchema ? def.refSchema + '.' : '') + def.refTable +
                    '(' + (def.refColumns || []).join(', ') + ')';
            }
            if (def.expression) text += ' ' + def.expression;
            return text;
        }
        return '—';
    }

    /* --------------------------------------------------------------- 连接下拉 */
    function fillProfiles() {
        const oldSel = $('oldProfile');
        const newSel = $('newProfile');
        const opts = profiles.map(p => ({
            id: p.id,
            label: DBM.profileOptionLabel(p),
            role: p.role,
            db: p.database,
            readOnly: p.readOnly === true
        }));
        if (!opts.length) {
            [oldSel, newSel].forEach(sel => {
                sel.innerHTML = '<option value="">请先在「连接管理」中配置连接</option>';
            });
            return;
        }
        const optionHtml = (o) => '<option value="' + esc(o.id) + '">' + esc(o.label) + '</option>';
        oldSel.innerHTML = opts.map(optionHtml).join('');
        newSel.innerHTML = opts.map(optionHtml).join('');
        // 方向：基准 = 基准库（NEW）；待写入 = 可写的旧库副本（REPLICA）优先，其次其它可写连接
        const firstOld = opts.find(o => o.role === 'NEW') || opts[0];
        const writable = opts.filter(o => !o.readOnly && o.id !== firstOld.id);
        const firstNew = writable.find(o => o.role === 'REPLICA') ||
            writable.find(o => o.role === 'OTHER') ||
            writable.find(o => o.role !== 'NEW') ||
            writable[0] ||
            opts.find(o => o.id !== firstOld.id) ||
            opts[opts.length - 1];
        oldSel.value = firstOld.id;
        newSel.value = (firstNew.id === firstOld.id && opts.length > 1)
            ? opts.find(o => o.id !== firstOld.id).id
            : firstNew.id;
    }

    function profileById(id) {
        return profiles.find(p => p.id === id) || null;
    }

    /* ------------------------------------------------------------- 任务进度 */
    function bindJobPanel(jobId, handlers) {
        const panel = $('jobPanel');
        panel.classList.remove('hidden');
        $('jobTitle').textContent = '表结构比对';
        $('jobTime').textContent = '';
        if (state.job && state.job.stop) state.job.stop();
        state.job = DBM.watchJob(jobId, {
            interval: 900,
            onUpdate: (job) => {
                DBM.renderJobProgress($('jobProgress'), job);
                $('jobTitle').textContent = job.title || '表结构比对';
                $('jobTime').textContent = job.status === 'RUNNING' ? '执行中…' : '';
            },
            onDone: (job) => {
                DBM.renderJobProgress($('jobProgress'), job);
                $('jobTime').textContent = '已完成';
                if (handlers && handlers.onDone) handlers.onDone(job);
            },
            onFail: (job) => {
                DBM.renderJobProgress($('jobProgress'), job);
                $('jobTime').textContent = '失败';
                DBM.toast('比对失败：' + (job.message || '未知错误'), 'error', 9000);
                if (handlers && handlers.onFail) handlers.onFail(job);
            },
            onCancel: (job) => {
                DBM.renderJobProgress($('jobProgress'), job);
                $('jobTime').textContent = '已取消';
                DBM.toast('任务已取消', 'warn');
            },
            onError: (e) => DBM.error(e)
        });
    }

    /* --------------------------------------------------------------- 发起比对 */
    async function startDiff() {
        const oldId = $('oldProfile').value;
        const newId = $('newProfile').value;
        if (!oldId || !newId) {
            DBM.toast('请选择新旧数据库连接', 'warn');
            return;
        }
        if (oldId === newId) {
            DBM.toast('基准库与待升级库不能是同一个连接配置', 'warn');
            return;
        }
        const btn = $('btnStart');
        DBM.setBusy(btn, true, '提交中');
        try {
            const res = await DBM.post('/api/schema/diff', { oldProfileId: oldId, newProfileId: newId });
            DBM.toast('比对任务已提交，正在采集两边结构…', 'info');
            $('introCard').classList.add('hidden');
            bindJobPanel(res.jobId, {
                onDone: async (job) => {
                    DBM.toast('结构比对完成', 'ok');
                    try {
                        state.filter = 'changed';
                        await loadDiff(job.resultId);
                        syncFilterUi();
                        await loadHistory();
                    } catch (e) {
                        DBM.error(e);
                    }
                }
            });
        } catch (e) {
            DBM.error(e);
        } finally {
            DBM.setBusy(btn, false);
        }
    }

    /* ------------------------------------------------------------- 加载比对结果 */
    async function loadDiff(id) {
        const detail = await DBM.get('/api/schema/diff/' + encodeURIComponent(id));
        state.diffId = id;
        state.brief = detail;
        state.tables = detail.tables || [];
        state.detailCache.clear();
        state.excluded.clear();
        state.activeKey = null;
        state.activeDetail = null;
        state.tab = 'columns';
        state.objTab = 'diff';
        state.restoredExtra.clear();
        state.selected = new Set(state.tables
            .filter(t => t.change && t.change !== 'UNCHANGED' && !isIgnoredObject(t))
            .map(t => t.key));

        renderStats();
        renderTableList();
        $('statsPanel').classList.remove('hidden');
        $('resultPanel').classList.remove('hidden');
        $('introCard').classList.add('hidden');
        updateSelectionSummary();

        const changed = state.tables.filter(t => t.change && t.change !== 'UNCHANGED' && !isIgnoredObject(t));
        const ignoredCount = state.tables.filter(t => isIgnoredObject(t)).length;
        if (changed.length) {
            openTable(changed[0].key);
        } else {
            resetDetail();
            DBM.toast('两个数据库的结构完全一致', 'ok');
        }
        const meta = $('tableListSub');
        const totalChanged = state.tables.filter(t => t.change && t.change !== 'UNCHANGED').length;
        meta.textContent = '共 ' + num(state.tables.length) + ' 个对象 · 差异 ' + num(totalChanged) + ' 个' +
            (ignoredCount ? '（已忽略 ' + num(ignoredCount) + ' 个待升级库多出对象）' : '');
        if (detail.warnings && detail.warnings.length) {
            DBM.toast('比对过程中有 ' + detail.warnings.length + ' 条提示，可在结果中查看', 'warn');
        }
    }

    /** 深链/历史结果加载失败时的页内错误态（比 toast 更持久、可重试）。 */
    function showLoadError(e, id) {
        $('statsPanel').classList.add('hidden');
        $('resultPanel').classList.add('hidden');
        const bar = $('historyBar');
        if (bar) bar.classList.add('hidden');
        const actions = document.querySelector('.sticky-actions');
        if (actions) actions.classList.add('hidden');
        const host = $('compareCard') && $('compareCard').parentNode;
        if (!host || document.getElementById('loadErrorCard')) return;
        const card = document.createElement('section');
        card.className = 'card mt-16';
        card.id = 'loadErrorCard';
        card.innerHTML = '<div class="card__body"><div class="alert alert--danger">' +
            '<i class="bi bi-x-octagon"></i><div class="alert__body">' +
            '<div class="alert__title">无法打开这次比对结果</div>' +
            '<div class="fs-12">' + esc((e && e.message) || '未知错误') + '</div>' +
            '<div class="fs-11 muted mt-8">结果编号：<span class="mono">' + esc(id || '—') + '</span>' +
            '；本地结果文件可能已被清理（data/diffs）。可以刷新历史列表重新选择，或重新发起一次比对。</div>' +
            '</div></div>' +
            '<div class="mt-12 flex-row gap-8"><a class="btn btn--primary" href="/schema">重新发起比对</a>' +
            '<button type="button" class="btn btn--soft" id="btnReloadHistory">刷新历史列表</button></div></div>';
        host.insertBefore(card, $('compareCard').nextSibling);
        const reload = document.getElementById('btnReloadHistory');
        if (reload) reload.addEventListener('click', () => { loadHistory(); reload.textContent = '已刷新'; });
    }

    /* ----------------------------------------------------------------- 统计卡 */
    function renderStats() {
        const s = (state.brief && state.brief.summary) || {};
        const changedTables = (s.tablesAdded || 0) + (s.tablesRemoved || 0) + (s.tablesModified || 0);
        const columnChanges = (s.columnsAdded || 0) + (s.columnsRemoved || 0) + (s.columnsModified || 0);
        const indexChanges = (s.indexesAdded || 0) + (s.indexesRemoved || 0) + (s.indexesModified || 0);
        const constraintChanges = (s.constraintsAdded || 0) + (s.constraintsRemoved || 0) +
            (s.constraintsModified || 0);
        const cards = [
            ['bi-table', '比对对象', num(s.tablesCompared || 0), '表 + 视图', 'stat--brand'],
            ['bi-shuffle', '有差异对象', num(changedTables),
                '缺 ' + num(s.tablesRemoved || 0) + ' · 多 ' + num(s.tablesAdded || 0) +
                ' · 改 ' + num(s.tablesModified || 0), 'stat--warn'],
            ['bi-exclamation-diamond', '破坏性变更', num(s.breakingChanges || 0), '需谨慎确认', 'stat--danger'],
            ['bi-layout-three-columns', '字段差异', num(columnChanges),
                '缺 ' + num(s.columnsRemoved || 0) + ' · 多 ' + num(s.columnsAdded || 0) +
                ' · 改 ' + num(s.columnsModified || 0), ''],
            ['bi-lightning-charge', '索引差异', num(indexChanges),
                '缺 ' + num(s.indexesRemoved || 0) + ' · 多 ' + num(s.indexesAdded || 0) +
                ' · 改 ' + num(s.indexesModified || 0), ''],
            ['bi-link-45deg', '约束差异', num(constraintChanges),
                '缺 ' + num(s.constraintsRemoved || 0) + ' · 多 ' + num(s.constraintsAdded || 0) +
                ' · 改 ' + num(s.constraintsModified || 0), '']
        ];
        $('statsGrid').innerHTML = cards.map(c =>
            '<div class="stat ' + c[4] + '">' +
            '<div class="stat__label"><i class="bi ' + c[0] + '"></i> ' + c[1] + '</div>' +
            '<div class="stat__value">' + c[2] + '</div>' +
            '<div class="stat__hint">' + esc(c[3]) + '</div>' +
            '<i class="bi ' + c[0] + ' stat__icon"></i>' +
            '</div>').join('');
    }

    /* --------------------------------------------------------------- 表清单渲染 */
    function visibleTables() {
        const q = state.search.trim().toLowerCase();
        return state.tables.filter(t => {
            if (!matchesTableSearch(t, q)) return false;
            if (isIgnoredObject(t)) return false;
            if (state.filter === 'changed') return t.change !== 'UNCHANGED';
            if (state.filter === 'breaking') return t.hasBreakingChange;
            return true;
        });
    }

    function renderTableList() {
        const list = $('tableList');
        const ignored = ignoredObjects();
        const visibleChanged = state.tables.filter(t => t.change !== 'UNCHANGED' && !isIgnoredObject(t)).length;
        const diffCount = state.objTab === 'ignored' ? ignored.length : visibleChanged;
        const cntDiff = $('cntObjDiff');
        const cntIgnored = $('cntObjIgnored');
        if (cntDiff) cntDiff.textContent = num(visibleChanged);
        if (cntIgnored) cntIgnored.textContent = num(ignored.length);
        const tabDiff = document.querySelector('#objTabs [data-objtab="diff"]');
        const tabIgnored = document.querySelector('#objTabs [data-objtab="ignored"]');
        if (tabDiff) tabDiff.classList.toggle('is-active', state.objTab === 'diff');
        if (tabIgnored) tabIgnored.classList.toggle('is-active', state.objTab === 'ignored');

        const rows = state.objTab === 'ignored' ? ignored : visibleTables();
        state.currentRows = rows;
        // 过滤条件变化时回到第 1 页
        const sig = [state.objTab, state.filter, state.search, state.pageSize].join('\u0001');
        if (state.listSig !== sig) { state.listSig = sig; state.page = 1; }
        const total = rows.length;
        const pageSize = state.pageSize === 'all' ? Math.max(total, 1) : Number(state.pageSize) || 50;
        const pages = Math.max(1, Math.ceil(total / pageSize));
        if (state.page > pages) state.page = pages;
        const start = (state.page - 1) * pageSize;
        const pageRows = rows.slice(start, start + pageSize);
        if (!rows.length) {
            const empty = state.objTab === 'ignored'
                ? { icon: 'bi-eye-slash', title: '没有被忽略的对象',
                    desc: state.ignoreExtra
                        ? '「待升级库多出」的对象会显示在这里，可点「移出忽略」恢复。'
                        : '当前未启用「忽略待升级库多出部分」，所以没有对象被忽略。' }
                : { icon: 'bi-inbox', title: '没有匹配的表', desc: '调整搜索关键字或筛选条件试试。' };
            list.innerHTML = '<div class="empty"><div class="empty__icon"><i class="bi ' + empty.icon + '"></i></div>' +
                '<div class="empty__title">' + esc(empty.title) + '</div>' +
                '<div class="empty__desc">' + esc(empty.desc) + '</div></div>';
            const pagerEl = $('objPager');
            if (pagerEl) pagerEl.innerHTML = '';
            syncCheckAllState();
            return;
        }
        if (state.objTab === 'ignored') {
            list.innerHTML = '<div class="obj-group"><span class="obj-group__label">已忽略 · 待升级库多出（不参与脚本生成 / 同步）</span>' +
                '<span class="obj-group__count">' + num(rows.length) + '</span></div>' +
                pageRows.map(t => {
                    const meta = changeMeta(t.change, t.hasBreakingChange);
                    return '<div class="obj-row" data-key="' + esc(t.key) + '">' +
                        '<div style="min-width:0;flex:1 1 auto">' +
                        '<div class="obj-row__name ellipsis">' + esc(t.key) + '</div>' +
                        '<div class="obj-row__meta ellipsis">' + esc('整表多出（净删除）· ' +
                            ((t.tableType && t.tableType !== 'TABLE') ? t.tableType : 'TABLE')) + '</div>' +
                        '</div>' +
                        '<span class="badge ' + meta.badge + '">' + esc(meta.label) + '</span>' +
                        '<button type="button" class="btn btn--xs btn--ghost js-restore-extra" data-key="' +
                        esc(t.key) + '" title="移出忽略：恢复为待删除对象（仍需开启「允许删除对象」）">' +
                        '<i class="bi bi-arrow-counterclockwise"></i> 移出忽略</button>' +
                        '</div>';
                }).join('');
            renderObjPager(total, start, pageRows.length);
            syncCheckAllState();
            return;
        }
        const shown = pageRows;

        // 按变更类型分组（目标库缺失 / 目标库多出 / 定义不同 / 一致），分组标题让差异规模一目了然
        const ORDER = ['REMOVED', 'ADDED', 'MODIFIED', 'UNCHANGED'];
        const GROUP_LABEL = {
            REMOVED: '目标库缺失 · 需要在目标库创建',
            ADDED: '目标库多出 · 仅在「允许删除对象」时可 DROP',
            MODIFIED: '定义不同 · 生成 ALTER',
            UNCHANGED: '结构一致'
        };
        const groups = [];
        ORDER.forEach(ch => {
            const g = shown.filter(t => t.change === ch);
            if (g.length) groups.push({ change: ch, items: g.sort((a, b) => (a.key || '').localeCompare(b.key || '')) });
        });
        if (!groups.length) groups.push({ change: 'UNCHANGED', items: shown });

        let html = groups.map(g => {
            const head = '<div class="obj-group"><span class="obj-group__label">' + esc(GROUP_LABEL[g.change] || g.change) +
                '</span><span class="obj-group__count">' + num(g.items.length) + '</span></div>';
            return head + g.items.map(t => {
            const meta = changeMeta(t.change, t.hasBreakingChange);
            const c = t.columns || {}, i = t.indexes || {}, k = t.constraints || {};
            const parts = [];
            if (t.change === 'ADDED' || t.change === 'REMOVED') {
                // 徽标已标明方向，这里只说明对象整体状态，避免重复文案
                parts.push(t.change === 'ADDED' ? '整表新增' : '整表缺失');
            }
            const cText = countText(c);
            const iText = countText(i);
            const kText = countText(k);
            if (cText) parts.push('字段 ' + cText);
            if (iText) parts.push('索引 ' + iText);
            if (kText) parts.push('约束 ' + kText);
            if (t.tableType && t.tableType !== 'TABLE') parts.push(t.tableType);
            const checked = state.selected.has(t.key);
            return '<div class="obj-row' + (state.activeKey === t.key ? ' is-active' : '') + '" data-key="' + esc(t.key) + '">' +
                '<input type="checkbox" class="checkbox table-check" data-key="' + esc(t.key) + '"' +
                (checked ? ' checked' : '') + ' title="参与同步">' +
                '<div style="min-width:0;flex:1 1 auto">' +
                '<div class="obj-row__name ellipsis">' + esc(t.key) + '</div>' +
                '<div class="obj-row__meta ellipsis">' + esc(parts.join(' · ') || '结构一致') + '</div>' +
                '</div>' +
                '<span class="badge ' + meta.badge + '">' + esc(meta.label) + '</span>' +
                '</div>';
            }).join('');
        }).join('');
        list.innerHTML = html;
        renderObjPager(total, start, pageRows.length);
        syncCheckAllState();
    }

    /** 对象清单分页器（与合并引导步骤同款） */
    function renderObjPager(total, start, shownCount) {
        const el = $('objPager');
        if (!el) return;
        const size = state.pageSize;
        const pageSize = size === 'all' ? Math.max(total, 1) : Number(size) || 50;
        const pages = Math.max(1, Math.ceil(total / pageSize));
        // 数据量小且默认每页 20/50 时不必出现分页控件
        if (pages <= 1 && total <= 50) { el.innerHTML = ''; return; }
        const from = total ? start + 1 : 0;
        const to = Math.min(start + shownCount, total);
        el.innerHTML = '<div class="pager pager--table">' +
            '<span class="pager__label">每页</span>' +
            '<select class="select pager__size" title="每页条数">' +
            PAGE_SIZES.map(s => '<option value="' + s + '"' + (String(size) === String(s) ? ' selected' : '') + '>' + s + '</option>').join('') +
            '<option value="all"' + (size === 'all' ? ' selected' : '') + '>全部</option>' +
            '</select>' +
            '<span class="pager__info">' + num(from) + '–' + num(to) + ' / ' + num(total) + '</span>' +
            '<button type="button" class="btn btn--xs" data-page="prev"' + (state.page <= 1 ? ' disabled' : '') +
            ' title="上一页"><i class="bi bi-chevron-left"></i></button>' +
            '<button type="button" class="btn btn--xs" data-page="next"' + (state.page >= pages ? ' disabled' : '') +
            ' title="下一页"><i class="bi bi-chevron-right"></i></button>' +
            '</div>';
    }

    function initObjPager() {
        const el = $('objPager');
        if (!el) return;
        el.addEventListener('change', (ev) => {
            const sel = ev.target.closest('.pager__size');
            if (!sel) return;
            state.pageSize = sel.value;
            state.page = 1;
            renderTableList();
        });
        el.addEventListener('click', (ev) => {
            const btn = ev.target.closest('[data-page]');
            if (!btn || btn.disabled) return;
            const total = (state.currentRows || []).length;
            const size = state.pageSize === 'all' ? Math.max(total, 1) : Number(state.pageSize) || 50;
            const pages = Math.max(1, Math.ceil(total / size));
            state.page = btn.getAttribute('data-page') === 'prev'
                ? Math.max(1, state.page - 1)
                : Math.min(pages, state.page + 1);
            renderTableList();
        });
    }

    /** 筛选按钮的选中态与 state.filter 保持同步（深链/自动切换时用）。 */
    function syncFilterUi() {
        document.querySelectorAll('#tableFilter .segmented__item').forEach(btn => {
            btn.classList.toggle('is-active', btn.getAttribute('data-filter') === state.filter);
        });
    }

    function syncCheckAllState() {
        const rows = state.currentRows || [];
        const all = $('checkAllTables');
        const checked = rows.filter(t => state.selected.has(t.key)).length;
        all.checked = rows.length > 0 && checked === rows.length;
        all.indeterminate = checked > 0 && checked < rows.length;
        $('tableSelInfo').textContent = '已选 ' + checked + ' / ' + rows.length + ' 张';
    }

    function updateSelectionSummary() {
        const count = state.selected.size;
        $('selectionSummary').textContent = count === 0
            ? '未勾选任何表'
            : '已选 ' + count + ' 张表参与脚本生成 / 同步';
    }

    /* ----------------------------------------------------------------- 表详情 */
    function resetDetail() {
        $('detailBody').classList.add('hidden');
        $('detailEmpty').classList.remove('hidden');
        $('detailTitle').innerHTML = '<i class="bi bi-table"></i> 表详情';
    }

    async function openTable(key) {
        const switched = state.activeKey !== key;
        state.activeKey = key;
        document.querySelectorAll('#tableList .obj-row').forEach(row => {
            row.classList.toggle('is-active', row.getAttribute('data-key') === key);
        });
        $('detailEmpty').classList.add('hidden');
        $('detailBody').classList.remove('hidden');
        $('detailTitle').innerHTML = '<i class="bi bi-table"></i> ' + esc(key);
        $('includeTable').checked = state.selected.has(key);
        const brief = state.tables.find(t => t.key === key);
        if (brief) {
            const meta = changeMeta(brief.change, brief.hasBreakingChange);
            $('detailTitle').innerHTML = '<i class="bi bi-table"></i> ' + esc(key) +
                ' <span class="badge ' + meta.badge + '">' + esc(meta.label) + '</span>';
        }
        let detail = state.detailCache.get(key);
        if (!detail) {
            $('detailPane').innerHTML = '<div style="padding:16px 18px">' + DBM.skeleton('detail') + '</div>';
            try {
                detail = await DBM.get('/api/schema/diff/' + encodeURIComponent(state.diffId) +
                    '/table?key=' + encodeURIComponent(key));
                state.detailCache.set(key, detail);
                if (!state.excluded.has(key)) {
                    state.excluded.set(key, { columns: new Set(), indexes: new Set(), constraints: new Set() });
                }
            } catch (e) {
                $('detailPane').innerHTML = '<div class="empty"><div class="empty__icon"><i class="bi bi-x-circle"></i></div>' +
                    '<div class="empty__title">加载失败</div><div class="empty__desc">' + esc(e.message) + '</div></div>';
                return;
            }
        }
        state.activeDetail = detail;
        if (switched) {
            state.tabAuto = true;
            state.tab = 'columns';
        }
        renderDetail();
    }

    function renderDetail() {
        const d = state.activeDetail;
        if (!d) return;
        const cols = (d.columns || []).filter(c => c.change !== 'UNCHANGED');
        const idxs = (d.indexes || []).filter(c => c.change !== 'UNCHANGED');
        const cons = (d.constraints || []).filter(c => c.change !== 'UNCHANGED');
        const tableChanges = d.tableChanges || [];
        // 自动落到「第一个有差异」的页签，避免用户看到空页签以为没有差异
        if (state.tabAuto) {
            state.tabAuto = false;
            if (state.tab === 'columns' && !cols.length) {
                if (idxs.length) state.tab = 'indexes';
                else if (cons.length) state.tab = 'constraints';
                else if (tableChanges.length) state.tab = 'table';
            }
        }
        $('cntColumns').textContent = cols.length;
        $('cntIndexes').textContent = idxs.length;
        $('cntConstraints').textContent = cons.length;
        document.querySelectorAll('#detailTabs .tab').forEach(tab => {
            tab.classList.toggle('is-active', tab.getAttribute('data-tab') === state.tab);
        });
        const pane = $('detailPane');
        if (state.tab === 'columns') pane.innerHTML = renderColumns(d);
        else if (state.tab === 'indexes') pane.innerHTML = renderIndexes(d);
        else if (state.tab === 'constraints') pane.innerHTML = renderConstraints(d);
        else pane.innerHTML = renderTableChanges(d);
        bindItemChecks();
    }

    /* 详情区在窄栏里用「差异卡片」布局，避免宽表格横向溢出 */
    function diffHead(checked, kind, name, tableKey, meta, extraBadges) {
        return '<div class="diff-item__head">' +
            '<input type="checkbox" class="checkbox cell-check" data-kind="' + kind + '" data-name="' +
            esc(name) + '" data-tablekey="' + esc(tableKey) + '"' + (checked ? ' checked' : '') + '>' +
            '<span class="diff-item__name">' + esc(name) + '</span>' +
            (extraBadges || '') +
            '<span class="badge ' + meta.badge + '">' + esc(meta.label) + '</span>' +
            '</div>';
    }

    function defBlock(label, text, variant) {
        if (text == null || text === '') return '';
        return '<div class="diff-def ' + (variant || '') + '">' +
            '<div class="diff-def__label">' + esc(label) + '</div>' + esc(text) + '</div>';
    }

    function fieldChangeLines(fieldChanges) {
        return (fieldChanges || []).map(f =>
            '<div class="diff-inline">' + esc(f.label || f.field) + '：' +
            '<span class="text-danger">' +
            esc(f.oldValue == null || f.oldValue === '' ? '(空)' : f.oldValue) + '</span>' +
            ' <i class="bi bi-arrow-right"></i> ' +
            '<span class="text-ok">' +
            esc(f.newValue == null || f.newValue === '' ? '(空)' : f.newValue) + '</span>' +
            (f.breaking ? ' <span class="badge badge--soft-danger">破坏性</span>' : '') +
            '</div>').join('');
    }

    function diffItem(meta, headHtml, bodyHtml) {
        const extra = meta.row === 'row-added' ? 'diff-item--added'
            : meta.row === 'row-removed' ? 'diff-item--removed'
                : meta.row === 'row-modified' ? 'diff-item--modified' : '';
        return '<div class="diff-item ' + extra + '">' + headHtml +
            '<div class="diff-item__body">' + (bodyHtml || '') + '</div></div>';
    }

    function renderColumns(d) {
        const cols = (d.columns || []).filter(c => c.change !== 'UNCHANGED');
        if (!cols.length) return emptyRow('字段结构一致');
        const key = d.schema + '.' + d.name;
        const excluded = (state.excluded.get(key) || {}).columns || new Set();
        return '<div class="diff-item-list">' + cols.map(c => {
            const meta = changeMeta(c.change, (c.fieldChanges || []).some(f => f.breaking));
            const body = defBlock('基准定义（期望）', columnSummary(c.oldColumn), 'diff-def--old') +
                defBlock('目标库当前定义', columnSummary(c.newColumn), 'diff-def--new') +
                fieldChangeLines(c.fieldChanges);
            return diffItem(meta, diffHead(!excluded.has(c.name), 'columns', c.name, key, meta), body);
        }).join('') + '</div>';
    }

    function indexDetail(ix) {
        if (!ix) return '(目标库不存在)';
        const parts = [];
        parts.push((ix.primary ? '主键' : (ix.unique ? '唯一索引' : '普通索引')) +
            (ix.clustered ? ' · 聚集' : '') + (ix.method ? ' · ' + ix.method : ''));
        const cols = (ix.columns || []).map(c => c.name + (c.descending ? ' DESC' : '') +
            (c.included ? ' (INCLUDE)' : '') + (c.prefixLength ? ' (' + c.prefixLength + ')' : ''));
        if (cols.length) parts.push('列: ' + cols.join(', '));
        if (ix.filter) parts.push('过滤: ' + ix.filter);
        return parts.join('\n');
    }

    function renderIndexes(d) {
        const idxs = (d.indexes || []).filter(c => c.change !== 'UNCHANGED');
        if (!idxs.length) return emptyRow('索引结构一致');
        const key = d.schema + '.' + d.name;
        const excluded = (state.excluded.get(key) || {}).indexes || new Set();
        return '<div class="diff-item-list">' + idxs.map(c => {
            const meta = changeMeta(c.change, false);
            const body = defBlock('基准定义（期望）', indexDetail(c.oldIndex), 'diff-def--old') +
                defBlock('目标库当前定义', indexDetail(c.newIndex), 'diff-def--new') +
                fieldChangeLines(c.fieldChanges);
            return diffItem(meta, diffHead(!excluded.has(c.name), 'indexes', c.name, key, meta), body);
        }).join('') + '</div>';
    }

    function constraintDetail(cd) {
        if (!cd) return '(目标库不存在)';
        const parts = [];
        if (cd.columns && cd.columns.length) parts.push('列: ' + cd.columns.join(', '));
        if (cd.refTable) {
            parts.push('引用: ' + (cd.refSchema ? cd.refSchema + '.' : '') + cd.refTable +
                (cd.refColumns && cd.refColumns.length ? ' (' + cd.refColumns.join(', ') + ')' : ''));
        }
        if (cd.expression) parts.push('表达式: ' + cd.expression);
        if (cd.onDelete) parts.push('ON DELETE ' + cd.onDelete);
        if (cd.onUpdate) parts.push('ON UPDATE ' + cd.onUpdate);
        return parts.join('\n');
    }

    function renderConstraints(d) {
        const cons = (d.constraints || []).filter(c => c.change !== 'UNCHANGED');
        if (!cons.length) return emptyRow('约束结构一致');
        const key = d.schema + '.' + d.name;
        const excluded = (state.excluded.get(key) || {}).constraints || new Set();
        return '<div class="diff-item-list">' + cons.map(c => {
            const meta = changeMeta(c.change, false);
            const typeBadge = '<span class="badge badge--muted">' + esc(c.type || '') + '</span>';
            const body = defBlock('基准定义（期望）', constraintDetail(c.oldConstraint), 'diff-def--old') +
                defBlock('目标库当前定义', constraintDetail(c.newConstraint), 'diff-def--new') +
                fieldChangeLines(c.fieldChanges);
            return diffItem(meta, diffHead(!excluded.has(c.name), 'constraints', c.name, key, meta, typeBadge), body);
        }).join('') + '</div>';
    }

    function renderTableChanges(d) {
        const changes = d.tableChanges || [];
        const rows = [];
        rows.push('<div class="field__label">表级属性</div>');
        rows.push('<div class="mono fs-12 muted mt-8">' + esc(d.schema + '.' + d.name) +
            ' · ' + esc(d.tableType || 'TABLE') + '</div>');
        rows.push('<div class="mt-12"><table class="table table--dense"><thead><tr><th>属性</th>' +
            '<th>基准（期望）</th><th>目标库当前</th></tr></thead><tbody>' +
            '<tr><td>行数（估算）</td><td class="num">' + num(d.oldRowCount) + '</td><td class="num">' +
            num(d.newRowCount) + '</td></tr>' +
            '<tr><td>注释</td><td>' + esc(d.commentOld || '—') + '</td><td>' + esc(d.commentNew || '—') + '</td></tr>' +
            '</tbody></table></div>');
        if (changes.length) {
            rows.push('<div class="field__label mt-16">表级差异</div>');
            rows.push('<div class="mt-8">' + changes.map(f =>
                '<div class="fs-12 mb-8">' + esc(f.label || f.field) + '：' +
                '<span class="text-danger">' + esc(f.oldValue == null || f.oldValue === '' ? '(空)' : f.oldValue) +
                '</span> <i class="bi bi-arrow-right"></i> <span class="text-ok">' +
                esc(f.newValue == null || f.newValue === '' ? '(空)' : f.newValue) + '</span>' +
                (f.breaking ? ' <span class="badge badge--soft-danger">破坏性</span>' : '') +
                '</div>').join('') + '</div>');
        } else {
            rows.push('<div class="muted fs-12 mt-16">表级属性没有差异。</div>');
        }
        return rows.join('');
    }

    function emptyRow(text) {
        return '<div class="empty"><div class="empty__icon"><i class="bi bi-check2-circle"></i></div>' +
            '<div class="empty__title">' + esc(text) + '</div></div>';
    }

    /* ------------------------------------------------------- 明细项勾选事件 */
    function bindItemChecks() {
        document.querySelectorAll('#detailPane .cell-check').forEach(box => {
            box.addEventListener('change', () => {
                const tableKey = box.getAttribute('data-tablekey');
                const kind = box.getAttribute('data-kind');
                if (!state.excluded.has(tableKey)) {
                    state.excluded.set(tableKey, {
                        columns: new Set(), indexes: new Set(), constraints: new Set()
                    });
                }
                const bucket = state.excluded.get(tableKey)[kind];
                const name = box.getAttribute('data-name');
                if (box.checked) bucket.delete(name);
                else bucket.add(name);
            });
        });
    }

    /* ----------------------------------------------------------- 选择集构建 */
    function buildSelection() {
        const tables = [];
        state.selected.forEach(key => {
            const entry = { tableKey: key, createOrAlter: true };
            const detail = state.detailCache.get(key);
            const excluded = state.excluded.get(key);
            if (detail && excluded) {
                const changedCols = (detail.columns || []).filter(c => c.change !== 'UNCHANGED');
                if (changedCols.length) {
                    entry.columns = changedCols.filter(c => !excluded.columns.has(c.name)).map(c => c.name);
                }
                const changedIdx = (detail.indexes || []).filter(c => c.change !== 'UNCHANGED');
                if (changedIdx.length) {
                    entry.indexes = changedIdx.filter(c => !excluded.indexes.has(c.name)).map(c => c.name);
                }
                const changedCons = (detail.constraints || []).filter(c => c.change !== 'UNCHANGED');
                if (changedCons.length) {
                    entry.constraints = changedCons.filter(c => !excluded.constraints.has(c.name)).map(c => c.name);
                }
            }
            tables.push(entry);
        });
        return {
            allowDrops: $('optAllowDrops').checked,
            allowBreaking: $('optAllowBreaking').checked,
            tables: tables
        };
    }

    function requireSelection() {
        if (!state.diffId) {
            DBM.toast('请先完成一次结构比对', 'warn');
            return false;
        }
        if (!state.selected.size) {
            DBM.toast('请先在左侧勾选要处理的表', 'warn');
            return false;
        }
        return true;
    }

    /* ------------------------------------------------------------- 导出脚本 */
    function statementsPreview(list, limit) {
        if (!list || !list.length) return '<div class="muted fs-12">没有可执行的语句。</div>';
        const shown = list.slice(0, limit || 30);
        return '<div class="code code--wrap"><span>' + shown.map(s =>
            '<span class="code__line">' + esc(s.sql) + '</span>').join('') + '</span></div>' +
            (list.length > shown.length
                ? '<div class="fs-12 muted mt-8">仅预览前 ' + shown.length + ' 条，共 ' + list.length +
                ' 条；完整脚本请下载。</div>' : '');
    }

    /** 预警列表折叠展示：默认收起，避免几十条同类提示把语句预览挤出视口。 */
    function warnDetails(title, list) {
        const all = (list || []).filter(Boolean);
        if (!all.length) return '';
        const html = '<ul>' + all.map(w => '<li>' + esc(w) + '</li>').join('') + '</ul>';
        return '<details class="warn-details"><summary>' + esc(title) + '（' + all.length + ' 条，点击展开）</summary>' +
            html + '</details>';
    }

    async function exportScript() {
        if (!requireSelection()) return;
        const btn = $('btnExport');
        DBM.setBusy(btn, true, '生成中');
        try {
            const body = {
                diffId: state.diffId,
                targetProfileId: $('newProfile').value,
                selection: buildSelection()
            };
            const res = await DBM.post('/api/schema/script', body);
            if (!res || num(res.statementCount) === 0) {
                const skipped = (res && res.warnings) || [];
                DBM.modal({
                    title: '没有可执行的变更语句',
                    icon: 'bi-exclamation-triangle',
                    body: '<div class="alert alert--warn mb-12"><i class="bi bi-exclamation-triangle"></i>' +
                        '<div class="alert__body"><div class="alert__title">当前勾选范围没有生成任何变更语句</div>' +
                        '请检查是否只勾选了「目标库多出」的表（需要启用「允许删除对象」），' +
                        '或相关变更被开关跳过。</div></div>' +
                        (skipped.length ? warnDetails('被跳过的变更', skipped)
                            : '<div class="muted fs-12">没有生成语句，也没有更多提示。</div>'),
                    confirmText: '关闭',
                    cancelText: null
                });
                return;
            }
            const warnCount = (res.warnings || []).length;
            const byKind = Object.entries(res.byKind || {})
                .filter(e => e[1] > 0).map(e => e[0] + ' ' + e[1]).join(' · ');
            const html =
                '<div class="alert alert--ok mb-12"><i class="bi bi-check-circle"></i>' +
                '<div class="alert__body"><div class="alert__title">脚本已生成</div>' +
                '目标库 <span class="mono">' + esc(res.targetDatabase) + '</span> · 共 ' +
                num(res.statementCount) + ' 条语句 · 方言 ' + esc(res.dialect) + '</div></div>' +
                '<div class="summary-grid mb-12">' +
                '<div class="summary-cell"><div class="summary-cell__label">语句数</div><div class="summary-cell__value">' +
                num(res.statementCount) + '</div></div>' +
                '<div class="summary-cell"><div class="summary-cell__label">高风险</div><div class="summary-cell__value text-danger">' +
                num((res.byRisk || {}).HIGH || 0) + '</div></div>' +
                '<div class="summary-cell"><div class="summary-cell__label">分类</div><div class="summary-cell__value fs-12">' +
                esc(byKind || '—') + '</div></div>' +
                '</div>' +
                '<div class="field__label mb-8">语句预览</div>' + statementsPreview(res.preview, 30) +
                (warnCount ? warnDetails('生成提示', res.warnings) : '');
            DBM.modal({
                title: '表结构变更脚本',
                icon: 'bi-filetype-sql',
                size: 'modal--wide',
                body: html,
                confirmText: '下载 .sql',
                cancelText: '关闭',
                onConfirm: () => {
                    window.location.href = res.downloadUrl;
                    DBM.toast('开始下载脚本 ' + res.scriptId, 'ok');
                    return true;
                }
            });
        } catch (e) {
            DBM.error(e);
        } finally {
            DBM.setBusy(btn, false);
        }
    }

    /* ------------------------------------------------------------- 界面执行 */
    async function applySchema() {
        if (!requireSelection()) return;
        const targetId = $('newProfile').value;
        const target = profileById(targetId);
        if (!target) {
            DBM.toast('请选择新数据库连接', 'warn');
            return;
        }
        if (target.role === 'OLD' || target.readOnly) {
            DBM.toast('「' + DBM.profileLabel(target) + '」是只读连接，不能作为执行目标。' +
                '请在下方重新选择可写的「旧库副本」连接，或只导出脚本交 DBA 执行。', 'error', 9000);
            return;
        }
        const btn = $('btnApply');
        DBM.setBusy(btn, true, '准备中');
        try {
            const selection = buildSelection();
            const prep = await DBM.post('/api/schema/apply/prepare', {
                diffId: state.diffId,
                targetProfileId: targetId,
                selection: selection
            });
            showApplyConfirm(prep, targetId, selection);
        } catch (e) {
            DBM.error(e);
        } finally {
            DBM.setBusy(btn, false);
        }
    }

    function showApplyConfirm(prep, targetId, selection) {
        const warnCount = (prep.warnings || []).length;
        const html =
            '<div class="alert alert--warn mb-12"><i class="bi bi-exclamation-triangle"></i>' +
            '<div class="alert__body"><div class="alert__title">即将在待升级库执行结构变更</div>' +
            '目标：<span class="mono">' + esc(prep.targetProfileName) + '</span> / 数据库 <span class="mono">' +
            esc(prep.targetDatabase) + '</span>，共 <strong>' + num(prep.statementCount) +
            '</strong> 条语句，其中高风险 <strong class="text-danger">' + num(prep.highRiskCount) + '</strong> 条。' +
            '基准库不会被修改。</div></div>' +
            '<div class="summary-grid mb-12">' +
            '<div class="summary-cell"><div class="summary-cell__label">目标库</div><div class="summary-cell__value fs-12">' +
            esc(prep.targetDatabase) + '</div></div>' +
            '<div class="summary-cell"><div class="summary-cell__label">语句数</div><div class="summary-cell__value">' +
            num(prep.statementCount) + '</div></div>' +
            '<div class="summary-cell"><div class="summary-cell__label">高风险</div><div class="summary-cell__value text-danger">' +
            num(prep.highRiskCount) + '</div></div>' +
            '<div class="summary-cell"><div class="summary-cell__label">令牌有效期</div><div class="summary-cell__value fs-12">' +
            num(prep.ttlSeconds) + ' 秒</div></div>' +
            '</div>' +
            '<div class="field mb-12"><label class="field__label">请输入目标库名 <span class="mono fw-600">' +
            esc(prep.targetDatabase) + '</span> 以确认执行</label>' +
            '<input class="input input--mono" id="applyTyping" autocomplete="off" spellcheck="false" autofocus ' +
            'placeholder="' + esc(prep.targetDatabase) + '"></div>' +
            '<div class="field__label mb-8">语句预览（前 20 条）</div>' + statementsPreview(prep.statements, 20) +
            (warnCount ? warnDetails('执行提示', prep.warnings) : '');

        DBM.modal({
            title: '确认执行结构同步',
            icon: 'bi-database-check',
            size: 'modal--wide',
            danger: true,
            body: html,
            confirmText: '确认执行',
            cancelText: '取消',
            confirmClass: 'btn--danger',
            onConfirm: async (close) => {
                const input = $('applyTyping');
                const typed = ((input && input.value) || '').trim();
                if (!typed) {
                    DBM.toast('请先输入目标库名「' + prep.targetDatabase + '」再确认执行', 'warn');
                    if (input) { input.focus(); }
                    return false;
                }
                if (typed !== prep.targetDatabase) {
                    DBM.toast('输入的数据库名与目标库不一致，请重新输入', 'warn');
                    if (input) { input.focus(); input.select(); }
                    return false;
                }
                try {
                    const res = await DBM.post('/api/schema/apply', {
                        diffId: state.diffId,
                        targetProfileId: targetId,
                        selection: selection,
                        token: prep.token
                    });
                    DBM.toast('同步任务已提交', 'ok');
                    bindJobPanel(res.jobId, {
                        onDone: (job) => {
                            DBM.toast('结构同步完成：' + (job.message || ''), 'ok');
                            loadHistory();
                            loadDiff(state.diffId);
                        }
                    });
                    return true;
                } catch (e) {
                    DBM.error(e);
                    return false;
                }
            }
        });
    }

    /* --------------------------------------------------------------- 历史比对 */
    async function loadHistory() {
        try {
            const list = await DBM.get('/api/schema/diffs');
            const body = $('historyBody');
            if (!list || !list.length) {
                body.innerHTML = '<tr><td colspan="7" class="table-empty"><i class="bi bi-inbox"></i> 暂无历史比对</td></tr>';
                return;
            }
            body.innerHTML = list.map(d => {
                const s = d.summary || {};
                const changed = (s.tablesAdded || 0) + (s.tablesRemoved || 0) + (s.tablesModified || 0);
                return '<tr>' +
                    '<td class="mono fs-12">' + esc(fmtTime(d.createdAt)) + '</td>' +
                    '<td class="fs-12">' + esc(d.oldProfileName || d.oldProfileId || '—') +
                    ' <i class="bi bi-arrow-right"></i> ' + esc(d.newProfileName || d.newProfileId || '—') + '</td>' +
                    '<td class="num">' + num(s.tablesCompared || 0) + '</td>' +
                    '<td class="num">' + num(changed) + '</td>' +
                    '<td class="num">' + num(s.breakingChanges || 0) + '</td>' +
                    '<td class="num fs-12">' + esc(DBM.fmtDuration(d.durationMs)) + '</td>' +
                    '<td><button type="button" class="btn btn--xs btn--ghost" data-history-id="' +
                    esc(d.id) + '"><i class="bi bi-eye"></i> 查看</button></td>' +
                    '</tr>';
            }).join('');
            body.querySelectorAll('[data-history-id]').forEach(btn => {
                btn.addEventListener('click', async () => {
                    const id = btn.getAttribute('data-history-id');
                    DBM.setBusy(btn, true, '加载');
                    try {
                        await loadDiff(id);
                        window.scrollTo({ top: 0, behavior: 'smooth' });
                    } catch (e) {
                        DBM.error(e);
                    } finally {
                        DBM.setBusy(btn, false);
                    }
                });
            });
        } catch (e) {
            DBM.error(e);
        }
    }

    /* ----------------------------------------------------------------- 事件 */
    function bindEvents() {
        $('btnStart').addEventListener('click', startDiff);
        $('btnGotoConnections').addEventListener('click', () => {
            window.location.href = '/connections';
        });
        $('btnRefreshHistory').addEventListener('click', loadHistory);
        $('btnRefreshHistory2').addEventListener('click', loadHistory);
        $('btnExport').addEventListener('click', exportScript);
        $('btnApply').addEventListener('click', applySchema);

        $('tableSearch').addEventListener('input', DBM.debounce(() => {
            state.search = $('tableSearch').value.trim();
            renderTableList();
        }, 160));

        $('tableFilter').addEventListener('click', (ev) => {
            const btn = ev.target.closest('.segmented__item');
            if (!btn) return;
            $('tableFilter').querySelectorAll('.segmented__item').forEach(b => b.classList.remove('is-active'));
            btn.classList.add('is-active');
            state.filter = btn.getAttribute('data-filter');
            renderTableList();
        });

        $('checkAllTables').addEventListener('change', () => {
            const checked = $('checkAllTables').checked;
            visibleTables().forEach(t => {
                if (checked) state.selected.add(t.key);
                else state.selected.delete(t.key);
            });
            renderTableList();
            updateSelectionSummary();
            if (state.activeKey) $('includeTable').checked = state.selected.has(state.activeKey);
        });

        $('btnSelectChanged').addEventListener('click', () => {
            state.selected = new Set(state.tables
                .filter(t => t.change && t.change !== 'UNCHANGED' && !isIgnoredObject(t)).map(t => t.key));
            renderTableList();
            updateSelectionSummary();
            if (state.activeKey) $('includeTable').checked = state.selected.has(state.activeKey);
        });

        $('btnClearSelection').addEventListener('click', () => {
            state.selected.clear();
            renderTableList();
            updateSelectionSummary();
            if (state.activeKey) $('includeTable').checked = false;
        });

        // 表清单：点行打开详情，点复选框只改勾选
        $('tableList').addEventListener('click', (ev) => {
            const restoreBtn = ev.target.closest('.js-restore-extra');
            if (restoreBtn) {
                const key = restoreBtn.getAttribute('data-key');
                state.restoredExtra.add(key);
                state.selected.add(key);
                renderTableList();
                updateSelectionSummary();
                DBM.toast('已移出忽略：' + key + '（如需删除，请开启「允许删除对象」）', 'ok', 5000);
                return;
            }
            const box = ev.target.closest('.table-check');
            const row = ev.target.closest('.obj-row');
            if (!row) return;
            const key = row.getAttribute('data-key');
            if (box) {
                if (box.checked) state.selected.add(key);
                else state.selected.delete(key);
                syncCheckAllState();
                updateSelectionSummary();
                if (state.activeKey === key) $('includeTable').checked = state.selected.has(key);
                return;
            }
            openTable(key);
        });

        $('includeTable').addEventListener('change', () => {
            if (!state.activeKey) return;
            if ($('includeTable').checked) state.selected.add(state.activeKey);
            else state.selected.delete(state.activeKey);
            renderTableList();
            updateSelectionSummary();
        });

        $('detailTabs').addEventListener('click', (ev) => {
            const tab = ev.target.closest('.tab');
            if (!tab) return;
            state.tab = tab.getAttribute('data-tab');
            renderDetail();
        });

        ['optAllowDrops', 'optAllowBreaking'].forEach(id => {
            $(id).addEventListener('change', () => {
                if (id === 'optAllowDrops' && $('optAllowDrops').checked) {
                    DBM.toast('已启用「允许删除对象」：脚本可能包含 DROP 语句，请仔细核对', 'warn', 6000);
                }
            });
        });

        $('btnGuide').addEventListener('click', showGuide);

        // 差异清单 / 已忽略 标签页
        const objTabs = $('objTabs');
        if (objTabs) {
            objTabs.addEventListener('click', (ev) => {
                const tab = ev.target.closest('.tab');
                if (!tab) return;
                state.objTab = tab.getAttribute('data-objtab') || 'diff';
                renderTableList();
            });
        }

        // 忽略「待升级库多出」开关（默认开启）
        const optIgnoreExtra = $('optIgnoreExtra');
        if (optIgnoreExtra) {
            optIgnoreExtra.checked = state.ignoreExtra;
            optIgnoreExtra.addEventListener('change', () => {
                state.ignoreExtra = optIgnoreExtra.checked;
                if (state.ignoreExtra) {
                    state.tables.forEach(t => { if (isIgnoredObject(t)) state.selected.delete(t.key); });
                }
                renderTableList();
                updateSelectionSummary();
                DBM.toast(state.ignoreExtra
                    ? '已忽略「待升级库多出」的对象：它们不参与清单与脚本，可在「已忽略」标签页恢复'
                    : '已显示全部对象（含待升级库多出的对象）', 'ok', 4000);
            });
        }

        initObjPager();
    }

    function showGuide() {
        DBM.modal({
            title: '表结构比对使用说明',
            icon: 'bi-question-circle',
            size: 'modal--wide',
            body:
                '<div class="field__label mb-8">这个页面做什么</div>' +
                '<p class="fs-12" style="line-height:1.9;margin:0 0 4px">' +
                '以<strong>基准库</strong>为期望状态，逐表比对待升级库（通常是旧库或其副本）的' +
                '字段、索引、约束与视图定义差异。确认差异后，可以<strong>导出 SQL 脚本</strong>由 DBA 审核执行，' +
                '也可以在界面上<strong>把差异同步到待升级库</strong>（演练时建议先同步到副本）。' +
                '</p>' +
                '<div class="field__label mt-16 mb-8">四个步骤</div>' +
                '<ol class="fs-12" style="padding-left:18px;line-height:1.9">' +
                '<li><strong>选择连接</strong>：基准库（只读采集），待升级库 = 旧库或其副本（界面执行只写它）。</li>' +
                '<li><strong>开始比对</strong>：后台任务读取两边全部表 / 视图的字段、索引、约束与定义。</li>' +
                '<li><strong>审核差异</strong>：左侧勾选要处理的表，右侧查看字段 / 索引 / 约束明细；可以在明细里逐项取消。</li>' +
                '<li><strong>导出或执行</strong>：导出 .sql 交给 DBA，或经二次确认后直接同步到待升级库。</li>' +
                '</ol>' +
                '<div class="field__label mt-16 mb-8">差异标记的含义</div>' +
                '<ul class="fs-12" style="padding-left:18px;line-height:1.9">' +
                '<li><span class="badge badge--soft-warn">目标库缺失</span> 基准库有、目标库没有 —— 需要在目标库创建。</li>' +
                '<li><span class="badge badge--soft-danger">目标库多出</span> 目标库有、基准库没有 —— 只有开启「允许删除对象」才会生成 DROP。</li>' +
                '<li><span class="badge badge--brand">定义不同</span> 两边都有但定义不一致 —— 以基准库定义为准生成 ALTER。</li>' +
                '</ul>' +
                '<div class="alert alert--info mt-16"><i class="bi bi-shield-check"></i>' +
                '<div class="alert__body"><div class="alert__title">为什么基准库绝对安全</div>' +
                '基准库连接在 JDBC 层被包装为只读代理；界面执行目标只能是可写库，且受保护库会被强制拦截。</div></div>',
            showFooter: false
        });
    }

    /* ------------------------------------------------------------------ 启动 */
    function queryParam(name) {
        const value = new URLSearchParams(window.location.search).get(name);
        return value ? value.trim() : '';
    }

    /** 深链/历史模式：收起「比对设置」与「使用流程」，改为紧凑的历史条。 */
    function enterHistoryMode(brief) {
        const compareCard = $('compareCard');
        if (compareCard) compareCard.classList.add('hidden');
        $('introCard').classList.add('hidden');
        const bar = $('historyBar');
        bar.classList.remove('hidden');
        const oldName = (brief && brief.oldProfileName) || '基准库';
        const newName = (brief && brief.newProfileName) || '目标库';
        const when = brief && brief.createdAt ? String(brief.createdAt).slice(0, 19).replace('T', ' ') : '';
        const s = (brief && brief.summary) || {};
        const total = ['columnsAdded', 'columnsRemoved', 'columnsModified',
            'indexesAdded', 'indexesRemoved', 'indexesModified',
            'constraintsAdded', 'constraintsRemoved', 'constraintsModified',
            'tablesAdded', 'tablesRemoved', 'tablesModified']
            .reduce((sum, k) => sum + (Number(s[k]) || 0), 0);
        $('historyBarText').textContent = '正在查看历史比对结果 · ' + oldName + ' → ' + newName +
            (when ? ' · ' + when : '') + ' · 差异 ' + num(total) + ' 处（' +
            num((s.tablesAdded || 0) + (s.tablesRemoved || 0) + (s.tablesModified || 0)) + ' 张对象）';
        $('btnExitHistory').addEventListener('click', () => {
            window.location.href = '/schema';
        });
    }

    document.addEventListener('DOMContentLoaded', () => {
        fillProfiles();
        bindEvents();
        loadHistory();
        if (!profiles.length) {
            DBM.toast('还没有连接配置，请先到「连接管理」添加基准库与待升级库', 'warn', 8000);
        }
        // 支持 /schema?diff=<id> 深链：仪表盘「最近结构比对」、历史列表可直接打开某次结果
        const deepLinkDiff = queryParam('diff');
        if (deepLinkDiff) {
            loadDiff(deepLinkDiff).then(() => {
                // 历史/深链模式：把下拉对齐到本次比对的两个连接，避免「应用」按钮引用默认连接（可能是只读的正式旧库）
                const brief = state.brief || {};
                if (brief.oldProfileId && profileById(brief.oldProfileId)) $('oldProfile').value = brief.oldProfileId;
                if (brief.newProfileId && profileById(brief.newProfileId)) $('newProfile').value = brief.newProfileId;
                syncFilterUi();
                enterHistoryMode(state.brief);
            }).catch(e => showLoadError(e, deepLinkDiff));
        }
    });
})();
