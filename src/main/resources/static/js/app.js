/* ==========================================================================
   DBMerge 前端公共脚本
   - 与后端交互统一走 DBM.api / DBM.post（自动带上 JSON 与错误提示）
   - 危险操作统一走 DBM.confirmDanger（必须输入/勾选确认）
   - 长任务统一走 DBM.watchJob（轮询 /api/jobs/{id}）
   ========================================================================== */
(function (global) {
    'use strict';

    const DBM = {};

    /* ------------------------------------------------------------- utilities */
    DBM.escapeHtml = function (value) {
        if (value === null || value === undefined) return '';
        return String(value)
            .replace(/&/g, '&amp;')
            .replace(/</g, '&lt;')
            .replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;')
            .replace(/'/g, '&#39;');
    };

    DBM.fmtNumber = function (n) {
        if (n === null || n === undefined || n === '') return '—';
        const v = Number(n);
        if (!isFinite(v)) return String(n);
        return v.toLocaleString('zh-CN');
    };

    DBM.fmtBytes = function (bytes) {
        if (!bytes && bytes !== 0) return '—';
        const units = ['B', 'KB', 'MB', 'GB', 'TB'];
        let v = Number(bytes), i = 0;
        while (v >= 1024 && i < units.length - 1) { v /= 1024; i++; }
        return (i === 0 ? v : v.toFixed(v >= 100 ? 0 : 1)) + ' ' + units[i];
    };

    DBM.fmtDuration = function (ms) {
        if (ms === null || ms === undefined) return '—';
        const v = Number(ms);
        if (!isFinite(v)) return '—';
        if (v < 1000) return v + ' 毫秒';
        if (v < 60000) return (v / 1000).toFixed(1) + ' 秒';
        const m = Math.floor(v / 60000);
        const s = Math.round((v % 60000) / 1000);
        return m + ' 分 ' + s + ' 秒';
    };

    DBM.debounce = function (fn, wait) {
        let t = null;
        return function (...args) {
            clearTimeout(t);
            t = setTimeout(() => fn.apply(this, args), wait || 220);
        };
    };

    DBM.copyText = async function (text) {
        try {
            await navigator.clipboard.writeText(text);
            DBM.toast('已复制到剪贴板', 'ok');
        } catch (e) {
            const ta = document.createElement('textarea');
            ta.value = text;
            ta.style.position = 'fixed';
            ta.style.opacity = '0';
            document.body.appendChild(ta);
            ta.select();
            document.execCommand('copy');
            document.body.removeChild(ta);
            DBM.toast('已复制到剪贴板', 'ok');
        }
    };

    /* ------------------------------------------------------------------ http */
    DBM.api = async function (url, options) {
        const opt = Object.assign({ headers: {} }, options || {});
        opt.headers['Accept'] = 'application/json';
        if (opt.body && typeof opt.body !== 'string') {
            opt.headers['Content-Type'] = 'application/json';
            opt.body = JSON.stringify(opt.body);
        }
        const res = await fetch(url, opt);
        const text = await res.text();
        let data = null;
        if (text) {
            try { data = JSON.parse(text); } catch (e) { data = { ok: false, message: text }; }
        }
        if (!res.ok) {
            const msg = (data && (data.message || data.error)) || ('请求失败 (HTTP ' + res.status + ')');
            const err = new Error(msg);
            err.status = res.status;
            err.payload = data;
            throw err;
        }
        return data;
    };

    DBM.get = (url) => DBM.api(url, { method: 'GET' });
    DBM.post = (url, body) => DBM.api(url, { method: 'POST', body: body === undefined ? {} : body });

    /* ----------------------------------------------------------------- toast */
    DBM.toast = function (message, tone, timeout) {
        let stack = document.querySelector('.toast-stack');
        if (!stack) {
            stack = document.createElement('div');
            stack.className = 'toast-stack';
            document.body.appendChild(stack);
        }
        const icons = {
            ok: 'bi-check-circle-fill',
            error: 'bi-x-circle-fill',
            warn: 'bi-exclamation-triangle-fill',
            info: 'bi-info-circle-fill'
        };
        const t = document.createElement('div');
        t.className = 'toast toast--' + (tone || 'info');
        t.innerHTML = '<i class="bi ' + (icons[tone] || icons.info) + '"></i>' +
            '<div class="toast__msg"></div>' +
            '<button class="toast__close" aria-label="关闭">&times;</button>';
        t.querySelector('.toast__msg').textContent = message;
        const remove = () => {
            t.style.opacity = '0';
            t.style.transform = 'translateY(6px)';
            setTimeout(() => t.remove(), 160);
        };
        t.querySelector('.toast__close').addEventListener('click', remove);
        stack.appendChild(t);
        setTimeout(remove, timeout || (tone === 'error' ? 8000 : 3800));
        return t;
    };

    DBM.error = (e) => DBM.toast((e && e.message) || String(e), 'error', 9000);

    /* ----------------------------------------------------------------- modal */
    DBM.modal = function (options) {
        const opt = Object.assign({
            title: '提示',
            icon: 'bi-info-circle',
            size: '',
            body: '',
            confirmText: '确定',
            cancelText: '取消',
            confirmClass: 'btn--primary',
            showFooter: true,
            danger: false,
            onConfirm: null
        }, options || {});

        const backdrop = document.createElement('div');
        backdrop.className = 'modal-backdrop';
        backdrop.innerHTML =
            '<div class="modal ' + (opt.danger ? 'modal--danger ' : '') + opt.size + '" role="dialog" aria-modal="true">' +
            '  <div class="modal__head">' +
            '    <i class="bi ' + opt.icon + '"></i>' +
            '    <div class="modal__title"></div>' +
            '    <button class="modal__close" aria-label="关闭">&times;</button>' +
            '  </div>' +
            '  <div class="modal__body"></div>' +
            (opt.showFooter
                ? '  <div class="modal__foot">' +
                  '    <button class="btn btn--ghost" data-role="cancel"></button>' +
                  '    <button class="btn ' + opt.confirmClass + '" data-role="confirm"></button>' +
                  '  </div>'
                : '') +
            '</div>';
        backdrop.querySelector('.modal__title').textContent = opt.title;
        const body = backdrop.querySelector('.modal__body');
        if (typeof opt.body === 'string') body.innerHTML = opt.body;
        else if (opt.body) body.appendChild(opt.body);
        if (opt.showFooter) {
            const cancel = backdrop.querySelector('[data-role="cancel"]');
            const confirm = backdrop.querySelector('[data-role="confirm"]');
            cancel.textContent = opt.cancelText;
            confirm.textContent = opt.confirmText;
            cancel.addEventListener('click', () => close());
            confirm.addEventListener('click', async () => {
                if (!opt.onConfirm) { close(); return; }
                confirm.disabled = true;
                const old = confirm.innerHTML;
                confirm.innerHTML = '<span class="spinner"></span> 处理中';
                try {
                    const keep = await opt.onConfirm(close, body);
                    if (keep === false) return; // onConfirm handled it
                    close();
                } catch (e) {
                    DBM.error(e);
                } finally {
                    confirm.disabled = false;
                    confirm.innerHTML = old;
                }
            });
            // 单行输入框内按回车直接提交确认（中文输入法组合中不触发）
            body.addEventListener('keydown', (ev) => {
                if (ev.key !== 'Enter' || ev.isComposing) return;
                const target = ev.target;
                if (!target || target.tagName !== 'INPUT') return;
                ev.preventDefault();
                if (!confirm.disabled) confirm.click();
            });
        }
        backdrop.querySelector('.modal__close').addEventListener('click', () => close());
        backdrop.addEventListener('mousedown', (ev) => {
            if (ev.target === backdrop) close();
        });
        document.addEventListener('keydown', escHandler);

        function escHandler(ev) {
            if (ev.key === 'Escape') close();
        }

        function close() {
            document.removeEventListener('keydown', escHandler);
            backdrop.remove();
        }

        document.body.appendChild(backdrop);
        return { element: backdrop, body, close };
    };

    /* --------------------------------------------------------- confirm danger */
    /**
     * 危险操作确认框。tone: 'danger' | 'warn' | 'info'
     * 返回 Promise<boolean>
     */
    DBM.confirm = function (options) {
        const opt = Object.assign({
            title: '确认操作',
            message: '',
            details: [],
            tone: 'warn',
            size: '',
            confirmText: '确认执行',
            cancelText: '取消',
            requireTyping: null,   // 需要用户输入的文本（如数据库名）
            acknowledged: false,   // 是否必须勾选确认
            ackText: '我已确认上述影响，并理解该操作不可撤销。'
        }, options || {});

        return new Promise((resolve) => {
            const icon = opt.tone === 'danger' ? 'bi-exclamation-octagon'
                : opt.tone === 'warn' ? 'bi-exclamation-triangle' : 'bi-info-circle';
            const items = (opt.details || []).map(d =>
                '<li><i class="bi bi-arrow-return-right"></i><span>' + d + '</span></li>').join('');
            let html = '';
            if (opt.message) {
                html += '<div class="alert alert--' +
                    (opt.tone === 'danger' ? 'danger' : opt.tone === 'warn' ? 'warn' : 'info') +
                    ' mb-12"><i class="bi ' + icon + '"></i><div class="alert__body">' +
                    opt.message + '</div></div>';
            }
            if (items) {
                html += '<div class="mb-12"><div class="field__label mb-8">本次操作将产生以下影响</div>' +
                    '<ul class="confirm-list">' + items + '</ul></div>';
            }
            if (opt.requireTyping) {
                html += '<div class="field mb-12"><label class="field__label">' +
                    '请输入 <span class="mono fw-600">' + DBM.escapeHtml(opt.requireTyping) +
                    '</span> 以继续</label>' +
                    '<input class="input mono" data-role="typing" autocomplete="off" spellcheck="false"></div>';
            }
            if (opt.acknowledged) {
                html += '<label class="checkbox"><input type="checkbox" data-role="ack">' +
                    '<span>' + opt.ackText + '</span></label>';
            }

            const m = DBM.modal({
                title: opt.title,
                icon: icon,
                size: opt.size,
                body: html,
                danger: opt.tone === 'danger',
                confirmText: opt.confirmText,
                cancelText: opt.cancelText,
                confirmClass: opt.tone === 'danger' ? 'btn--danger' : 'btn--primary',
                onConfirm: (close) => {
                    if (opt.requireTyping) {
                        const typed = m.body.querySelector('[data-role="typing"]').value.trim();
                        if (typed !== opt.requireTyping) {
                            DBM.toast('输入不一致，请重新输入', 'warn');
                            return false;
                        }
                    }
                    if (opt.acknowledged) {
                        const ack = m.body.querySelector('[data-role="ack"]');
                        if (!ack.checked) {
                            DBM.toast('请先勾选确认项', 'warn');
                            return false;
                        }
                    }
                    resolve(true);
                    return true;
                }
            });
            // 取消 / ESC / 点击遮罩都视为取消
            const observer = new MutationObserver(() => {
                if (!document.body.contains(m.element)) {
                    observer.disconnect();
                    resolve(false);
                }
            });
            observer.observe(document.body, { childList: true });
        });
    };

    /* ------------------------------------------------- unique-key precheck dialog */
    /**
     * 唯一键冲突确认框：数据比对页与合并引导共用同一套渲染与文案。
     * pre: { conflicts:[{table,indexName,conflictRows,sampleKey}], truncated, checkedTables, candidateTables }
     * 返回 Promise<boolean>：true=继续执行，false=取消。
     */
    DBM.precheckConflict = function (options) {
        const opt = Object.assign({
            pre: null,
            title: '检测到唯一键冲突',
            intro: '以下表的待插入行，其唯一键值在待升级库中已存在（数据比对按主键匹配，无法在比对阶段发现）：',
            confirmText: '仍然继续',
            cancelText: '取消',
            decidedTitle: '唯一键冲突已按裁决处理',
            decidedIntro: '全部唯一键冲突都已人工裁决，执行时将按裁决处理：'
        }, options || {});
        const pre = opt.pre || {};
        const conflicts = pre.conflicts || [];
        const decidedRows = Number(pre.decidedRows || 0);
        const decidedGroups = Number(pre.decidedGroups || 0);
        if (!conflicts.length && decidedRows <= 0) return Promise.resolve(true);

        function fmt(n) { return Number(n || 0).toLocaleString('en-US'); }
        function modeSummary() {
            const byMode = pre.decidedRowsByMode || {};
            const parts = [];
            if (byMode.UPDATE_BY_UK) parts.push('按唯一键更新 ' + fmt(byMode.UPDATE_BY_UK) + ' 行');
            if (byMode.REMAP_PK) parts.push('主键重映射 ' + fmt(byMode.REMAP_PK) + ' 行');
            return parts.join('、');
        }
        const decidedNote = decidedRows > 0
            ? '<div class="mb-8"><span class="badge badge--success">已裁决</span> ' +
                fmt(decidedGroups) + ' 组 / ' + fmt(decidedRows) + ' 行冲突' +
                (modeSummary() ? '（' + modeSummary() + '）' : '') +
                '，执行时将按裁决处理。</div>'
            : '';

        const max = 6;
        let rows = conflicts.slice(0, max).map(function (item) {
            return '<div class="precheck-list__row">' +
                '<div class="precheck-list__head">' +
                '<b class="mono">' + DBM.escapeHtml(item.table || '') + '</b>' +
                '<span style="color:var(--muted)">索引 ' + DBM.escapeHtml(item.indexName || '—') + '</span>' +
                '<span class="badge badge--warn">约 ' + fmt(item.conflictRows) + ' 行</span>' +
                '</div>' +
                '<div class="precheck-list__key mono">样例 ' + DBM.escapeHtml(item.sampleKey || '—') + '</div>' +
                '</div>';
        }).join('');
        if (conflicts.length > max) {
            rows += '<div class="precheck-list__more">… 共 ' + fmt(conflicts.length) +
                ' 处冲突，仅列出前 ' + max + ' 处</div>';
        }

        if (!conflicts.length) {
            let info = decidedNote;
            info += '<div class="mt-8" style="color:var(--muted)">若待升级库在你裁决之后又被写入，' +
                '执行仍可能报唯一键错误并回滚该表；建议执行后复查。</div>';
            return DBM.confirm({
                title: opt.decidedTitle,
                message: info,
                tone: 'info',
                size: 'modal--wide',
                confirmText: opt.confirmText === '仍然继续' ? '继续执行' : opt.confirmText,
                cancelText: opt.cancelText
            });
        }

        let message = decidedNote + '<div class="mb-8">' + opt.intro + '</div>' +
            '<div class="precheck-list">' + rows + '</div>';
        if (pre.truncated) {
            message += '<div class="mt-8" style="color:var(--muted)">预检只覆盖了部分表（' +
                fmt(pre.checkedTables) + '/' + fmt(pre.candidateTables) + ' 张），仍可能有其它冲突。</div>';
        }
        message += '<div class="mt-8" style="color:var(--muted)">以上仍未裁决的冲突会在运行期报唯一键错误并回滚；' +
            '建议先排除这些表、清理冲突行，或到「唯一键冲突裁决」面板处理后再执行。</div>';

        return DBM.confirm({
            title: opt.title,
            message: message,
            tone: 'danger',
            size: 'modal--wide',
            confirmText: opt.confirmText,
            cancelText: opt.cancelText
        });
    };

    /* -------------------------------------------------------------- job watch */
    /**
     * 轮询任务进度。
     * opts: { interval, onUpdate(job), onDone(job), onFail(job), onCancel(job) }
     * 返回 { stop() }
     */
    DBM.watchJob = function (jobId, opts) {
        const o = Object.assign({ interval: 700 }, opts || {});
        let stopped = false;
        let timer = null;

        async function tick() {
            if (stopped) return;
            try {
                const job = await DBM.get('/api/jobs/' + encodeURIComponent(jobId));
                if (stopped) return;
                if (o.onUpdate) o.onUpdate(job);
                if (job.status === 'SUCCESS') { stopped = true; if (o.onDone) o.onDone(job); return; }
                if (job.status === 'FAILED') { stopped = true; if (o.onFail) o.onFail(job); return; }
                if (job.status === 'CANCELLED') { stopped = true; if (o.onCancel) o.onCancel(job); return; }
            } catch (e) {
                if (o.onError) o.onError(e);
            }
            if (!stopped) timer = setTimeout(tick, o.interval);
        }

        tick();
        return {
            stop: function () { stopped = true; clearTimeout(timer); }
        };
    };

    /** 把一个任务进度渲染到容器里（通用组件）。 */
    DBM.renderJobProgress = function (container, job) {
        if (!container) return;
        const statusMap = {
            QUEUED: ['排队中', 'badge--muted', 'bi-hourglass'],
            RUNNING: ['执行中', 'badge--brand', 'bi-arrow-repeat'],
            SUCCESS: ['成功', 'badge--ok', 'bi-check-circle'],
            FAILED: ['失败', 'badge--danger', 'bi-x-circle'],
            CANCELLED: ['已取消', 'badge--warn', 'bi-slash-circle']
        };
        const s = statusMap[job.status] || ['未知', 'badge--muted', 'bi-question'];
        const pct = (typeof job.percent === 'number' && job.percent >= 0)
            ? job.percent
            : (job.total > 0 ? Math.round((job.progress || 0) * 100 / job.total) : 0);
        const barClass = job.status === 'FAILED' ? ' progress__bar--warn'
            : job.status === 'SUCCESS' ? ' progress__bar--ok' : '';
        container.innerHTML =
            '<div class="flex-row mb-8">' +
            '<span class="badge ' + s[1] + '"><i class="bi ' + s[2] +
            (job.status === 'RUNNING' ? ' spin' : '') + '"></i>' + s[0] + '</span>' +
            '<span class="fs-12 muted ellipsis" style="flex:1 1 auto">' +
            DBM.escapeHtml(job.message || '') + '</span>' +
            '<span class="fs-11 muted-2">' + pct + '%</span></div>' +
            '<div class="progress"><div class="progress__bar' + barClass +
            '" style="width:' + pct + '%"></div></div>' +
            (job.total ? '<div class="fs-11 muted-2 mt-8">' +
                DBM.fmtNumber(job.progress) + ' / ' + DBM.fmtNumber(job.total) + '</div>' : '');
    };

    /* ------------------------------------------------------------ table filter */
    DBM.bindTableFilter = function (input, tableSelector) {
        if (!input) return;
        input.addEventListener('input', DBM.debounce(() => {
            const q = input.value.trim().toLowerCase();
            document.querySelectorAll(tableSelector + ' tbody tr').forEach(tr => {
                tr.style.display = !q || tr.textContent.toLowerCase().includes(q) ? '' : 'none';
            });
        }, 160));
    };

    /* ---------------------------------------------------------------- tabs */
    DBM.bindTabs = function (scope) {
        const root = scope || document;
        root.querySelectorAll('[data-tabs]').forEach(box => {
            const tabs = box.querySelectorAll('.tab');
            const panes = box.querySelectorAll('[data-pane]');
            tabs.forEach(tab => {
                tab.addEventListener('click', () => {
                    tabs.forEach(t => t.classList.remove('is-active'));
                    tab.classList.add('is-active');
                    const target = tab.getAttribute('data-target');
                    panes.forEach(p => {
                        p.classList.toggle('hidden', p.getAttribute('data-pane') !== target);
                    });
                });
            });
        });
    };

    /* --------------------------------------------------------------- selects */
    DBM.selectedValues = function (selector) {
        return Array.from(document.querySelectorAll(selector + ':checked')).map(el => el.value);
    };

    /** 全选 / 反选 checkbox 列表 */
    DBM.bindCheckAll = function (allSelector, itemSelector, onChange) {
        const all = document.querySelector(allSelector);
        const items = () => Array.from(document.querySelectorAll(itemSelector));
        if (all) {
            all.addEventListener('change', () => {
                items().forEach(i => { i.checked = all.checked; });
                if (onChange) onChange();
            });
        }
        items().forEach(i => i.addEventListener('change', () => {
            if (all) {
                const list = items();
                all.checked = list.length > 0 && list.every(x => x.checked);
                all.indeterminate = !all.checked && list.some(x => x.checked);
            }
            if (onChange) onChange();
        }));
    };

    /* --------------------------------------------------------------- shortcuts */
    DBM.bindShortcuts = function (map) {
        document.addEventListener('keydown', (ev) => {
            const tag = (ev.target.tagName || '').toLowerCase();
            if (tag === 'input' || tag === 'textarea' || tag === 'select') return;
            const key = (ev.ctrlKey || ev.metaKey ? 'ctrl+' : '') + ev.key.toLowerCase();
            const fn = map[key];
            if (fn) {
                ev.preventDefault();
                fn(ev);
            }
        });
    };

    /* ------------------------------------------------------------- form helpers */
    DBM.formToObject = function (form) {
        const out = {};
        new FormData(form).forEach((v, k) => {
            if (out[k] !== undefined) {
                out[k] = [].concat(out[k], v);
            } else {
                out[k] = v;
            }
        });
        return out;
    };

    DBM.setBusy = function (btn, busy, busyLabel) {
        if (!btn) return;
        if (busy) {
            btn.dataset._html = btn.innerHTML;
            btn.disabled = true;
            btn.innerHTML = '<span class="spinner"></span> ' + (busyLabel || '处理中');
        } else {
            btn.disabled = false;
            if (btn.dataset._html) btn.innerHTML = btn.dataset._html;
        }
    };

    /* ------------------------------------------------------------ safety banner */
    DBM.guardWrite = async function (options) {
        // 所有写操作前统一确认；返回 true 才继续
        return DBM.confirm(options);
    };

    /* --------------------------------------------------- 连接配置统一标签格式 */
    // 统一格式：[正式旧库] 名称 · 数据类型 [· 数据库]
    // 名称里已包含数据库名时不再重复追加，避免重复追加数据库名。
    // 四种类型：正式旧库 / 基准库 / 旧库副本 / 其他连接（后端 ProfileViews.roleShortLabel 同源）
    DBM.roleTag = function (role) {
        if (role === 'OLD') return '正式旧库';
        if (role === 'NEW') return '基准库';
        if (role === 'REPLICA') return '旧库副本';
        return '其他连接';
    };

    DBM.profileLabel = function (profile) {
        if (!profile) return '-';
        const p = profile;
        const name = p.displayName || p.name || p.id || '未命名连接';
        const dbType = p.dbTypeLabel || p.dbType || '';
        const db = p.database == null ? '' : String(p.database);
        const lower = name.toLowerCase();
        const parts = ['[' + (p.roleShortLabel || DBM.roleTag(p.role)) + '] ' + name];
        if (dbType) parts.push(dbType);
        if (db && lower.indexOf(db.toLowerCase()) < 0) parts.push(db);
        return parts.join(' · ');
    };

    // 去掉连接名末尾的括号描述（「scc（旧库 · 待升级）」→「scc」）
    DBM.stripTrailingBracket = function (text) {
        var s = String(text == null ? '' : text).trim();
        if (!s) return s;
        var pairs = { '）': '（', ')': '(' };
        var close = s.charAt(s.length - 1);
        var open = pairs[close];
        if (!open) return s;
        var depth = 0;
        for (var i = s.length - 1; i >= 0; i--) {
            var ch = s.charAt(i);
            if (ch === close) {
                depth++;
            } else if (ch === open) {
                depth--;
                if (depth === 0) {
                    var head = s.slice(0, i).trim();
                    return head || s;
                }
            }
        }
        return s;
    };

    // 下拉选项专用：只保留「角色标签 + 连接名」，不再拼接库名/类型等冗长说明
    DBM.profileOptionLabel = function (profile) {
        if (!profile) return '-';
        var p = profile;
        var name = DBM.stripTrailingBracket(p.displayName || p.name || p.id || '未命名连接');
        var tag = p.roleShortLabel || DBM.roleTag(p.role);
        return tag ? '[' + tag + '] ' + name : name;
    };

    DBM.profileLockBadge = function (profile) {
        if (!profile) return '';
        return profile.readOnly
            ? '<span class="badge badge--muted">只读</span>'
            : '<span class="badge badge--soft-warn">可写</span>';
    };

    /* ------------------------------------------------- 标签页框架（iframe 内嵌） */
    // 主框架里每个菜单页以标签页 + iframe(?embed=1) 打开：切页不整页刷新、
    // 同一菜单只保留一个标签、标签可关闭、刷新后恢复、地址栏 #/path?query 同步可直达。
    const TAB_MENU = {
        '/': { title: '仪表盘', icon: 'bi-grid-1x2', nav: 'dashboard' },
        '/guide': { title: '合并引导', icon: 'bi-signpost-split', nav: 'guide' },
        '/schema': { title: '表结构比对', icon: 'bi-diagram-3', nav: 'schema' },
        '/data': { title: '数据比对', icon: 'bi-table', nav: 'data' },
        '/merge': { title: '合并向导（旧版）', icon: 'bi-steps', nav: 'merge' },
        '/copy': { title: '备份还原副本', icon: 'bi-files', nav: 'copy' },
        '/connections': { title: '连接管理', icon: 'bi-plug', nav: 'connections' },
        '/jobs': { title: '任务中心', icon: 'bi-activity', nav: 'jobs' },
        '/cleanup': { title: '数据清理', icon: 'bi-trash3', nav: 'cleanup' },
        '/audit': { title: '审计与安全', icon: 'bi-shield-check', nav: 'audit' },
        '/help': { title: '使用说明', icon: 'bi-question-circle', nav: 'help' }
    };
    const TAB_STORAGE_KEY = 'dbm.tabs.v1';

    function tabKeyOf(pathname) {
        const p = String(pathname || '/').replace(/\/+$/, '');
        return p === '' ? '/' : p;
    }

    function tabMenuMeta(key) {
        return TAB_MENU[key] || { title: key, icon: 'bi-window', nav: '' };
    }

    function tabNormalizeUrl(url) {
        const u = new URL(url, global.location.origin);
        u.searchParams.delete('embed');
        const search = u.searchParams.toString();
        return u.pathname + (search ? '?' + search : '');
    }

    function tabEmbedUrl(url) {
        if (/([?&])embed=1(?:&|$)/.test(url)) return url;
        return url + (url.indexOf('?') >= 0 ? '&' : '?') + 'embed=1';
    }

    // 内嵌页面：把指向菜单页的链接转交给外层主框架开标签（避免 iframe 内整页跳转）
    (function installEmbedLinkBridge() {
        if (!global.DBM_EMBED) return;
        document.addEventListener('click', function (ev) {
            const anchor = ev.target && ev.target.closest ? ev.target.closest('a[href]') : null;
            if (!anchor) return;
            const href = anchor.getAttribute('href');
            if (!href || href.charAt(0) === '#' || anchor.target === '_blank'
                || anchor.hasAttribute('download')) return;
            let url;
            try { url = new URL(href, global.location.href); } catch (e) { return; }
            if (url.origin !== global.location.origin) return;
            const key = tabKeyOf(url.pathname);
            if (!TAB_MENU[key]) return;
            ev.preventDefault();
            const target = key + url.search;
            if (global.parent && global.parent !== global) {
                global.parent.postMessage({
                    type: 'dbm:tab-open', url: target, title: tabMenuMeta(key).title
                }, global.location.origin);
            } else {
                global.location.href = target;
            }
        }, true);
    })();

    DBM.openInTab = function (url, title) {
        if (!url) return;
        if (global.DBM_EMBED) {
            if (global.parent && global.parent !== global) {
                global.parent.postMessage({
                    type: 'dbm:tab-open', url: url, title: title || ''
                }, global.location.origin);
            } else {
                global.location.href = url;
            }
            return;
        }
        if (DBM.tabs && DBM.tabs.open) DBM.tabs.open(url, title);
        else global.location.href = url;
    };


    // ------------------------------------------------------------- 骨架屏 HTML
    // 用法：DBM.skeleton('table', 6) / ('list') / ('cards') / ('detail')
    DBM.skeleton = function (kind, rows) {
        const n = rows || 5;
        const line = '<div class="sk-line"></div>';
        if (kind === 'list') {
            return '<div class="sk-list">' + new Array(n + 1).join(line) + '</div>';
        }
        if (kind === 'cards') {
            return '<div class="sk-cards">' + new Array(n + 1).join('<div class="sk-block"></div>') + '</div>';
        }
        if (kind === 'detail') {
            return '<div class="sk-detail">'
                + '<div class="sk-line sk-line--lg"></div>'
                + '<div class="sk-line sk-line--md"></div>'
                + '<div class="sk-block"></div>'
                + '<div class="sk-line sk-line--sm"></div>'
                + '</div>';
        }
        return '<div class="sk-table">' + new Array(n + 1).join(line) + '</div>';
    };
    /* ------------------------------------------------- 侧边栏收起（扩大作业空间） */
    // 收起后侧栏只保留图标（64px），状态存 localStorage，刷新后保持。
    function initSidebarCollapse() {
        const btn = document.getElementById('sidebarCollapse');
        if (!btn) return;
        const icon = btn.querySelector('i');
        function sync() {
            const collapsed = document.documentElement.classList.contains('sidebar-collapsed');
            btn.setAttribute('title', collapsed ? '展开侧边栏' : '收起侧边栏（扩大作业空间）');
            if (icon) icon.className = 'bi ' + (collapsed ? 'bi-chevron-double-right' : 'bi-chevron-double-left');
        }
        btn.addEventListener('click', function () {
            const root = document.documentElement;
            root.classList.toggle('sidebar-collapsed');
            try {
                localStorage.setItem('dbm.sidebar.collapsed', root.classList.contains('sidebar-collapsed') ? '1' : '0');
            } catch (e) { /* 隐私模式等忽略 */ }
            sync();
        });
        sync();
    }
    if (!global.DBM_EMBED) {
        if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', initSidebarCollapse);
        } else {
            initSidebarCollapse();
        }
    }

    if (!global.DBM_EMBED) {
        (function initTabs() {
            const tabsEl = document.getElementById('tabbarTabs');
            const framesEl = document.getElementById('tabframes');
            if (!tabsEl || !framesEl) return;

            const list = [];
            let activeKey = null;

            function persist() {
                try {
                    sessionStorage.setItem(TAB_STORAGE_KEY, JSON.stringify({
                        tabs: list.map(t => ({ key: t.key, url: t.url, title: t.title })),
                        active: activeKey
                    }));
                } catch (e) { /* 隐私模式等忽略 */ }
            }

            function readStored() {
                try {
                    const raw = sessionStorage.getItem(TAB_STORAGE_KEY);
                    return raw ? JSON.parse(raw) : null;
                } catch (e) { return null; }
            }

            function updateNavActive(key) {
                const nav = tabMenuMeta(key).nav;
                document.querySelectorAll('#sidebarNav .nav-item').forEach(function (item) {
                    item.classList.toggle('is-active', item.getAttribute('data-nav') === nav);
                });
            }

            function activate(key) {
                const tab = list.find(t => t.key === key);
                if (!tab) return;
                activeKey = key;
                list.forEach(function (t) {
                    t.el.classList.toggle('is-active', t.key === key);
                    t.frame.classList.toggle('is-active', t.key === key);
                });
                const titleEl = document.getElementById('topbarTitle');
                if (titleEl) titleEl.textContent = tab.title;
                try { history.replaceState(null, '', '#' + tab.url); } catch (e) { /* ignore */ }
                updateNavActive(key);
                persist();
            }

            function makeTab(url, title) {
                const key = tabKeyOf(new URL(url, location.origin).pathname);
                const meta = tabMenuMeta(key);
                const tab = {
                    key: key,
                    url: url,
                    title: title || meta.title,
                    icon: meta.icon
                };
                const frame = document.createElement('iframe');
                frame.className = 'tabframe';
                frame.dataset.key = key;
                frame.setAttribute('title', tab.title);
                frame.src = tabEmbedUrl(url);
                framesEl.appendChild(frame);
                tab.frame = frame;

                const el = document.createElement('div');
                el.className = 'tabbar__tab';
                el.dataset.key = key;
                el.title = tab.title;
                el.innerHTML = '<i class="bi ' + meta.icon + '"></i><span></span>' +
                    '<button type="button" class="tabbar__close" aria-label="关闭标签页" title="关闭标签页">' +
                    '<i class="bi bi-x"></i></button>';
                el.querySelector('span').textContent = tab.title;
                el.addEventListener('click', function (ev) {
                    if (ev.target.closest('.tabbar__close')) return;
                    activate(key);
                });
                el.querySelector('.tabbar__close').addEventListener('click', function (ev) {
                    ev.stopPropagation();
                    closeTab(key);
                });
                tabsEl.appendChild(el);
                tab.el = el;
                list.push(tab);
                return tab;
            }

            function open(url, title) {
                if (!url) return;
                const clean = tabNormalizeUrl(url);
                const key = tabKeyOf(new URL(clean, location.origin).pathname);
                const existing = list.find(t => t.key === key);
                if (!existing) {
                    makeTab(clean, title);
                } else if (existing.url !== clean) {
                    existing.url = clean;
                    existing.frame.src = tabEmbedUrl(clean);
                    if (title) {
                        existing.title = title;
                        existing.el.title = title;
                        existing.el.querySelector('span').textContent = title;
                    }
                }
                activate(key);
            }

            function closeTab(key) {
                const idx = list.findIndex(t => t.key === key);
                if (idx < 0) return;
                const tab = list[idx];
                tab.el.remove();
                tab.frame.remove();
                list.splice(idx, 1);
                if (activeKey === key) {
                    if (list.length) activate(list[Math.min(idx, list.length - 1)].key);
                    else open('/');
                } else {
                    persist();
                }
            }

            function closeAll() {
                list.splice(0).forEach(function (t) {
                    t.el.remove();
                    t.frame.remove();
                });
                activeKey = null;
                try { history.replaceState(null, '', location.pathname); } catch (e) { /* ignore */ }
                persist();
                open('/');
            }

            DBM.tabs = { list: list, open: open, close: closeTab, closeAll: closeAll, activate: activate };

            function boot() {
                document.querySelectorAll('#sidebarNav .nav-item').forEach(function (item) {
                    item.addEventListener('click', function (ev) {
                        ev.preventDefault();
                        open(item.getAttribute('href'), (item.querySelector('span') || {}).textContent);
                    });
                });
                const closeAllBtn = document.getElementById('tabbarCloseAll');
                if (closeAllBtn) closeAllBtn.addEventListener('click', closeAll);

                window.addEventListener('message', function (ev) {
                    const data = ev.data || {};
                    if (data.type === 'dbm:tab-open' && data.url) open(data.url, data.title);
                });

                window.addEventListener('hashchange', function () {
                    const hash = location.hash.replace(/^#/, '');
                    if (!hash) return;
                    const key = tabKeyOf(new URL(hash, location.origin).pathname);
                    if (list.some(t => t.key === key)) activate(key);
                    else open(hash);
                });

                let initial = null;
                if (location.hash.length > 1) {
                    try { initial = decodeURIComponent(location.hash.slice(1)); } catch (e) { initial = null; }
                }
                // 优先恢复上次打开的标签页列表（刷新 / 复制地址后再打开都能恢复），
                // 地址栏 hash 只用于决定“聚焦哪个标签”，不会冲掉其它标签。
                const stored = readStored();
                if (stored && stored.tabs && stored.tabs.length) {
                    stored.tabs.forEach(function (t) { makeTab(tabNormalizeUrl(t.url), t.title); });
                    let focus = null;
                    if (initial) {
                        const initialKey = tabKeyOf(new URL(initial, location.origin).pathname);
                        if (list.some(x => x.key === initialKey)) focus = initialKey;
                    }
                    if (!focus) {
                        focus = (stored.active && list.some(x => x.key === stored.active))
                            ? stored.active : list[0].key;
                    }
                    activate(focus);
                    if (initial) {
                        const initialKey = tabKeyOf(new URL(initial, location.origin).pathname);
                        const tab = list.find(x => x.key === initialKey);
                        if (tab && tab.url !== tabNormalizeUrl(initial)) {
                            // 地址里带了具体参数（例如 ?diff=xxx）：以地址为准刷新该标签
                            tab.url = tabNormalizeUrl(initial);
                            tab.frame.src = tabEmbedUrl(tab.url);
                            activate(tab.key);
                        }
                    }
                    return;
                }
                open(initial || (location.pathname + location.search));
            }

            if (document.readyState === 'loading') {
                document.addEventListener('DOMContentLoaded', boot);
            } else {
                boot();
            }
        })();
    }


    /* ------------------------------------------------- 界面偏好：主题 / 密度 / 语言 */
    // 顶栏三个按钮：深色主题、表格密度、语言切换。
    // 主题与密度只切换 <html> 上的 data-* 属性（CSS 负责表现），语言交给 i18n.js。
    function initUiPrefs() {
        const root = document.documentElement;
        const prefs = global.DBM_PREFS || {};

        const themeBtn = document.getElementById('btnThemeToggle');
        const densityBtn = document.getElementById('btnDensityToggle');
        const langBtn = document.getElementById('btnLangToggle');
        const langLabel = document.getElementById('langLabel');

        function store(key, value) {
            try { localStorage.setItem(key, value); } catch (e) { /* 隐私模式忽略 */ }
        }

        // 偏好变更广播给已打开的标签页 iframe（外壳与内容各自是独立 document）。
        function broadcastPrefs() {
            if (global.DBM_EMBED) return;
            const theme = root.getAttribute('data-theme') || 'light';
            const density = root.getAttribute('data-density') || 'comfortable';
            const lang = (global.DBM_I18N && global.DBM_I18N.getLang) ? global.DBM_I18N.getLang() : (prefs.lang || 'zh');
            const frames = document.querySelectorAll('iframe.tabframe');
            for (let i = 0; i < frames.length; i++) {
                try {
                    frames[i].contentWindow.postMessage(
                        { type: 'dbm:prefs', theme: theme, density: density, lang: lang },
                        location.origin
                    );
                } catch (e) { /* 跨域/未加载完成时忽略 */ }
            }
        }

        // embed 页面：接收父窗口的偏好广播并即时应用（无需刷新）。
        if (global.DBM_EMBED) {
            global.addEventListener('message', function (event) {
                const data = event.data;
                if (!data || data.type !== 'dbm:prefs' || event.origin !== location.origin) return;
                if (data.theme === 'dark' || data.theme === 'light') {
                    root.setAttribute('data-theme', data.theme);
                }
                if (data.density === 'compact' || data.density === 'comfortable') {
                    root.setAttribute('data-density', data.density);
                }
                if (data.lang && global.DBM_I18N && global.DBM_I18N.setLang
                    && global.DBM_I18N.getLang() !== data.lang) {
                    try { global.DBM_I18N.setLang(data.lang); } catch (e) { /* ignore */ }
                }
            });
        }

        function syncTheme() {
            const dark = root.getAttribute('data-theme') === 'dark';
            if (themeBtn) {
                const icon = themeBtn.querySelector('i');
                if (icon) icon.className = 'bi ' + (dark ? 'bi-sun' : 'bi-moon-stars');
                themeBtn.setAttribute('title', dark ? '切换到浅色主题（Switch to light）' : '切换到深色主题（Switch to dark）');
                themeBtn.setAttribute('aria-label', dark ? '切换到浅色主题' : '切换到深色主题');
            }
        }

        function syncDensity() {
            const compact = root.getAttribute('data-density') === 'compact';
            if (densityBtn) {
                densityBtn.setAttribute('title', compact ? '表格密度：紧凑（点击切换为舒适）' : '表格密度：舒适（点击切换为紧凑）');
                densityBtn.setAttribute('aria-label', compact ? '表格密度紧凑' : '表格密度舒适');
                densityBtn.classList.toggle('is-on', compact);
            }
        }

        function syncLang() {
            const lang = (global.DBM_I18N && global.DBM_I18N.getLang) ? global.DBM_I18N.getLang() : (prefs.lang || 'zh');
            if (langLabel) langLabel.textContent = lang === 'en' ? 'EN' : '中';
            if (langBtn) {
                langBtn.setAttribute('title', lang === 'en' ? 'Switch to 中文' : 'Switch to English');
                langBtn.setAttribute('aria-label', lang === 'en' ? 'Switch to Chinese' : 'Switch to English');
            }
        }

        if (themeBtn) {
            themeBtn.addEventListener('click', function () {
                const next = root.getAttribute('data-theme') === 'dark' ? 'light' : 'dark';
                root.setAttribute('data-theme', next);
                store('dbm.theme', next);
                syncTheme();
                broadcastPrefs();
            });
        }

        if (densityBtn) {
            densityBtn.addEventListener('click', function () {
                const next = root.getAttribute('data-density') === 'compact' ? 'comfortable' : 'compact';
                root.setAttribute('data-density', next);
                store('dbm.density', next);
                syncDensity();
                broadcastPrefs();
            });
        }

        if (langBtn) {
            langBtn.addEventListener('click', function () {
                if (!global.DBM_I18N || !global.DBM_I18N.setLang) return;
                const next = global.DBM_I18N.getLang() === 'en' ? 'zh' : 'en';
                global.DBM_I18N.setLang(next);
                store('dbm.lang', next);
                syncLang();
                broadcastPrefs();
            });
        }

        syncTheme();
                broadcastPrefs();
        syncDensity();
                broadcastPrefs();
        syncLang();
                broadcastPrefs();
    }
    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', initUiPrefs);
    } else {
        initUiPrefs();
    }
    global.DBM = DBM;
})(window);

/* 全局：把 spin 动画类补上（bootstrap-icons 没有） */
(function () {
    const style = document.createElement('style');
    style.textContent = '.bi.spin{display:inline-block;animation:spin .9s linear infinite}';
    document.head.appendChild(style);
})();
