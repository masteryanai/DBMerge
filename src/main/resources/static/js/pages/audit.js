/* 审计与安全页面：读取 data/audit 下的 JSONL 日志，支持文件切换、级别过滤与关键字搜索。
 * 数据来自 GET /api/audit/files 与 GET /api/audit?file=&level=&q=&limit=。 */
(function () {
    'use strict';

    var esc = DBM.escapeHtml;
    var state = {
        entries: [],
        file: '',
        level: 'ALL',
        query: '',
        limit: 200
    };
    var loading = false;
    var pendingReload = false;

    function ready(fn) {
        if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', fn);
        } else {
            fn();
        }
    }

    function byId(id) {
        return document.getElementById(id);
    }

    function pad(n) {
        return n < 10 ? '0' + n : '' + n;
    }

    function clockText() {
        var d = new Date();
        return pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
    }

    function setText(id, text) {
        var el = byId(id);
        if (el) {
            el.textContent = text;
        }
    }

    function setMeta(text, countText) {
        setText('auditMetaText', text);
        if (countText !== undefined) {
            setText('auditCountText', countText);
        }
    }

    /* ------------------------------------------------------------- 列表渲染 */

    function rowHtml(entry, index) {
        var denied = entry.level === 'DENIED';
        var detail = entry.detail == null ? '' : String(entry.detail);
        return '<tr class="js-audit-row' + (denied ? ' row-removed' : '') + '" style="cursor: pointer;" data-index="' + index + '">' +
            '<td class="fs-11 mono nowrap">' + esc(entry.ts || '—') + '</td>' +
            '<td><span class="badge ' + esc(entry.levelClass || 'badge--muted') + '">' + esc(entry.level || '—') + '</span></td>' +
            '<td class="fw-600 ellipsis" title="' + esc(entry.action || '') + '">' + esc(entry.action || '—') + '</td>' +
            '<td class="ellipsis mono fs-12" title="' + esc(entry.target || '') + '">' + esc(entry.target || '—') + '</td>' +
            '<td class="fs-12 ellipsis" title="' + esc(detail) + '">' + esc(detail || '—') + '</td>' +
            '</tr>';
    }

    function render(data) {
        var body = byId('auditBody');
        if (!body) {
            return;
        }
        state.entries = data.entries || [];
        var empty = byId('auditEmpty');
        var noFiles = byId('auditNoFiles');
        if (noFiles) {
            noFiles.classList.add('hidden');
        }
        if (!state.entries.length) {
            body.innerHTML = '';
            if (empty) {
                empty.classList.remove('hidden');
            }
        } else {
            body.innerHTML = state.entries.map(rowHtml).join('');
            if (empty) {
                empty.classList.add('hidden');
            }
        }

        var parseWarn = byId('auditParseWarn');
        if (parseWarn) {
            var parseErrors = Number(data.parseErrors || 0);
            if (parseErrors > 0) {
                parseWarn.classList.remove('hidden');
                setText('auditParseWarnText', '有 ' + parseErrors + ' 行无法解析，已跳过（文件可能正在写入或包含非 JSON 行）。');
            } else {
                parseWarn.classList.add('hidden');
            }
        }

        state.file = data.file || state.file;
        var select = byId('auditFile');
        if (select && state.file) {
            select.value = state.file;
        }

        setMeta(
            '文件：' + (data.file || '—') +
            ' · 总行数 ' + DBM.fmtNumber(data.totalLines || 0) +
            ' · 匹配 ' + DBM.fmtNumber(data.matched || 0) +
            ' · 显示最新 ' + DBM.fmtNumber(data.returned || 0) + ' 条' +
            (data.level && data.level !== 'ALL' ? ' · 级别 ' + data.level : '') +
            (data.q ? ' · 关键字「' + data.q + '」' : ''),
            '显示 ' + DBM.fmtNumber(data.returned || 0) + ' / ' + DBM.fmtNumber(data.matched || 0) + ' 条'
        );
        setText('auditUpdatedText', '更新于 ' + clockText());
    }

    /* ------------------------------------------------------------- 读取数据 */

    function load() {
        var select = byId('auditFile');
        if (select && select.value) {
            state.file = select.value;
        }
        if (!state.file) {
            showNoFiles();
            return;
        }
        if (loading) {
            /* 轮询式请求进行中：记录一次待重载，避免用户快速切换筛选后界面停留在旧结果 */
            pendingReload = true;
            return;
        }
        loading = true;
        pendingReload = false;
        var url = '/api/audit?file=' + encodeURIComponent(state.file) +
            '&level=' + encodeURIComponent(state.level) +
            '&q=' + encodeURIComponent(state.query) +
            '&limit=' + encodeURIComponent(state.limit);
        DBM.get(url).then(function (data) {
            loading = false;
            render(data);
            if (pendingReload) {
                load();
            }
        }).catch(function (e) {
            loading = false;
            var body = byId('auditBody');
            if (body) {
                body.innerHTML = '<tr><td colspan="5" class="text-danger fs-12">' +
                    '<i class="bi bi-x-octagon"></i> 读取审计日志失败：' + esc(e.message || '未知错误') + '</td></tr>';
            }
            setMeta('读取失败：' + (e.message || '未知错误'), '—');
            DBM.error(e);
            if (pendingReload) {
                load();
            }
        });
    }

    function showNoFiles() {
        var body = byId('auditBody');
        var empty = byId('auditEmpty');
        var noFiles = byId('auditNoFiles');
        if (body) {
            body.innerHTML = '';
        }
        if (empty) {
            empty.classList.add('hidden');
        }
        if (noFiles) {
            noFiles.classList.remove('hidden');
        }
        setMeta('尚无审计文件', '0 条');
    }

    /* ------------------------------------------------------------- 文件列表 */

    function rebuildFileSelect(files) {
        var select = byId('auditFile');
        if (!select) {
            return;
        }
        var current = state.file || select.value;
        select.innerHTML = files.map(function (file) {
            return '<option value="' + esc(file.name) + '">' + esc(file.name + '（' + file.sizeText + '）') + '</option>';
        }).join('');
        if (current && files.some(function (file) {
            return file.name === current;
        })) {
            select.value = current;
        } else if (files.length) {
            select.value = files[0].name;
            state.file = files[0].name;
        }
    }

    function refreshFiles() {
        var button = byId('refreshAudit');
        if (button) {
            DBM.setBusy(button, true, '刷新中…');
        }
        DBM.get('/api/audit/files').then(function (files) {
            if (button) {
                DBM.setBusy(button, false);
            }
            var list = Array.isArray(files) ? files : (files.files || []);
            if (!list.length) {
                state.file = '';
                showNoFiles();
                return;
            }
            rebuildFileSelect(list);
            load();
            DBM.toast('审计文件列表已刷新。', 'ok', 1500);
        }).catch(function (e) {
            if (button) {
                DBM.setBusy(button, false);
            }
            DBM.error(e);
        });
    }

    /* ------------------------------------------------------------- 详情弹窗 */

    function openEntry(entry) {
        var body = document.createElement('div');
        body.innerHTML =
            '<div class="flex-row gap-8 mb-12" style="align-items:center;">' +
            '<span class="badge ' + esc(entry.levelClass || 'badge--muted') + '">' + esc(entry.level || '—') + '</span>' +
            '<span class="fs-11 muted mono">' + esc(entry.ts || '—') + '</span>' +
            '</div>' +
            '<div class="fw-600 mb-8"><i class="bi bi-lightning-charge"></i> 动作</div>' +
            '<div class="mono fs-12 mb-12">' + esc(entry.action || '—') + '</div>' +
            '<div class="fw-600 mb-8"><i class="bi bi-bullseye"></i> 对象</div>' +
            '<div class="mono fs-12 mb-12" style="white-space: pre-wrap; word-break: break-all;">' + esc(entry.target || '—') + '</div>' +
            '<div class="fw-600 mb-8"><i class="bi bi-card-text"></i> 详情</div>' +
            '<div class="code code--light"><div class="code__line" style="white-space: pre-wrap; word-break: break-all;">' +
            esc(entry.detail || '（无详情）') + '</div></div>' +
            '<div class="fw-600 mt-16 mb-8"><i class="bi bi-cpu"></i> 线程</div>' +
            '<div class="mono fs-12 muted">' + esc(entry.thread || '—') + '</div>';
        DBM.modal({
            title: '审计详情',
            icon: 'bi-shield-check',
            size: 'modal--wide',
            body: body,
            confirmText: '关闭',
            cancelText: '',
            showFooter: true
        });
    }

    /* ------------------------------------------------------------- 初始化 */

    function applyLevelUi() {
        var group = byId('auditLevelFilter');
        if (!group) {
            return;
        }
        Array.prototype.forEach.call(group.querySelectorAll('.segmented__item'), function (item) {
            item.classList.toggle('is-active', item.getAttribute('data-level') === state.level);
        });
    }

    ready(function () {
        var body = byId('auditBody');
        if (!body) {
            return;
        }
        var select = byId('auditFile');
        state.file = select && select.value ? select.value : '';
        var limit = byId('auditLimit');
        state.limit = limit ? Number(limit.value) || 200 : 200;

        body.addEventListener('click', function (event) {
            var row = event.target.closest('tr.js-audit-row');
            if (!row) {
                return;
            }
            var index = Number(row.getAttribute('data-index'));
            var entry = state.entries[index];
            if (entry) {
                openEntry(entry);
            }
        });

        var group = byId('auditLevelFilter');
        if (group) {
            group.addEventListener('click', function (event) {
                var item = event.target.closest('.segmented__item');
                if (!item) {
                    return;
                }
                state.level = item.getAttribute('data-level') || 'ALL';
                applyLevelUi();
                load();
            });
        }

        var search = byId('auditSearch');
        if (search) {
            search.addEventListener('input', DBM.debounce(function () {
                state.query = search.value.trim();
                load();
            }, 300));
        }

        if (select) {
            select.addEventListener('change', function () {
                state.file = select.value;
                load();
            });
        }
        if (limit) {
            limit.addEventListener('change', function () {
                state.limit = Number(limit.value) || 200;
                load();
            });
        }

        var refresh = byId('refreshAudit');
        if (refresh) {
            refresh.addEventListener('click', refreshFiles);
        }

        var copyDir = byId('copyAuditDir');
        if (copyDir) {
            copyDir.addEventListener('click', function () {
                var target = byId('auditDirText');
                var text = target ? target.textContent.trim() : (window.DBM_CTX || {}).dataDir;
                if (!text) {
                    DBM.toast('没有可复制的审计目录路径。', 'warn');
                    return;
                }
                DBM.copyText(text).then(function () {
                    DBM.toast('已复制审计目录：' + text, 'ok');
                }).catch(function () {
                    DBM.toast('复制失败，请手动选择路径：' + text, 'warn');
                });
            });
        }

        load();
    });
})();
