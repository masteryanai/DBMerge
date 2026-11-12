(function () {
    'use strict';

    const $ = (id) => document.getElementById(id);
    const esc = (v) => DBM.escapeHtml(v === null || v === undefined ? '' : String(v));
    const num = (v) => (typeof v === 'number' ? v : Number(v) || 0);
    const bytes = (v) => DBM.fmtBytes(num(v));

    const state = {
        summary: null,
        activeKey: null,
        selected: {}, // categoryKey -> Set(ids)
        auditPage: 0,
        auditPageSize: 8
    };

    /* ------------------------------------------------------------ rendering */

    function renderStats() {
        const s = state.summary || {};
        $('statDataDir').textContent = s.dataDir || '-';
        $('statDataDir').title = s.dataDir || '';
        $('statTotal').textContent = bytes(s.totalBytes);
        $('statReclaimable').textContent = bytes(s.reclaimableBytes);
        $('statAudit').textContent = bytes(s.auditBytes);
        const running = num(s.runningJobs);
        $('statJobs').textContent = running > 0 ? running + ' 个' : '无';
        const hint = running > 0
            ? '有 ' + running + ' 个任务正在执行：清理时会跳过运行中的任务，任务历史只删除已完成的记录。'
            : '当前没有运行中的任务，可以放心清理。';
        $('statJobs').title = hint;
    }

    function categories() {
        return ((state.summary && state.summary.categories) || []);
    }

    function categoryOf(key) {
        return categories().find((c) => c.key === key) || null;
    }

    function renderTabs() {
        const tabs = $('categoryTabs');
        const visible = categories().filter((c) => !c.protected);
        if (!state.activeKey || !categoryOf(state.activeKey) || categoryOf(state.activeKey).protected) {
            state.activeKey = visible.length ? visible[0].key : null;
        }
        tabs.innerHTML = visible.map((c) => (
            '<button type="button" class="tab' + (c.key === state.activeKey ? ' is-active' : '') + '" data-key="' + esc(c.key) + '">'
            + esc(c.label)
            + ' <span class="tab__count">' + num(c.count) + '</span>'
            + '</button>'
        )).join('');
        tabs.querySelectorAll('[data-key]').forEach((btn) => {
            btn.addEventListener('click', () => {
                state.activeKey = btn.getAttribute('data-key');
                renderTabs();
                renderCategory();
            });
        });
    }

    function selectionOf(key) {
        if (!state.selected[key]) state.selected[key] = new Set();
        return state.selected[key];
    }

    function renderCategory() {
        const key = state.activeKey;
        const cat = key ? categoryOf(key) : null;
        if (!cat) {
            $('categoryToolbar').innerHTML = '';
            $('categoryBody').innerHTML = '<div class="empty"><div class="empty__icon"><i class="bi bi-check2-circle"></i></div><div class="empty__title">没有可清理的数据</div>'
                + '<div class="muted fs-12">工具当前没有保存任何比对结果、脚本或记录。</div></div>';
            return;
        }
        const selected = selectionOf(key);
        // 清掉已不存在的勾选
        const ids = new Set((cat.items || []).map((i) => i.id));
        Array.from(selected).forEach((id) => { if (!ids.has(id)) selected.delete(id); });

        const sub = $('categorySub');
        if (sub) sub.textContent = cat.description || '';
        $('categoryToolbar').innerHTML = ''
            + '<div class="cleanup-toolbar__info">共 <b>' + num(cat.count) + '</b> 项 · 占用 <b>' + bytes(cat.bytes) + '</b>'
            + ' · 已选 <b class="js-selected-count">' + selected.size + '</b> 项</div>'
            + '<div class="cleanup-toolbar__actions">'
            + '  <button type="button" class="btn btn--sm btn--ghost" id="btnCheckAll">全选</button>'
            + '  <button type="button" class="btn btn--sm btn--ghost" id="btnUncheckAll">全不选</button>'
            + '  <button type="button" class="btn btn--sm btn--ghost btn--danger-text" id="btnDeleteSelected"'
            + (selected.size ? '' : ' disabled') + '>删除选中</button>'
            + '  <button type="button" class="btn btn--sm btn--ghost btn--danger-text" id="btnClearCategory">清空本类</button>'
            + '</div>';

        $('categoryBody').innerHTML = cat.items && cat.items.length
            ? '<div class="table-wrap"><table class="table table--dense"><thead><tr>'
            + '<th class="text-center" style="width:40px"><input type="checkbox" id="checkAllRows"></th>'
            + '<th>名称 / 说明</th><th style="width:150px">创建时间</th><th style="width:110px">大小</th>'
            + '</tr></thead><tbody>'
            + cat.items.map((item) => (
                '<tr>'
                + '<td class="text-center"><input type="checkbox" class="js-row-check" data-id="' + esc(item.id) + '"'
                + (selected.has(item.id) ? ' checked' : '') + '></td>'
                + '<td><div class="mono fs-12">' + esc(item.title) + '</div>'
                + '<div class="muted fs-11">' + esc(item.subtitle) + '</div></td>'
                + '<td class="muted fs-12">' + esc(item.createdAtText || '-') + '</td>'
                + '<td class="muted fs-12">' + bytes(item.bytes) + '</td>'
                + '</tr>'
            )).join('')
            + '</tbody></table></div>'
            : '<div class="empty"><div class="empty__icon"><i class="bi bi-inbox"></i></div><div class="empty__title">此类下暂无数据</div></div>';

        bindCategoryEvents(cat, selected);
    }

    function bindCategoryEvents(cat, selected) {
        const rows = Array.from(document.querySelectorAll('#categoryBody .js-row-check'));
        const checkAll = $('checkAllRows');

        function refreshToolbar() {
            const count = document.querySelector('.js-selected-count');
            if (count) count.textContent = String(selected.size);
            const del = $('btnDeleteSelected');
            if (del) del.disabled = selected.size === 0;
            if (checkAll) {
                checkAll.checked = rows.length > 0 && rows.every((r) => r.checked);
                checkAll.indeterminate = !checkAll.checked && rows.some((r) => r.checked);
            }
        }

        rows.forEach((row) => {
            row.addEventListener('change', () => {
                const id = row.getAttribute('data-id');
                if (row.checked) selected.add(id); else selected.delete(id);
                refreshToolbar();
            });
        });
        if (checkAll) {
            checkAll.addEventListener('change', () => {
                rows.forEach((row) => {
                    row.checked = checkAll.checked;
                    const id = row.getAttribute('data-id');
                    if (checkAll.checked) selected.add(id); else selected.delete(id);
                });
                refreshToolbar();
            });
        }
        const btnCheckAll = $('btnCheckAll');
        if (btnCheckAll) {
            btnCheckAll.addEventListener('click', () => {
                rows.forEach((row) => { row.checked = true; selected.add(row.getAttribute('data-id')); });
                if (checkAll) checkAll.checked = true;
                refreshToolbar();
            });
        }
        const btnUncheckAll = $('btnUncheckAll');
        if (btnUncheckAll) {
            btnUncheckAll.addEventListener('click', () => {
                rows.forEach((row) => { row.checked = false; });
                selected.clear();
                if (checkAll) checkAll.checked = false;
                refreshToolbar();
            });
        }
        const btnDeleteSelected = $('btnDeleteSelected');
        if (btnDeleteSelected) {
            btnDeleteSelected.addEventListener('click', () => deleteIds(cat, Array.from(selected)));
        }
        const btnClearCategory = $('btnClearCategory');
        if (btnClearCategory) {
            btnClearCategory.addEventListener('click', () => {
                DBM.confirm({
                    title: '清空「' + cat.label + '」',
                    message: '将删除该分类下全部 ' + num(cat.count) + ' 项数据，约释放 ' + bytes(cat.bytes) + '。',
                    details: ['删除后无法恢复；相关的比对结果或脚本需要重新生成。'],
                    tone: 'danger',
                    confirmText: '清空本类'
                }).then((ok) => {
                    if (!ok) return;
                    post('/api/cleanup/delete', { category: cat.key, all: true }).then(afterDelete);
                });
            });
        }
        refreshToolbar();
    }

    function deleteIds(cat, ids) {
        const picked = (cat.items || []).filter((i) => ids.indexOf(i.id) >= 0);
        const total = picked.reduce((sum, i) => sum + num(i.bytes), 0);
        DBM.confirm({
            title: '删除选中的数据',
            message: '将从「' + cat.label + '」删除 ' + picked.length + ' 项，约释放 ' + bytes(total) + '。',
            details: picked.slice(0, 8).map((i) => i.title),
            tone: 'danger',
            confirmText: '删除'
        }).then((ok) => {
            if (!ok) return;
            post('/api/cleanup/delete', { category: cat.key, ids: ids }).then(afterDelete);
        });
    }

    function auditPageSize() {
        const host = $('auditBody');
        const card = $('auditCard');
        const avail = host ? host.clientHeight : 0;
        const size = avail ? Math.max(3, Math.floor((avail - 34 - 38) / 30)) : state.auditPageSize;
        state.auditPageSize = Math.min(200, Math.max(3, size));
        return state.auditPageSize;
    }

    function renderAudit() {
        const cat = categoryOf('audit');
        const host = $('auditBody');
        if (!cat) {
            host.innerHTML = '';
            return;
        }
        const clearBtn = $('btnAuditClear');
        clearBtn.onclick = () => {
            if (!cat.items || !cat.items.length) { DBM.toast('暂无审计日志可清空', 'info'); return; }
            DBM.confirm({
                title: '清空审计日志',
                message: '将删除全部 ' + num(cat.count) + ' 个审计日志文件，约释放 ' + bytes(cat.bytes) + '。',
                details: ['审计日志是「源库从未被修改」的追溯凭证，建议只在确认不再需要时删除。'],
                tone: 'danger',
                confirmText: '清空审计日志',
                requireTyping: '删除审计'
            }).then((ok) => {
                if (!ok) return;
                post('/api/cleanup/delete', { category: 'audit', ids: cat.items.map((i) => i.id) }).then(afterDelete);
            });
        };
        if (!cat.items || !cat.items.length) {
            host.innerHTML = '<div class="empty"><div class="empty__icon"><i class="bi bi-shield-check"></i></div><div class="empty__title">暂无审计日志</div></div>';
            return;
        }
        const size = auditPageSize();
        const total = cat.items.length;
        const pages = Math.max(1, Math.ceil(total / size));
        if (state.auditPage >= pages) state.auditPage = pages - 1;
        if (state.auditPage < 0) state.auditPage = 0;
        const start = state.auditPage * size;
        const rows = cat.items.slice(start, start + size);
        host.innerHTML = '<div class="table-wrap cleanup-audit-table"><table class="table table--dense"><thead><tr>'
            + '<th>文件名</th><th style="width:150px">日期</th><th style="width:110px">大小</th>'
            + '</tr></thead><tbody>'
            + rows.map((item) => (
                '<tr><td class="mono fs-12">' + esc(item.title) + '</td>'
                + '<td class="muted fs-12">' + esc(item.createdAtText || '-') + '</td>'
                + '<td class="muted fs-12">' + bytes(item.bytes) + '</td></tr>'
            )).join('')
            + '</tbody></table></div>'
            + '<div class="cleanup-pager">'
            + '<span class="muted fs-12">共 ' + total + ' 条</span>'
            + '<div class="cleanup-pager__nav">'
            + '<button type="button" class="btn btn--ghost btn--xs" data-audit-page="' + (state.auditPage - 1) + '"'
            + (state.auditPage <= 0 ? ' disabled' : '') + '><i class="bi bi-chevron-left"></i> 上一页</button>'
            + '<span class="fs-12">' + (state.auditPage + 1) + ' / ' + pages + '</span>'
            + '<button type="button" class="btn btn--ghost btn--xs" data-audit-page="' + (state.auditPage + 1) + '"'
            + (state.auditPage >= pages - 1 ? ' disabled' : '') + '>下一页 <i class="bi bi-chevron-right"></i></button>'
            + '</div></div>';
        host.querySelectorAll('[data-audit-page]').forEach((btn) => {
            btn.addEventListener('click', () => {
                const p = Number(btn.getAttribute('data-audit-page'));
                if (Number.isFinite(p)) { state.auditPage = p; renderAudit(); }
            });
        });
    }

    let auditResizeRaf = null;
    function watchAuditResize() {
        if (typeof ResizeObserver !== 'function') return;
        const target = $('auditCard');
        if (!target) return;
        const ro = new ResizeObserver(() => {
            if (auditResizeRaf) return;
            auditResizeRaf = requestAnimationFrame(() => {
                auditResizeRaf = null;
                const before = state.auditPageSize;
                if (auditPageSize() !== before) renderAudit();
            });
        });
        ro.observe(target);
    }

    /* -------------------------------------------------------------- actions */

    function post(url, body) {
        return DBM.post(url, body || {});
    }

    function afterDelete(result) {
        const freed = bytes(result && result.freedBytes);
        DBM.toast('已删除 ' + num(result && result.deleted) + ' 项，释放 ' + freed, 'success');
        state.selected = {};
        load();
    }

    function bindActions() {
        $('btnRefresh').addEventListener('click', load);
        $('btnPurge').addEventListener('click', () => {
            const s = state.summary || {};
            DBM.confirm({
                title: '一键清理可清理数据',
                message: '将删除全部可比对结果、脚本、合并记录、引导会话与已完成的任务历史，约释放 '
                    + bytes(s.reclaimableBytes) + '（默认保留审计日志）。',
                details: ['连接配置、密码与密钥不在清理范围内。', '删除后无法恢复，相关数据需要重新生成。'],
                tone: 'danger',
                confirmText: '开始清理',
                requireTyping: '清理'
            }).then((ok) => {
                if (!ok) return;
                post('/api/cleanup/purge', { includeAudit: false }).then((res) => {
                    DBM.toast('已清理 ' + num(res && res.deleted) + ' 项，释放 ' + bytes(res && res.freedBytes), 'success');
                    state.selected = {};
                    load();
                });
            });
        });
    }

    /* ----------------------------------------------------------------- load */

    let loading = false;

    function load() {
        if (loading) return;
        loading = true;
        $('categoryBody').innerHTML = '<div class="empty"><div class="empty__icon"><i class="bi bi-hourglass-split"></i></div><div class="empty__title">正在统计本地数据…</div></div>';
        fetch('/api/cleanup/summary', { headers: { Accept: 'application/json' } })
            .then((r) => {
                if (!r.ok) throw new Error('加载失败：HTTP ' + r.status);
                return r.json();
            })
            .then((data) => {
                state.summary = data;
                renderStats();
                renderTabs();
                renderCategory();
                renderAudit();
            })
            .catch((e) => {
                DBM.error(e);
                $('categoryBody').innerHTML = '<div class="empty"><div class="empty__icon"><i class="bi bi-exclamation-circle"></i></div><div class="empty__title">加载失败</div>'
                    + '<div class="muted fs-12">' + esc(e.message || e) + '</div></div>';
            })
            .finally(() => { loading = false; });
    }

    boot();

    function boot() {
        bindActions();
        watchAuditResize();
        load();
    }
})();
