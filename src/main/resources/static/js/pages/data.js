/* ============================================================================
 * 数据比对页面
 * 说明：app.js 在 body 末尾加载，所有逻辑必须在 DOMContentLoaded 后启动。
 * ========================================================================== */
(function () {
    'use strict';

    const PAGE = window.PAGE || { profiles: [] };
    const profiles = Array.isArray(PAGE.profiles) ? PAGE.profiles : [];

    const $ = (id) => document.getElementById(id);
    const esc = (v) => DBM.escapeHtml(v == null ? '' : String(v));
    const num = (v) => DBM.fmtNumber(v == null ? 0 : v);
    const PAGE_SIZE = 50;
    const TAB_PAGE_SIZES = [20, 50, 100, 200];

    // 方向约定：基准库 = 期望数据。INSERT = 基准库有、待升级库缺（待插入）；UPDATE = 键相同但值不同（待更新）；
    // DELETE = 待升级库多出（默认不同步，需显式开启「允许删除」）。
    const CHANGE_LABEL = { INSERT: '待插入', UPDATE: '待更新', DELETE: '待删除', UNCHANGED: '一致' };
    const KEY_SOURCE_LABEL = { 'PRIMARY KEY': '主键', 'UNIQUE KEY': '唯一键', NONE: '无主键' };

    /* ------------------------------------------------------------------ 状态 */
    const state = {
        diffId: null,
        brief: null,
        tables: [],              // tableBrief
        selected: new Set(),      // 参与同步的表 key
        activeKey: null,
        activeBrief: null,
        change: 'INSERT',
        offset: 0,
        limit: PAGE_SIZE,
        rows: [],
        total: 0,
        filter: 'all',
        search: '',
        page: 1,                  // 差异表清单当前页
        pageSize: 50,             // 每页条数，'all' = 全部
        listSig: '',
        currentRows: [],
        job: null,
        tableCatalog: [],
        picked: new Set(),        // 选择要比对的表（空 = 全部）
        tableSearch: '',
        catalogLoaded: false
    };

    function fmtTime(iso) {
        if (!iso) return '—';
        const d = new Date(iso);
        if (isNaN(d.getTime())) return String(iso);
        const p = (n) => (n < 10 ? '0' + n : '' + n);
        return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate()) +
            ' ' + p(d.getHours()) + ':' + p(d.getMinutes()) + ':' + p(d.getSeconds());
    }

    function profileById(id) {
        return profiles.find(p => p.id === id) || null;
    }

    function keySourceBadge(source) {
        const label = KEY_SOURCE_LABEL[source] || source || '未知';
        const cls = source === 'PRIMARY KEY' ? 'badge--soft-ok'
            : source === 'UNIQUE KEY' ? 'badge--brand' : 'badge--soft-warn';
        return '<span class="badge ' + cls + '">' + esc(label) + '</span>';
    }

    /* ------------------------------------- 匹配方式标签（业务唯一键 / 主键） */
    const MATCH_HINT_TEXT = '张表无可用业务唯一键，按主键匹配；若副本主键被重排可能误判。重新比对可消除。';

    /** 表名后的匹配方式标签；旧结果没有 matchMode 时返回空串，不显示。 */
    function matchBadge(t) {
        const mode = t && t.matchMode;
        if (mode === 'BUSINESS_KEY') {
            const cols = (t.matchColumns || []).filter(Boolean);
            const name = t.matchIndex ? String(t.matchIndex) : (cols.join(', ') || '业务唯一键');
            const title = cols.length
                ? '按唯一键 ' + cols.join(', ') + ' 配对'
                : '按唯一索引 ' + name + ' 配对';
            return '<span class="match-badge match-badge--uk" title="' + esc(title) + '">' +
                '匹配：' + esc(name) + '</span>';
        }
        if (mode === 'PRIMARY_KEY') {
            return '<span class="match-badge match-badge--pk" title="无可用业务唯一键，IDENTITY 主键重排可能误判">' +
                '匹配：主键</span>';
        }
        return '';
    }

    /** 存在按主键匹配的表时，在差异清单上方挂一条 amber 提示（无则隐藏）。 */
    function renderMatchHint() {
        const list = $('diffList');
        if (!list) return;
        const n = state.tables.filter(t => t && t.matchMode === 'PRIMARY_KEY').length;
        let el = $('matchHint');
        if (!n) {
            if (el) el.classList.add('hidden');
            return;
        }
        if (!el) {
            el = document.createElement('div');
            el.id = 'matchHint';
            el.className = 'match-hint';
            list.parentNode.insertBefore(el, list);
        }
        el.textContent = num(n) + ' ' + MATCH_HINT_TEXT;
        el.classList.remove('hidden');
    }

    /* --------------------------------------------------------------- 连接下拉 */
    function fillProfiles() {
        const selOld = $('oldProfile');
        const selNew = $('newProfile');
        const opts = profiles.map(p => ({
            id: p.id,
            role: p.role,
            label: DBM.profileOptionLabel(p),
            readOnly: p.readOnly === true
        }));
        if (!opts.length) {
            [selOld, selNew].forEach(sel => {
                sel.innerHTML = '<option value="">请先在「连接管理」中配置连接</option>';
            });
            return;
        }
        const html = opts.map(o => '<option value="' + esc(o.id) + '">' + esc(o.label) + '</option>').join('');
        selOld.innerHTML = html;
        selNew.innerHTML = html;
        // 方向：基准 = 基准库（NEW）；待写入 = 可写的旧库副本（REPLICA）优先，其次其它可写连接
        const oldOne = opts.find(o => o.role === 'NEW') || opts[0];
        const writable = opts.filter(o => !o.readOnly && o.id !== oldOne.id);
        const newOne = writable.find(o => o.role === 'REPLICA') ||
            writable.find(o => o.role === 'OTHER') ||
            writable.find(o => o.role !== 'NEW') ||
            writable[0] ||
            opts.find(o => o.id !== oldOne.id) || opts[opts.length - 1];
        selOld.value = oldOne.id;
        selNew.value = newOne.id;
    }

    /* --------------------------------------------------------------- 任务进度 */
    function bindJobPanel(jobId, handlers) {
        const panel = $('jobPanel');
        panel.classList.remove('hidden');
        $('jobTitle').textContent = '数据比对';
        $('jobTime').textContent = '';
        if (state.job && state.job.stop) state.job.stop();
        state.job = DBM.watchJob(jobId, {
            interval: 1000,
            onUpdate: (job) => {
                DBM.renderJobProgress($('jobProgress'), job);
                if (job.title) $('jobTitle').textContent = job.title;
                if (job.status === 'RUNNING') $('jobTime').textContent = '执行中…';
            },
            onDone: (job) => {
                DBM.renderJobProgress($('jobProgress'), job);
                $('jobTime').textContent = '已完成';
                if (handlers && handlers.onDone) handlers.onDone(job);
            },
            onFail: (job) => {
                DBM.renderJobProgress($('jobProgress'), job);
                $('jobTime').textContent = '失败';
                DBM.toast('任务失败：' + (job.message || '未知错误'), 'error', 9000);
                if (handlers && handlers.onFail) handlers.onFail(job);
            },
            onCancel: (job) => {
                DBM.renderJobProgress($('jobProgress'), job);
                $('jobTime').textContent = '已取消';
            },
            onError: (e) => DBM.error(e)
        });
    }

    /* --------------------------------------------------------------- 表清单 */
    async function loadTables() {
        const oldId = $('oldProfile').value;
        const newId = $('newProfile').value;
        if (!oldId || !newId) {
            DBM.toast('请选择新旧数据库连接', 'warn');
            return;
        }
        const btn = $('btnLoadTables');
        DBM.setBusy(btn, true, '加载中');
        try {
            const res = await DBM.get('/api/data/tables?oldProfileId=' + encodeURIComponent(oldId) +
                '&newProfileId=' + encodeURIComponent(newId));
            state.tableCatalog = res.tables || [];
            state.catalogLoaded = true;
            $('tablesCard').classList.remove('hidden');
            const hint = '两边同名表 ' + num(res.commonCount) + ' 张' +
                (res.viewSkipped ? ' · 跳过视图 ' + num(res.viewSkipped) + ' 个' : '') +
                (res.oldOnly && res.oldOnly.length ? ' · 仅基准库 ' + res.oldOnly.length + ' 张' : '') +
                (res.newOnly && res.newOnly.length ? ' · 仅目标库 ' + res.newOnly.length + ' 张' : '');
            $('tablesHint').textContent = hint;
            $('tablesSub').textContent = res.oldProfileName + ' → ' + res.newProfileName;
            renderTablePicker();
            DBM.toast('表清单已加载：' + num(state.tableCatalog.length) + ' 张表', 'ok');
        } catch (e) {
            DBM.error(e);
        } finally {
            DBM.setBusy(btn, false);
        }
    }

    function visibleCatalog() {
        const q = state.tableSearch.trim().toLowerCase();
        if (!q) return state.tableCatalog;
        return state.tableCatalog.filter(t => (t.key || '').toLowerCase().includes(q));
    }

    function renderTablePicker() {
        const list = $('tablePickList');
        const rows = visibleCatalog();
        if (!rows.length) {
            list.innerHTML = '<div class="empty"><div class="empty__icon"><i class="bi bi-inbox"></i></div>' +
                '<div class="empty__title">没有匹配的表</div></div>';
            updatePickerSummary();
            return;
        }
        const LIMIT = 400;
        const shown = rows.slice(0, LIMIT);
        let html = shown.map(t => {
            const checked = state.picked.has(t.key);
            return '<div class="obj-row" data-key="' + esc(t.key) + '">' +
                '<input type="checkbox" class="checkbox table-pick" data-key="' + esc(t.key) + '"' +
                (checked ? ' checked' : '') + '>' +
                '<div style="min-width:0;flex:1 1 auto">' +
                '<div class="obj-row__name ellipsis">' + esc(t.key) + '</div>' +
                '<div class="obj-row__meta">' + esc(t.tableType || 'TABLE') + '</div>' +
                '</div></div>';
        }).join('');
        if (rows.length > LIMIT) {
            html += '<div class="obj-row"><div class="obj-row__meta muted">' +
                '仅显示前 ' + LIMIT + ' 张表（共 ' + num(rows.length) + ' 张），请用搜索缩小范围</div></div>';
        }
        list.innerHTML = html;
        updatePickerSummary();
    }

    function updatePickerSummary() {
        const n = state.picked.size;
        $('tableSelInfo').textContent = n === 0 ? '未选择任何表（= 全部表）' : '已选 ' + n + ' 张表';
        const boxes = Array.from(document.querySelectorAll('.table-pick'));
        const all = $('checkAllTables');
        const checked = boxes.filter(b => b.checked).length;
        all.checked = boxes.length > 0 && checked === boxes.length;
        all.indeterminate = checked > 0 && checked < boxes.length;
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
        const limit = parseInt($('rowLimit').value, 10);
        if (isNaN(limit) || limit <= 0) {
            DBM.toast('单表最大行数必须是正整数', 'warn');
            return;
        }
        let picked = Array.from(state.picked);
        if (picked.length) {
            // 选表时自动带入外键父表，避免合并阶段父行缺失导致 FK 冲突
            const busyBtn = $('btnStart');
            DBM.setBusy(busyBtn, true, '展开父表');
            try {
                const expanded = await DBM.post('/api/data/expand-scope', {
                    profileId: newId,
                    tableKeys: picked
                });
                if (expanded.supported && expanded.added && expanded.added.length) {
                    state.picked = new Set(expanded.tableKeys);
                    picked = expanded.tableKeys.slice();
                    renderTablePicker();
                    DBM.toast('已自动带入 ' + expanded.added.length + ' 张外键父表：'
                        + expanded.added.join('、'), 'info', 9000);
                }
            } catch (e) {
                DBM.toast('父表自动展开失败，按原选择继续：' + (e && e.message ? e.message : e), 'warn', 8000);
            } finally {
                DBM.setBusy(busyBtn, false);
            }
        }
        const body = {
            oldProfileId: oldId,
            newProfileId: newId,
            tableKeys: picked,
            ignoreTimestampOnly: $('optIgnoreTimestamp') ? $('optIgnoreTimestamp').checked : true
        };
        const btn = $('btnStart');
        DBM.setBusy(btn, true, '提交中');
        try {
            const res = await DBM.post('/api/data/diff', body);
            const scope = picked.length ? ('已选 ' + picked.length + ' 张表') : '两边同名的全部表';
            DBM.toast('比对任务已提交（' + scope + '），正在逐表比对…', 'info', 6000);
            bindJobPanel(res.jobId, {
                onDone: async (job) => {
                    DBM.toast('数据比对完成', 'ok');
                    try {
                        await loadDiff(job.resultId);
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

    /* ----------------------------------------------------------- 加载比对结果 */
    async function loadDiff(id) {
        const detail = await DBM.get('/api/data/diff/' + encodeURIComponent(id));
        state.diffId = id;
        state.brief = detail;
        state.tables = detail.tables || [];
        state.filter = 'all';
        state.selected = new Set(state.tables
            .filter(t => t.hasDiff && t.hasKey && !t.ignored)
            .map(t => t.key));
        state.activeKey = null;
        state.activeBrief = null;
        state.offset = 0;
        state.change = 'INSERT';

        renderStats();
        renderConflictNotice(detail);
        renderDiffList();
        $('statsPanel').classList.remove('hidden');
        $('resultPanel').classList.remove('hidden');
        $('tablesCard').classList.add('hidden');
        updateSelectionSummary();

        const changedTables = state.tables.filter(t => t.hasDiff && !t.ignored);
        if (changedTables.length) {
            const first = changedTables.find(t => t.hasKey) || changedTables[0];
            openTable(first.key);
        } else {
            $('rowsEmpty').classList.remove('hidden');
            $('rowsBody').classList.add('hidden');
            DBM.toast('两个数据库的数据完全一致', 'ok');
        }
        if (detail.warnings && detail.warnings.length) {
            DBM.toast('比对过程中有 ' + detail.warnings.length + ' 条提示', 'warn', 6000);
        }
        const tsOnly = (state.tables || []).filter(t => t.timestampOnly).length;
        if (tsOnly > 0) {
            DBM.toast('已按默认策略忽略 ' + num(tsOnly) +
                ' 张「仅创建/修改时间不同」的表（可在「已忽略」里移出）', 'info', 7000);
        }
    }

    /* ------------------------------------------------- 唯一键冲突只读提示卡 */
    function renderConflictNotice(brief) {
        const box = $('conflictNotice');
        if (!box) return;
        const tables = brief && brief.conflictTables ? brief.conflictTables : 0;
        const rows = brief && brief.conflictRows ? brief.conflictRows : 0;
        if (!tables && !rows) {
            box.classList.add('hidden');
            box.innerHTML = '';
            return;
        }
        box.innerHTML = '<i class="bi bi-exclamation-triangle"></i> <b>唯一键冲突：</b>'
            + num(tables) + ' 张表 / ' + num(rows) + ' 行待插入数据的唯一键在待升级库中已存在。'
            + '本页只读、不会自动改写；请到「合并引导 → 数据合并」里裁决'
            + '（按唯一键更新或主键重映射），否则执行合并会被阻止。'
            + ' <a class="btn btn--xs" href="/guide" target="_top">去合并引导处理</a>';
        box.classList.remove('hidden');
    }

    /* ----------------------------------------------------------------- 统计卡 */
    function renderStats() {
        const b = state.brief || {};
        const noKey = state.tables.filter(t => t.hasDiff && !t.hasKey).length;
        const failed = state.tables.filter(t => t.error).length;
        const cards = [
            ['bi-table', '比对表', num(b.tablesCompared || 0), '含 ' + num(b.tablesWithDiff || 0) + ' 张有差异', 'stat--brand'],
            ['bi-arrow-down-circle', '新增行', num(b.totalInserted || 0), '目标库缺少、需要插入', 'stat--ok'],
            ['bi-arrow-repeat', '更新行', num(b.totalUpdated || 0), '主键相同但内容不同', 'stat--warn'],
            ['bi-arrow-up-circle', '删除行', num(b.totalDeleted || 0), '目标库多出的行（默认不同步）', 'stat--danger'],
            ['bi-key', '无主键表', num(noKey), noKey ? '无法行级比对，请人工处理' : '全部表都有键', noKey ? 'stat--warn' : ''],
            ['bi-exclamation-octagon', '比对异常', num(failed), failed ? '展开列表查看原因' : '没有异常', failed ? 'stat--danger' : '']
        ];
        $('statsGrid').innerHTML = cards.map(c =>
            '<div class="stat ' + c[4] + '">' +
            '<div class="stat__label"><i class="bi ' + c[0] + '"></i> ' + c[1] + '</div>' +
            '<div class="stat__value">' + c[2] + '</div>' +
            '<div class="stat__hint">' + esc(c[3]) + '</div>' +
            '<i class="bi ' + c[0] + ' stat__icon"></i>' +
            '</div>').join('');
    }

    /* --------------------------------------------------------------- 差异表清单 */
    function ignoredTables() {
        return state.tables.filter(t => t.ignored);
    }

    function visibleTables() {
        const q = state.search.trim().toLowerCase();
        const showIgnored = state.filter === 'ignored';
        return state.tables.filter(t => {
            if (q && !(t.key || '').toLowerCase().includes(q) && !(t.name || '').toLowerCase().includes(q)) return false;
            if (showIgnored) return !!t.ignored;
            if (t.ignored) return false;            // 已忽略的表不在其它视图出现
            if (state.filter === 'diff') return t.hasDiff;
            if (state.filter === 'nokey') return !t.hasKey;
            return true;
        });
    }

    function renderDiffList() {
        const list = $('diffList');
        const rows = visibleTables();
        state.currentRows = rows;
        renderMatchHint();
        const sig = [state.filter, state.search, state.pageSize].join('\u0001');
        if (state.listSig !== sig) { state.listSig = sig; state.page = 1; }
        const changed = state.tables.filter(t => t.hasDiff).length;
        const ignored = ignoredTables();
        const cntIgnored = $('cntIgnoredTable');
        if (cntIgnored) cntIgnored.textContent = num(ignored.length);
        document.querySelectorAll('#diffFilter .segmented__item').forEach(item => {
            item.classList.toggle('is-active', item.getAttribute('data-filter') === state.filter);
        });
        const ignoredHint = ignored.length ? '（已忽略 ' + num(ignored.length) + ' 张' +
            (ignored.some(t => t.timestampOnly) ? '，含仅时间戳 ' + num(ignored.filter(t => t.timestampOnly).length) + ' 张' : '') +
            '）' : '';
        $('tableListSub').textContent = '共 ' + num(state.tables.length) + ' 张 · 有差异 ' +
            num(changed) + ' 张' + ignoredHint;
        const ignoring = state.filter === 'ignored';
        $('btnIgnoreSelected').classList.toggle('hidden', ignoring);
        $('btnUnignoreSelected').classList.toggle('hidden', !ignoring);
        if (!rows.length) {
            const empty = ignoring
                ? { title: '还没有被忽略的表', desc: '在差异表里勾选若干张，点「忽略已选表」后它们会出现在这里，且不参与脚本生成 / 同步 / 合并。' }
                : { title: '没有匹配的表', desc: '' };
            list.innerHTML = '<div class="empty"><div class="empty__icon"><i class="bi ' +
                (ignoring ? 'bi-eye-slash' : 'bi-inbox') + '"></i></div>' +
                '<div class="empty__title">' + empty.title + '</div>' +
                (empty.desc ? '<div class="empty__desc">' + empty.desc + '</div>' : '') + '</div>';
            const pagerEl = $('diffPager');
            if (pagerEl) pagerEl.innerHTML = '';
            syncDiffCheckAll();
            return;
        }
        const sorted = rows.slice().sort((a, b) => {
            if (ignoring) return (a.key || '').localeCompare(b.key || '');
            const da = a.hasDiff ? 0 : 1, db = b.hasDiff ? 0 : 1;
            if (da !== db) return da - db;
            return (b.inserted + b.updated + b.deleted) - (a.inserted + a.updated + a.deleted);
        });
        const total = sorted.length;
        const size = state.pageSize === 'all' ? Math.max(total, 1) : Number(state.pageSize) || 50;
        const pages = Math.max(1, Math.ceil(total / size));
        if (state.page > pages) state.page = pages;
        const start = (state.page - 1) * size;
        const pageRows = sorted.slice(start, start + size);
        list.innerHTML = pageRows.map(t => {
            const checked = state.selected.has(t.key);
            const badges = [];
            if (t.inserted) badges.push('<span class="badge badge--soft-ok">+' + num(t.inserted) + '</span>');
            if (t.updated) badges.push('<span class="badge badge--soft-warn">~' + num(t.updated) + '</span>');
            if (t.deleted) badges.push('<span class="badge badge--soft-danger">-' + num(t.deleted) + '</span>');
            if (!t.hasDiff) badges.push('<span class="badge badge--muted">无差异</span>');
            if (t.error) badges.push('<span class="badge badge--danger" title="' + esc(t.error) + '">异常</span>');
            if (t.truncated) badges.push('<span class="badge badge--soft-warn">已截断</span>');
            const metaParts = [keySourceBadge(t.keySource)];
            if (!t.hasKey) metaParts.push('<span class="fs-11 muted">不参与自动同步</span>');
            else if (t.inserted + t.updated + t.deleted === 0) metaParts.push('<span class="fs-11 muted">数据一致</span>');
            if (t.timestampOnly) {
                const cols = (t.updatedColumns || []).join(', ');
                metaParts.push('<span class="badge badge--soft-ok" title="只有创建/修改时间列不同' +
                    (cols ? '：' + esc(cols) : '') + '">仅时间戳</span>');
            }
            if (t.ignored) metaParts.push('<span class="badge badge--soft-warn">已忽略</span>');
            return '<div class="obj-row' + (state.activeKey === t.key ? ' is-active' : '') +
                '" data-key="' + esc(t.key) + '">' +
                '<input type="checkbox" class="checkbox diff-check" data-key="' + esc(t.key) + '"' +
                (checked ? ' checked' : '') + ((t.hasKey && (!t.ignored || ignoring)) ? '' : ' disabled') + '>' +
                '<div style="min-width:0;flex:1 1 auto">' +
                '<div class="obj-row__name ellipsis" style="display:flex;align-items:center;gap:6px">' +
                '<span class="ellipsis" style="min-width:0">' + esc(t.key) + '</span>' +
                matchBadge(t) + '</div>' +
                '<div class="obj-row__meta ellipsis" style="display:flex;gap:4px;align-items:center">' +
                metaParts.join('') + '</div></div>' +
                '<div class="flex-row gap-4">' + badges.join('') + '</div>' +
                '</div>';
        }).join('');
        renderDiffPager(total, start, pageRows.length);
        syncDiffCheckAll();
    }

    /** 差异表清单分页器（与合并引导步骤同款） */
    function renderDiffPager(total, start, shownCount) {
        const el = $('diffPager');
        if (!el) return;
        const size = state.pageSize;
        const pageSize = size === 'all' ? Math.max(total, 1) : Number(size) || 50;
        const pages = Math.max(1, Math.ceil(total / pageSize));
        if (pages <= 1 && total <= 50) { el.innerHTML = ''; return; }
        const from = total ? start + 1 : 0;
        const to = Math.min(start + shownCount, total);
        el.innerHTML = '<div class="pager pager--table">' +
            '<span class="pager__label">每页</span>' +
            '<select class="select pager__size" title="每页条数">' +
            TAB_PAGE_SIZES.map(s => '<option value="' + s + '"' + (String(size) === String(s) ? ' selected' : '') + '>' + s + '</option>').join('') +
            '<option value="all"' + (size === 'all' ? ' selected' : '') + '>全部</option>' +
            '</select>' +
            '<span class="pager__info">' + num(from) + '–' + num(to) + ' / ' + num(total) + '</span>' +
            '<button type="button" class="btn btn--xs" data-page="prev"' + (state.page <= 1 ? ' disabled' : '') +
            ' title="上一页"><i class="bi bi-chevron-left"></i></button>' +
            '<button type="button" class="btn btn--xs" data-page="next"' + (state.page >= pages ? ' disabled' : '') +
            ' title="下一页"><i class="bi bi-chevron-right"></i></button>' +
            '</div>';
    }

    function initDiffPager() {
        const el = $('diffPager');
        if (!el) return;
        el.addEventListener('change', (ev) => {
            const sel = ev.target.closest('.pager__size');
            if (!sel) return;
            state.pageSize = sel.value;
            state.page = 1;
            renderDiffList();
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
            renderDiffList();
        });
    }

    function syncDiffCheckAll() {
        const checked = state.selected.size;
        $('diffSelInfo').textContent = '已选 ' + checked + ' 张';
        updateSelectionSummary();
    }

    function updateSelectionSummary() {
        const count = state.selected.size;
        const inserts = $('optInserts').checked;
        const updates = $('optUpdates').checked;
        const deletes = $('optDeletes').checked;
        const parts = [];
        if (count === 0) {
            $('selectionSummary').textContent = '未勾选任何表';
            return;
        }
        if (inserts) parts.push('新增');
        if (updates) parts.push('更新');
        if (deletes) parts.push('删除');
        $('selectionSummary').textContent = '已选 ' + count + ' 张表 · 同步类型：' +
            (parts.length ? parts.join(' / ') : '未选择（请至少启用一项）');
    }

    /* --------------------------------------------------------------- 行明细 */
    async function openTable(key) {
        state.activeKey = key;
        state.activeBrief = state.tables.find(t => t.key === key) || null;
        state.offset = 0;
        document.querySelectorAll('#diffList .obj-row').forEach(row => {
            row.classList.toggle('is-active', row.getAttribute('data-key') === key);
        });
        $('rowsEmpty').classList.add('hidden');
        $('rowsBody').classList.remove('hidden');
        const brief = state.activeBrief || {};
        $('rowsTitle').innerHTML = '<i class="bi bi-rows"></i> ' + esc(key);
        $('rowsKeySource').textContent = KEY_SOURCE_LABEL[brief.keySource] || brief.keySource || '未知';
        $('rowsKeySource').className = 'badge ' + (brief.keySource === 'PRIMARY KEY' ? 'badge--soft-ok'
            : brief.keySource === 'UNIQUE KEY' ? 'badge--brand' : 'badge--soft-warn');
        $('cntInsert').textContent = num(brief.inserted || 0);
        $('cntUpdate').textContent = num(brief.updated || 0);
        $('cntDelete').textContent = num(brief.deleted || 0);

        if (brief.error) {
            $('rowsHead').innerHTML = '';
            $('rowsTbody').innerHTML = '<tr><td class="table-empty"><i class="bi bi-exclamation-triangle"></i> ' +
                esc(brief.error) + '</td></tr>';
            $('pageInfo').textContent = '0 / 0';
            return;
        }
        if (!brief.hasKey) {
            $('rowsHead').innerHTML = '';
            $('rowsTbody').innerHTML = '<tr><td class="table-empty"><i class="bi bi-key"></i> ' +
                '该表没有主键或全非空唯一键，无法做行级比对。</td></tr>';
            $('pageInfo').textContent = '0 / 0';
            return;
        }
        // 默认打开有差异的类型
        if (state.change === 'INSERT' && !brief.inserted && brief.updated) state.change = 'UPDATE';
        if (state.change === 'INSERT' && !brief.inserted && !brief.updated && brief.deleted) state.change = 'DELETE';
        syncRowTabs();
        await loadRows();
    }

    function syncRowTabs() {
        document.querySelectorAll('#rowsTabs .tab').forEach(tab => {
            tab.classList.toggle('is-active', tab.getAttribute('data-tab') === state.change);
        });
    }

    async function loadRows() {
        if (!state.activeKey || !state.diffId) return;
        $('rowsTbody').innerHTML = '<tr><td class="table-empty"><span class="spinner"></span> 加载中…</td></tr>';
        try {
            const url = '/api/data/diff/' + encodeURIComponent(state.diffId) + '/rows?table=' +
                encodeURIComponent(state.activeKey) + '&change=' + encodeURIComponent(state.change) +
                '&offset=' + state.offset + '&limit=' + state.limit;
            const res = await DBM.get(url);
            state.rows = res.rows || [];
            state.total = res.total || 0;
            renderRows(res);
        } catch (e) {
            $('rowsTbody').innerHTML = '<tr><td class="table-empty">' + esc(e.message) + '</td></tr>';
            $('pageInfo').textContent = '0 / 0';
        }
    }

    function renderRows(res) {
        const rows = state.rows;
        const change = state.change;
        if (!rows.length) {
            $('rowsHead').innerHTML = '';
            $('rowsTbody').innerHTML = '<tr><td class="table-empty"><i class="bi bi-check2-circle"></i> ' +
                '没有' + esc(CHANGE_LABEL[change] || '') + '行</td></tr>';
            updatePager();
            return;
        }
        let columns;
        let headerCells;
        if (change === 'UPDATE') {
            const seen = [];
            rows.forEach(r => (r.changes || []).forEach(c => {
                if (seen.indexOf(c.column) < 0) seen.push(c.column);
            }));
            columns = seen;
            headerCells = ['<th style="width:42px" class="num">#</th>', '<th>主键</th>']
                .concat(columns.map(c => '<th>' + esc(c) + '</th>'));
        } else {
            const mapKey = change === 'INSERT' ? 'oldRow' : 'newRow';
            const seen = [];
            rows.forEach(r => Object.keys(r[mapKey] || {}).forEach(c => {
                if (seen.indexOf(c) < 0) seen.push(c);
            }));
            const keyCols = (res && res.keyColumns && res.keyColumns.length)
                ? res.keyColumns : ((rows[0] && rows[0].keyColumns) || []);
            columns = keyCols.concat(seen.filter(c => keyCols.indexOf(c) < 0));
            headerCells = ['<th style="width:42px" class="num">#</th>']
                .concat(columns.map((c, i) => '<th' + (i < keyCols.length ? ' class="col-key"' : '') + '>' +
                    esc(c) + '</th>'));
        }
        $('rowsHead').innerHTML = '<tr>' + headerCells.join('') + '</tr>';
        $('rowsTbody').innerHTML = rows.map((r, idx) => {
            const no = state.offset + idx + 1;
            const keyText = (r.keyValues && r.keyValues.length)
                ? r.keyValues.join(' / ')
                : ((r.keyColumns || []).map(c => (r.oldRow || r.newRow || {})[c]).join(' / ') || '—');
            if (change === 'UPDATE') {
                const cells = columns.map(col => {
                    const ch = (r.changes || []).find(c => c.column === col);
                    if (!ch) return '<td class="muted">—</td>';
                    return '<td class="fs-12 cell-clip">' +
                        '<span class="text-danger">' + valueText(ch.oldValue) + '</span>' +
                        ' <i class="bi bi-arrow-right muted"></i> ' +
                        '<span class="text-ok">' + valueText(ch.newValue) + '</span>' +
                        '</td>';
                });
                return '<tr class="row-click" data-idx="' + idx + '" tabindex="0" title="点击查看该行完整字段（回车键亦可）">' +
                    '<td class="num">' + no + '</td><td class="col-key cell-clip">' + esc(keyText) + '</td>' +
                    cells.join('') + '</tr>';
            }
            const mapKey = change === 'INSERT' ? 'oldRow' : 'newRow';
            const cells = columns.map(col => {
                const v = (r[mapKey] || {})[col];
                return '<td class="fs-12 mono cell-clip">' + valueText(v) + '</td>';
            });
            const rowClass = change === 'INSERT' ? 'row-added' : 'row-removed';
            return '<tr class="row-click ' + rowClass + '" data-idx="' + idx + '" tabindex="0" title="点击查看该行完整字段（回车键亦可）">' + '<td class="num">' + no + '</td>' + cells.join('') + '</tr>';
        }).join('');
        updatePager();
    }

    /** 单行完整字段明细（弹窗），用于列很多时逐字段核对。 */
    function showRowDetail(r) {
        const change = state.change;
        const label = CHANGE_LABEL[change] || change;
        const keys = (r.keyColumns || []).map(c => esc(c)).join(' / ') || '—';
        const keyText = (r.keyValues || []).join(' / ') || '—';
        let body = '<div class="kv-list">' +
            '<div class="kv"><span class="kv__label">行类型</span>' +
            '<span class="kv__value">' + esc(label) + '</span></div>' +
            '<div class="kv"><span class="kv__label">主键列</span>' +
            '<span class="kv__value mono">' + keys + '</span></div>' +
            '<div class="kv" style="grid-column:1 / -1"><span class="kv__label">主键值</span>' +
            '<span class="kv__value mono">' + esc(keyText) + '</span></div>' +
            '</div>';
        const rowsHtml = [];
        if (change === 'UPDATE') {
            const changed = r.changes || [];
            body += '<div class="field__label mt-12">变更字段（' + changed.length + '）</div>';
            rowsHtml.push('<div class="table-wrap" style="max-height:46vh"><table class="table table--dense">' +
                '<thead><tr><th style="width:190px">字段</th><th>旧值（期望）</th><th>新值（当前）</th></tr></thead><tbody>' +
                changed.map(c => '<tr><td class="col-key">' + esc(c.column) + '</td>' +
                    '<td class="fs-12">' + valueFull(c.oldValue) + '</td>' +
                    '<td class="fs-12">' + valueText(c.newValue) + '</td></tr>').join('') +
                '</tbody></table></div>');
            const keyRows = (r.keyColumns || []).map(c => {
                const v = (r.oldRow || r.newRow || {})[c];
                return '<tr><td class="col-key">' + esc(c) + '（主键）</td><td colspan="2" class="fs-12 mono break-all">' +
                    valueFull(v) + '</td></tr>';
            }).join('');
            if (keyRows) {
                rowsHtml.push('<div class="table-wrap mt-8"><table class="table table--dense"><tbody>' +
                    keyRows + '</tbody></table></div>');
            }
        } else {
            const mapKey = change === 'INSERT' ? 'oldRow' : 'newRow';
            const map = r[mapKey] || {};
            const names = Object.keys(map);
            body += '<div class="field__label mt-12">' + (change === 'INSERT' ? '待插入行' : '待删除行') +
                '完整字段（' + names.length + '）</div>';
            rowsHtml.push('<div class="table-wrap" style="max-height:46vh"><table class="table table--dense">' +
                '<tbody>' + names.map(n => '<tr><td class="col-key" style="width:190px">' + esc(n) + '</td>' +
                    '<td class="fs-12 mono break-all">' + valueFull(map[n]) + '</td></tr>').join('') +
                '</tbody></table></div>');
        }
        body += rowsHtml.join('');
        DBM.modal({
            title: state.activeKey + ' · 行明细',
            icon: 'bi-list-columns-reverse',
            size: 'wide',
            body: body,
            showFooter: false
        });
    }

    function valueText(v) {
        if (v === null || v === undefined || v === '') {
            return '<span class="muted-2">NULL</span>';
        }
        const s = String(v);
        const short = s.length > 120 ? s.slice(0, 120) : s;
        return '<span title="' + esc(s) + '">' + esc(short) + (s.length > 120 ? '…' : '') + '</span>';
    }

    /** 明细弹窗里显示完整值（不截断，允许换行） */
    function valueFull(v) {
        if (v === null || v === undefined || v === '') {
            return '<span class="muted-2">NULL</span>';
        }
        return '<span class="break-all">' + esc(String(v)) + '</span>';
    }

    function updatePager() {
        const from = state.total === 0 ? 0 : state.offset + 1;
        const to = Math.min(state.offset + state.rows.length, state.total);
        $('pageInfo').textContent = from + '-' + to + ' / 共 ' + num(state.total) + ' 行';
        $('btnPrevPage').disabled = state.offset <= 0;
        $('btnNextPage').disabled = state.offset + state.limit >= state.total;
    }

    /** 深链/历史结果加载失败时的页内错误态（比 toast 更持久、可重试）。 */
    function showLoadError(e, id) {
        $('statsPanel').classList.add('hidden');
        $('resultPanel').classList.add('hidden');
        const actions = document.querySelector('.sticky-actions');
        if (actions) actions.classList.add('hidden');
        const card = document.createElement('section');
        card.className = 'card';
        card.innerHTML = '<div class="card__body"><div class="alert alert--danger">' +
            '<i class="bi bi-x-octagon"></i><div class="alert__body">' +
            '<div class="alert__title">无法打开这次数据比对结果</div>' +
            '<div class="fs-12">' + esc((e && e.message) || '未知错误') + '</div>' +
            '<div class="fs-11 muted mt-8">结果编号：<span class="mono">' + esc(id || '—') + '</span>' +
            '；结果文件可能已被清理，请回到「数据比对」重新发起一次比对。</div></div></div>' +
            '<div class="mt-12"><a class="btn btn--primary" href="/data">重新发起比对</a></div></div>';
        const host = $('compareCard') && $('compareCard').parentNode;
        if (host) host.insertBefore(card, $('compareCard').nextSibling);
        const bar = $('historyBar');
        if (bar) bar.classList.add('hidden');
    }

    /* ----------------------------------------------------------- 选择集与请求体 */
    function buildSelectionBody() {
        return {
            diffId: state.diffId,
            targetProfileId: $('newProfile').value,
            tableKeys: Array.from(state.selected),
            includeInserts: $('optInserts').checked,
            includeUpdates: $('optUpdates').checked,
            includeDeletes: $('optDeletes').checked,
            maxRowsPerTable: parseInt($('rowLimit').value, 10) || 0,
            singleTransaction: $('optSingleTx') ? $('optSingleTx').checked : false
        };
    }

    function requireSelection() {
        if (!state.diffId) {
            DBM.toast('请先完成一次数据比对', 'warn');
            return false;
        }
        if (!state.selected.size) {
            DBM.toast('请先在左侧勾选需要同步的表', 'warn');
            return false;
        }
        if (!$('optInserts').checked && !$('optUpdates').checked && !$('optDeletes').checked) {
            DBM.toast('请至少启用一种同步类型（新增 / 更新 / 删除）', 'warn');
            return false;
        }
        const target = profileById($('newProfile').value);
        if (!target) {
            DBM.toast('请选择新数据库连接', 'warn');
            return false;
        }
        if (target.role === 'OLD' || target.readOnly) {
            DBM.toast('「' + DBM.profileLabel(target) + '」是只读连接，不能作为同步目标。' +
                '请重新选择可写的「旧库副本」连接（或先到「备份还原副本」生成副本）。', 'error', 9000);
            return false;
        }
        return true;
    }

    /** 预警列表折叠展示，避免长提示把语句预览挤出视口。 */
    function warnDetails(title, list) {
        const all = (list || []).filter(Boolean);
        if (!all.length) return '';
        const html = '<ul>' + all.map(w => '<li>' + esc(w) + '</li>').join('') + '</ul>';
        return '<details class="warn-details"><summary>' + esc(title) + '（' + all.length +
            ' 条，点击展开）</summary>' + html + '</details>';
    }

    function statementsPreview(list, limit) {
        if (!list || !list.length) return '<div class="muted fs-12">没有可执行的语句。</div>';
        const shown = list.slice(0, limit || 30);
        return '<div class="code code--wrap"><span>' + shown.map(s =>
            '<span class="code__line">' + esc(s.sql) + '</span>').join('') + '</span></div>' +
            (list.length > shown.length
                ? '<div class="fs-12 muted mt-8">仅预览前 ' + shown.length + ' 条，共 ' + list.length +
                ' 条；完整脚本请下载。</div>' : '');
    }

    /* ------------------------------------------------------------- 导出脚本 */
    async function exportScript() {
        if (!requireSelection()) return;
        const btn = $('btnExport');
        DBM.setBusy(btn, true, '生成中');
        try {
            const res = await DBM.post('/api/data/script', buildSelectionBody());
            const warnCount = (res.warnings || []).length;
            const body =
                '<div class="alert alert--ok mb-12"><i class="bi bi-check-circle"></i>' +
                '<div class="alert__body"><div class="alert__title">数据同步脚本已生成</div>' +
                '目标库 <span class="mono">' + esc(res.targetDatabase) + '</span> · 共 ' +
                num(res.statementCount) + ' 条语句</div></div>' +
                '<div class="summary-grid mb-12">' +
                '<div class="summary-cell"><div class="summary-cell__label">语句数</div>' +
                '<div class="summary-cell__value">' + num(res.statementCount) + '</div></div>' +
                '<div class="summary-cell"><div class="summary-cell__label">高风险</div>' +
                '<div class="summary-cell__value text-danger">' + num((res.byRisk || {}).HIGH || 0) + '</div></div>' +
                '</div>' +
                '<div class="field__label mb-8">语句预览</div>' + statementsPreview(res.preview, 30) +
                (warnCount ? warnDetails('生成提示', res.warnings) : '');
            DBM.modal({
                title: '数据同步脚本',
                icon: 'bi-filetype-sql',
                size: 'modal--wide',
                body: body,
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

    /* ------------------------------------------------------------- 同步数据 */
    async function applyData() {
        if (!requireSelection()) return;
        const btn = $('btnApply');
        DBM.setBusy(btn, true, '预检中');
        try {
            const payload = buildSelectionBody();
            try {
                const pre = await DBM.post('/api/data/apply/precheck', payload);
                if (pre && (pre.conflicts || []).length) {
                    const ok = await DBM.precheckConflict({
                        pre: pre,
                        confirmText: '仍然继续同步',
                        intro: '以下表的待插入行，其唯一键值在待升级库中已存在（数据比对按主键匹配，不会发现这类冲突；同步时可能失败）：'
                    });
                    if (!ok) return;
                } else if (pre && pre.truncated) {
                    DBM.toast('唯一键预检只覆盖了部分表（' + num(pre.checkedTables) + '/' +
                        num(pre.candidateTables) + ' 张），同步时仍可能遇到唯一键冲突。', 'warn', 7000);
                }
            } catch (precheckError) {
                DBM.toast('唯一键预检未完成：' + (precheckError && precheckError.message
                    ? precheckError.message : '接口异常') + '（同步仍可继续）', 'warn', 7000);
            }
            DBM.setBusy(btn, true, '准备中');
            if ($('optDeletes').checked) {
                const ok = await DBM.confirm({
                    title: '确认同步删除行？',
                    message: '你启用了「同步删除行」：待升级库中多出的行将被删除。该操作不可撤销，请确认差异已经核对。',
                    tone: 'danger',
                    confirmText: '继续',
                    cancelText: '取消'
                });
                if (!ok) return;
            }
            const prep = await DBM.post('/api/data/apply/prepare', payload);
            showApplyConfirm(prep, payload);
        } catch (e) {
            DBM.error(e);
        } finally {
            DBM.setBusy(btn, false);
        }
    }

    function showApplyConfirm(prep, payload) {
        const warnCount = (prep.warnings || []).length;
        const html =
            '<div class="alert alert--warn mb-12"><i class="bi bi-exclamation-triangle"></i>' +
            '<div class="alert__body"><div class="alert__title">即将把基准库数据同步到待升级库</div>' +
            '目标：<span class="mono">' + esc(prep.targetProfileName) + '</span> / 数据库 <span class="mono">' +
            esc(prep.targetDatabase) + '</span>；涉及 <strong>' + num(prep.tableCount) + '</strong> 张表。' +
            '基准库不会被修改。</div></div>' +
            '<div class="summary-grid mb-12">' +
            '<div class="summary-cell"><div class="summary-cell__label">新增行</div>' +
            '<div class="summary-cell__value text-ok">' + num(prep.inserts) + '</div></div>' +
            '<div class="summary-cell"><div class="summary-cell__label">更新行</div>' +
            '<div class="summary-cell__value text-warn">' + num(prep.updates) + '</div></div>' +
            '<div class="summary-cell"><div class="summary-cell__label">删除行</div>' +
            '<div class="summary-cell__value text-danger">' + num(prep.deletes) + '</div></div>' +
            '<div class="summary-cell"><div class="summary-cell__label">表数</div>' +
            '<div class="summary-cell__value">' + num(prep.tableCount) + '</div></div>' +
            '</div>' +
            '<div class="field mb-12"><label class="field__label">请输入目标库名 <span class="mono fw-600">' +
            esc(prep.targetDatabase) + '</span> 以确认同步</label>' +
            '<input class="input input--mono" id="applyTyping" autocomplete="off" spellcheck="false" autofocus ' +
            'placeholder="' + esc(prep.targetDatabase) + '"></div>' +
            (prep.highRisk ? '<div class="alert alert--danger mb-12"><i class="bi bi-shield-exclamation"></i>' +
                '<div class="alert__body"><div class="alert__title">高风险操作</div>' +
                '本次同步包含删除或高风险变更，请确认已在备份库 / 测试库验证。</div></div>' : '') +
            (payload && payload.singleTransaction
                ? '<div class="alert alert--info mb-12"><i class="bi bi-collection"></i>' +
                '<div class="alert__body"><div class="alert__title">整库单事务模式</div>' +
                '本次同步的全部表放进一个事务：任意表失败都会回滚本次已同步的全部数据（大库会长时间锁表，请确认目标库是副本）。</div></div>'
                : '') +
            (warnCount ? warnDetails('执行提示', prep.warnings) : '');

        DBM.modal({
            title: '确认数据同步',
            icon: 'bi-database-check',
            size: 'modal--wide',
            danger: true,
            body: html,
            confirmText: '确认同步',
            cancelText: '取消',
            confirmClass: 'btn--danger',
            onConfirm: async () => {
                const input = $('applyTyping');
                const typed = ((input && input.value) || '').trim();
                if (!typed) {
                    DBM.toast('请先输入目标库名「' + prep.targetDatabase + '」再确认同步', 'warn');
                    if (input) { input.focus(); }
                    return false;
                }
                if (typed !== prep.targetDatabase) {
                    DBM.toast('输入的数据库名与目标库不一致，请重新输入', 'warn');
                    if (input) { input.focus(); input.select(); }
                    return false;
                }
                try {
                    const res = await DBM.post('/api/data/apply', Object.assign({}, payload, { token: prep.token }));
                    DBM.toast('数据同步任务已提交', 'ok');
                    bindJobPanel(res.jobId, {
                        onDone: (job) => {
                            DBM.toast('数据同步完成：' + (job.message || ''), 'ok');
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
            const list = await DBM.get('/api/data/diffs');
            const body = $('historyBody');
            if (!list || !list.length) {
                body.innerHTML = '<tr><td colspan="8" class="table-empty"><i class="bi bi-inbox"></i> 暂无历史比对</td></tr>';
                return;
            }
            body.innerHTML = list.map(d => '<tr>' +
                '<td class="mono fs-12">' + esc(fmtTime(d.createdAt)) + '</td>' +
                '<td class="fs-12">' + esc(d.oldProfileName || d.oldProfileId || '—') +
                ' <i class="bi bi-arrow-right"></i> ' + esc(d.newProfileName || d.newProfileId || '—') + '</td>' +
                '<td class="num">' + num(d.tablesCompared || 0) + '</td>' +
                '<td class="num">' + num(d.tablesWithDiff || 0) + '</td>' +
                '<td class="num text-ok">' + num(d.totalInserted || 0) + '</td>' +
                '<td class="num text-warn">' + num(d.totalUpdated || 0) + '</td>' +
                '<td class="num text-danger">' + num(d.totalDeleted || 0) + '</td>' +
                '<td><button type="button" class="btn btn--xs btn--ghost" data-history-id="' +
                esc(d.id) + '"><i class="bi bi-eye"></i> 查看</button></td>' +
                '</tr>').join('');
            body.querySelectorAll('[data-history-id]').forEach(btn => {
                btn.addEventListener('click', async () => {
                    DBM.setBusy(btn, true, '加载');
                    try {
                        await loadDiff(btn.getAttribute('data-history-id'));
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

    /* ----------------------------------------------------------------- 说明 */
    function showGuide() {
        DBM.modal({
            title: '数据比对使用说明',
            icon: 'bi-question-circle',
            size: 'modal--wide',
            showFooter: false,
            body:
                '<div class="field__label mb-8">这个页面做什么</div>' +
                '<p class="fs-12" style="line-height:1.9;margin:0 0 4px">' +
                '以主键（或唯一键）逐行比对<strong>基准库</strong>与<strong>待升级库</strong>的数据差异，区分' +
                '<strong>待插入行、待更新行、待删除行</strong>。差异明细写入本地文件，界面按页查看；' +
                '可以导出为 SQL 脚本，也可以把差异同步到待升级库（演练时建议先同步到旧库副本）。' +
                '</p>' +
                '<div class="field__label mt-16 mb-8">比对原理</div>' +
                '<ul class="fs-12" style="padding-left:18px;line-height:1.9">' +
                '<li>以<strong>主键 / 全非空唯一键</strong>为基准，把两边数据排序后做流式归并比对，内存占用小。</li>' +
                '<li><span class="badge badge--soft-ok">+</span> 新增行：基准库有、待升级库没有；' +
                '<span class="badge badge--soft-warn">~</span> 更新行：主键相同但列值不同；' +
                '<span class="badge badge--soft-danger">-</span> 删除行：待升级库多出的行。</li>' +
                '<li>没有主键的表会标记为<strong>无主键</strong>并跳过行级比对，需要人工处理。</li>' +
                '</ul>' +
                '<div class="field__label mt-16 mb-8">同步方向</div>' +
                '<div class="alert alert--info"><i class="bi bi-arrow-left-right"></i>' +
                '<div class="alert__body">以基准库为准，把基准库数据写入待升级库：新增行 = 插入基准库的行，' +
                '更新行 = 用基准库的值覆盖待升级库，删除行默认不动（需要手动开启）。基准库永远只读。</div></div>' +
                '<div class="field__label mt-16 mb-8">安全建议</div>' +
                '<ol class="fs-12" style="padding-left:18px;line-height:1.9">' +
                '<li>先在「备份 / 复制库」把旧库（或任意库）复制成副本，把副本配置成新连接做试跑。</li>' +
                '<li>先用「导出 SQL 脚本」人工核对，再选择直接同步。</li>' +
                '<li>删除行与截断表属于高风险，确认差异后再开启。</li>' +
                '</ol>'
        });
    }

    /* ----------------------------------------------------------------- 事件 */
    function bindEvents() {
        $('btnStart').addEventListener('click', startDiff);
        $('btnLoadTables').addEventListener('click', loadTables);
        $('btnPickTables').addEventListener('click', () => {
            if (!state.catalogLoaded) {
                loadTables();
                return;
            }
            $('tablesCard').classList.toggle('hidden');
        });
        $('btnCloseTables').addEventListener('click', () => $('tablesCard').classList.add('hidden'));
        $('btnClearTables').addEventListener('click', () => {
            state.picked.clear();
            renderTablePicker();
        });
        $('btnRefreshHistory').addEventListener('click', loadHistory);
        $('btnRefreshHistory2').addEventListener('click', loadHistory);
        $('btnGuide').addEventListener('click', showGuide);
        $('btnExport').addEventListener('click', exportScript);
        $('btnApply').addEventListener('click', applyData);

        $('checkAllTables').addEventListener('change', () => {
            const checked = $('checkAllTables').checked;
            visibleCatalog().forEach(t => {
                if (checked) state.picked.add(t.key);
                else state.picked.delete(t.key);
            });
            renderTablePicker();
        });

        $('tablePickList').addEventListener('click', (ev) => {
            const box = ev.target.closest('.table-pick');
            const row = ev.target.closest('.obj-row');
            if (!row) return;
            const key = row.getAttribute('data-key');
            if (box) {
                if (box.checked) state.picked.add(key);
                else state.picked.delete(key);
            } else {
                if (state.picked.has(key)) state.picked.delete(key);
                else state.picked.add(key);
            }
            renderTablePicker();
        });

        $('tableSearch').addEventListener('input', DBM.debounce(() => {
            state.tableSearch = $('tableSearch').value.trim();
            renderTablePicker();
        }, 160));

        $('diffSearch').addEventListener('input', DBM.debounce(() => {
            state.search = $('diffSearch').value.trim();
            renderDiffList();
        }, 160));

        $('diffFilter').addEventListener('click', (ev) => {
            const btn = ev.target.closest('.segmented__item');
            if (!btn) return;
            state.filter = btn.getAttribute('data-filter');
            renderDiffList();
        });

        $('btnSelectDiff').addEventListener('click', () => {
            state.selected = new Set(state.tables
                .filter(t => t.hasDiff && t.hasKey && !t.ignored).map(t => t.key));
            renderDiffList();
        });

        // 全选 / 全不选：作用于「当前筛选/搜索结果里可见且可勾选」的表（含无差异表，便于按关键字批量操作）
        $('btnCheckAllVisible').addEventListener('click', () => {
            const rows = visibleTables().filter(t => t.hasKey && (state.filter === 'ignored' || !t.ignored));
            if (!rows.length) {
                DBM.toast('当前筛选结果里没有可勾选的表（无主键或已忽略的表不参与同步）', 'warn');
                return;
            }
            let added = 0;
            rows.forEach(t => {
                if (!state.selected.has(t.key)) {
                    state.selected.add(t.key);
                    added++;
                }
            });
            renderDiffList();
            DBM.toast(added
                ? '已按当前筛选结果勾选 ' + num(rows.length) + ' 张表'
                : '当前筛选结果里 ' + num(rows.length) + ' 张表已经全部勾选');
        });

        $('btnUncheckAllVisible').addEventListener('click', () => {
            const rows = visibleTables();
            const removed = rows.filter(t => state.selected.has(t.key)).length;
            rows.forEach(t => state.selected.delete(t.key));
            renderDiffList();
            DBM.toast(removed ? '已取消当前列表 ' + num(removed) + ' 张表的勾选' : '当前列表没有已勾选的表');
        });

        $('btnClearDirty').addEventListener('click', () => {
            state.selected.clear();
            renderDiffList();
        });

        // 批量忽略 / 移出忽略（写入比对结果，持久化；导出/同步/合并都会跳过已忽略表）
        async function setTablesIgnored(keys, ignored) {
            if (!keys.length) {
                DBM.toast(ignored ? '请先勾选要忽略的数据表' : '请先勾选要移出忽略的数据表', 'warn');
                return;
            }
            try {
                const res = await DBM.post('/api/data/diff/' + encodeURIComponent(state.diffId) +
                    '/tables/' + (ignored ? 'ignore' : 'unignore'), { tableKeys: keys });
                const set = new Set(keys);
                state.tables.forEach(t => { if (set.has(t.key)) t.ignored = ignored; });
                keys.forEach(k => state.selected.delete(k));
                if (state.activeKey && set.has(state.activeKey) && ignored) {
                    state.activeKey = null;
                    $('rowsEmpty').classList.remove('hidden');
                    $('rowsBody').classList.add('hidden');
                }
                renderDiffList();
                DBM.toast((ignored ? '已忽略 ' : '已移出忽略 ') + num(res.changed || keys.length) +
                    ' 张表' + (ignored ? '：不参与脚本生成 / 同步 / 合并' : '：恢复参与脚本生成 / 同步 / 合并'), 'ok', 4200);
            } catch (e) {
                DBM.error(e);
            }
        }

        function selectedOf(ignored) {
            return state.tables
                .filter(t => state.selected.has(t.key) && !!t.ignored === ignored)
                .map(t => t.key);
        }

        $('btnIgnoreSelected').addEventListener('click', () => {
            const keys = selectedOf(false);
            if (!keys.length) {
                DBM.toast('请先在差异表清单里勾选要忽略的表', 'warn');
                return;
            }
            DBM.confirm({
                title: '忽略已选数据表',
                message: '将忽略 <b>' + num(keys.length) + '</b> 张表：它们不再参与数据脚本导出、同步到待升级库和合并演练；' +
                    '可随时在「已忽略」里移出忽略恢复。',
                tone: 'warn',
                confirmText: '忽略这 ' + num(keys.length) + ' 张表'
            }).then((ok) => {
                if (ok) setTablesIgnored(keys, true);
            });
        });

        $('btnUnignoreSelected').addEventListener('click', () => {
            const keys = selectedOf(true);
            setTablesIgnored(keys, false);
        });

        // 差异表清单：点行看明细，点复选框只改勾选
        $('diffList').addEventListener('click', (ev) => {
            const box = ev.target.closest('.diff-check');
            const row = ev.target.closest('.obj-row');
            if (!row) return;
            const key = row.getAttribute('data-key');
            if (box) {
                if (box.checked) state.selected.add(key);
                else state.selected.delete(key);
                syncDiffCheckAll();
                return;
            }
            openTable(key);
        });

        $('rowsTbody').addEventListener('click', (ev) => {
            const tr = ev.target.closest('tr[data-idx]');
            if (!tr) return;
            const idx = Number(tr.getAttribute('data-idx'));
            const row = state.rows[idx];
            if (row) showRowDetail(row);
        });

        // 键盘可达性：焦点在行上时回车/空格打开明细
        $('rowsTbody').addEventListener('keydown', (ev) => {
            if (ev.key !== 'Enter' && ev.key !== ' ') return;
            const tr = ev.target.closest('tr[data-idx]');
            if (!tr) return;
            ev.preventDefault();
            const idx = Number(tr.getAttribute('data-idx'));
            const row = state.rows[idx];
            if (row) showRowDetail(row);
        });

        $('rowsTabs').addEventListener('click', (ev) => {
            const tab = ev.target.closest('.tab');
            if (!tab) return;
            const change = tab.getAttribute('data-tab');
            if (change === state.change) return;
            state.change = change;
            state.offset = 0;
            syncRowTabs();
            loadRows();
        });

        $('btnPrevPage').addEventListener('click', () => {
            if (state.offset <= 0) return;
            state.offset = Math.max(0, state.offset - state.limit);
            loadRows();
        });
        $('btnNextPage').addEventListener('click', () => {
            if (state.offset + state.limit >= state.total) return;
            state.offset += state.limit;
            loadRows();
        });

        ['optInserts', 'optUpdates', 'optDeletes'].forEach(id => {
            $(id).addEventListener('change', () => {
                updateSelectionSummary();
                if (id === 'optDeletes' && $('optDeletes').checked) {
                    DBM.toast('已启用「同步删除行」：待升级库多出的行将被删除，请谨慎操作', 'warn', 6000);
                }
            });
        });

        ['oldProfile', 'newProfile'].forEach(id => {
            $(id).addEventListener('change', () => {
                state.catalogLoaded = false;
                state.picked.clear();
                $('tablesHint').textContent = '未加载表清单：默认比对两边同名的全部表';
                $('tablesCard').classList.add('hidden');
            });
        });

        initDiffPager();
    }

    /* ------------------------------------------------------------------ 启动 */
    function queryParam(name) {
        const value = new URLSearchParams(window.location.search).get(name);
        return value ? value.trim() : '';
    }

    /** 深链/历史模式：收起「比对设置」，改为紧凑的历史条。 */
    function enterHistoryMode(brief) {
        const compareCard = $('compareCard');
        if (compareCard) compareCard.classList.add('hidden');
        $('tablesCard').classList.add('hidden');
        const bar = $('historyBar');
        bar.classList.remove('hidden');
        const oldName = (brief && brief.oldProfileName) || '基准库';
        const newName = (brief && brief.newProfileName) || '目标库';
        const when = brief && brief.createdAt ? String(brief.createdAt).slice(0, 19).replace('T', ' ') : '';
        const ins = Number((brief && brief.totalInserted) || 0);
        const upd = Number((brief && brief.totalUpdated) || 0);
        const del = Number((brief && brief.totalDeleted) || 0);
        $('historyBarText').textContent = '正在查看历史比对结果 · ' + oldName + ' → ' + newName +
            (when ? ' · ' + when : '') + ' · 新增 ' + num(ins) + ' · 更新 ' + num(upd) + ' · 删除 ' + num(del) +
            ' · 差异表 ' + num((brief && brief.tablesWithDiff) || 0) + ' 张';
        $('btnExitHistory').addEventListener('click', () => {
            window.location.href = '/data';
        });
    }

    document.addEventListener('DOMContentLoaded', () => {
        fillProfiles();
        bindEvents();
        loadHistory();
        if (!profiles.length) {
            DBM.toast('还没有连接配置，请先到「连接管理」添加基准库与待升级库', 'warn', 8000);
        }
        // 支持 /data?diff=<id>[&table=<key>][&change=INSERT|UPDATE|DELETE] 深链
        const deepLinkDiff = queryParam('diff');
        if (deepLinkDiff) {
            const table = queryParam('table');
            const change = queryParam('change').toUpperCase();
            loadDiff(deepLinkDiff).then(() => {
                // 历史/深链模式：把下拉对齐到本次比对的两个连接，避免「同步」按钮引用默认连接（可能是只读的正式旧库）
                const brief = state.brief || {};
                if (brief.oldProfileId && profiles.some(p => p.id === brief.oldProfileId)) $('oldProfile').value = brief.oldProfileId;
                if (brief.newProfileId && profiles.some(p => p.id === brief.newProfileId)) $('newProfile').value = brief.newProfileId;
                enterHistoryMode(state.brief);
                if (table) {
                    const brief = state.tables.find(t => t.key.toLowerCase() === table.toLowerCase());
                    if (brief) {
                        if (change && ['INSERT', 'UPDATE', 'DELETE'].includes(change)) state.change = change;
                        openTable(brief.key);
                    }
                }
            }).catch(e => showLoadError(e, deepLinkDiff));
        }
    });
})();
