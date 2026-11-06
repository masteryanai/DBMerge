/* 任务中心页面：2 秒轮询任务列表、状态筛选 / 搜索、任务详情弹窗与取消。
 * 原生实现（无 jQuery），数据来自 GET /api/jobs 与 GET /api/jobs/{id}。 */
(function () {
    'use strict';

    var esc = DBM.escapeHtml;
    var POLL_MS = 2000;

    var body = null;
    var timer = null;
    var loading = false;
    var lastError = null;
    var state = {
        jobs: [],
        status: 'ALL',
        query: ''
    };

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

    function percentOf(job) {
        var pct = Number(job.percent);
        if (!isFinite(pct)) {
            pct = 0;
        }
        if (pct < 0) {
            pct = 0;
        }
        if (pct > 100) {
            pct = 100;
        }
        return Math.round(pct);
    }

    function isRunning(job) {
        return job.status === 'RUNNING' || job.status === 'QUEUED';
    }

    function statusMatches(job, status) {
        if (status === 'ALL') {
            return true;
        }
        if (status === 'RUNNING') {
            return isRunning(job);
        }
        return job.status === status;
    }

    function matchesQuery(job) {
        if (!state.query) {
            return true;
        }
        var q = state.query.toLowerCase();
        return String(job.title || '').toLowerCase().indexOf(q) >= 0
            || String(job.id || '').toLowerCase().indexOf(q) >= 0
            || String(job.typeLabel || '').toLowerCase().indexOf(q) >= 0
            || String(job.type || '').toLowerCase().indexOf(q) >= 0;
    }

    function filteredJobs() {
        return state.jobs.filter(function (job) {
            return statusMatches(job, state.status) && matchesQuery(job);
        });
    }

    /* ------------------------------------------------------------- 列表渲染 */

    function rowHtml(job) {
        var pct = percentOf(job);
        var messageHtml = job.message
            ? '<div class="fs-11 muted ellipsis" title="' + esc(job.message) + '">' + esc(job.message) + '</div>'
            : '';
        return '<tr class="js-job-row" style="cursor: pointer;" data-id="' + esc(job.id) + '" data-status="' + esc(job.status) + '">' +
            '<td>' +
            '<div class="fw-600 ellipsis">' + esc(job.title || '(无标题任务)') + '</div>' +
            '<div class="fs-11 muted mono">' + esc(job.id) + '</div>' +
            '</td>' +
            '<td><span class="badge badge--muted">' + esc(job.typeLabel || job.type || '未知') + '</span></td>' +
            '<td><span class="badge ' + esc(job.statusClass || 'badge--muted') + '">' + esc(job.statusLabel || job.status) + '</span></td>' +
            '<td>' +
            '<div class="job-progress-row">' +
            '<div class="progress"><div class="progress__bar' + (job.status === 'FAILED' ? ' progress__bar--warn' : '') +
            '" style="width: ' + pct + '%"></div></div>' +
            '<span class="job-progress-row__pct">' + pct + '%</span>' +
            '</div>' + messageHtml +
            '</td>' +
            '<td class="num">' + esc(job.durationText || '—') + '</td>' +
            '<td class="fs-12 muted nowrap">' + esc(job.createdAtText || '—') + '</td>' +
            '</tr>';
    }

    function render() {
        if (!body) {
            return;
        }
        var jobs = filteredJobs();
        if (!state.jobs.length) {
            body.innerHTML = '';
            toggleEmpty(byId('jobsEmpty'), false);
            toggleEmpty(byId('jobsFilterEmpty'), true);
        } else if (!jobs.length) {
            body.innerHTML = '';
            toggleEmpty(byId('jobsEmpty'), true);
            toggleEmpty(byId('jobsFilterEmpty'), false);
        } else {
            body.innerHTML = jobs.map(rowHtml).join('');
            toggleEmpty(byId('jobsEmpty'), true);
            toggleEmpty(byId('jobsFilterEmpty'), true);
        }
    }

    function toggleEmpty(el, hidden) {
        if (el) {
            el.classList.toggle('hidden', hidden);
        }
    }

    function renderStats(jobs) {
        var stats = { total: jobs.length, running: 0, success: 0, failed: 0, cancelled: 0 };
        jobs.forEach(function (job) {
            if (isRunning(job)) {
                stats.running++;
            } else if (job.status === 'SUCCESS') {
                stats.success++;
            } else if (job.status === 'FAILED') {
                stats.failed++;
            } else if (job.status === 'CANCELLED') {
                stats.cancelled++;
            }
        });
        setText('statTotal', stats.total);
        setText('statRunning', stats.running);
        setText('statSuccess', stats.success);
        setText('statFailed', stats.failed);
        setText('statCancelled', stats.cancelled);
    }

    function setText(id, value) {
        var el = byId(id);
        if (el) {
            el.textContent = String(value);
        }
    }

    /* ------------------------------------------------------------- 数据刷新 */

    function fetchJobs(silent) {
        if (loading) {
            return;
        }
        loading = true;
        DBM.get('/api/jobs').then(function (jobs) {
            loading = false;
            lastError = null;
            state.jobs = Array.isArray(jobs) ? jobs : (jobs.jobs || []);
            render();
            renderStats(state.jobs);
            var updated = byId('jobsUpdatedText');
            if (updated) {
                updated.textContent = '更新于 ' + clockText() + ' · 共 ' + state.jobs.length + ' 条任务' +
                    (autoRefreshOn() ? ' · 每 2 秒自动刷新' : ' · 自动刷新已暂停');
                updated.classList.remove('text-danger');
            }
        }).catch(function (e) {
            loading = false;
            var key = (e && e.message) || '未知错误';
            if (lastError !== key) {
                lastError = key;
                DBM.toast('刷新任务列表失败：' + key, 'error');
            }
            var updated = byId('jobsUpdatedText');
            if (updated) {
                updated.textContent = '刷新失败（' + clockText() + '）：' + key;
                updated.classList.add('text-danger');
            }
        });
    }

    function autoRefreshOn() {
        var checkbox = byId('autoRefreshJobs');
        return !checkbox || checkbox.checked;
    }

    function pollStart() {
        pollStop();
        if (!autoRefreshOn() || document.hidden) {
            return;
        }
        timer = window.setInterval(function () {
            fetchJobs(true);
        }, POLL_MS);
    }

    function pollStop() {
        if (timer) {
            window.clearInterval(timer);
            timer = null;
        }
    }

    /* ------------------------------------------------------------- 任务详情 */

    function detailHtml(job) {
        var pct = percentOf(job);
        var running = isRunning(job);
        var attributes = job.attributes && typeof job.attributes === 'object' ? job.attributes : {};
        var attrKeys = Object.keys(attributes);
        var attributesHtml = attrKeys.length
            ? '<div class="table-wrap"><table class="table table--dense">' +
                '<tbody>' + attrKeys.map(function (key) {
                    var value = attributes[key];
                    if (value !== null && typeof value === 'object') {
                        try {
                            value = JSON.stringify(value);
                        } catch (ignore) {
                            value = String(value);
                        }
                    }
                    return '<tr><td class="col-key" style="width: 32%; word-break: break-all;">' + esc(key) + '</td>' +
                        '<td class="mono fs-12" style="word-break: break-all; white-space: pre-wrap;">' +
                        esc(value == null ? '—' : String(value)) + '</td></tr>';
                }).join('') + '</tbody></table></div>'
            : '<div class="muted fs-12">该任务没有附加属性。</div>';

        var log = job.log || [];
        var logHtml = log.length
            ? '<div class="code">' + log.map(function (line) {
                var text = String(line);
                var cls = 'code__line';
                if (/错误|失败|异常|error|exception/i.test(text)) {
                    cls += ' code__line--danger';
                }
                return '<div class="' + cls + '" style="white-space: pre-wrap; word-break: break-all;">' + esc(text) + '</div>';
            }).join('') + '</div>'
            : '<div class="muted fs-12">暂未产生日志。</div>';

        var messageHtml = job.message
            ? '<div class="alert ' + (job.status === 'FAILED' ? 'alert--danger' : 'alert--info') + ' mt-12">' +
                '<i class="bi ' + (job.status === 'FAILED' ? 'bi-exclamation-octagon' : 'bi-info-circle') + '"></i>' +
                '<div class="alert__body"><div class="alert__title">任务消息</div>' + esc(job.message) + '</div></div>'
            : '';

        var timeLine = [
            '创建：' + (job.createdAtText || '—'),
            '开始：' + (job.startedAtText || '—'),
            '结束：' + (job.finishedAtText || '—'),
            '耗时：' + (job.durationText || '—')
        ].join('　·　');

        return '<div class="flex-row gap-8 mb-12" style="align-items:center;">' +
            '<span class="badge ' + esc(job.statusClass || 'badge--muted') + '">' + esc(job.statusLabel || job.status) + '</span>' +
            '<span class="badge badge--muted">' + esc(job.typeLabel || job.type || '未知类型') + '</span>' +
            '<span class="fs-11 muted mono">' + esc(job.id) + '</span>' +
            '<span class="spacer"></span>' +
            (running ? '<button type="button" class="btn btn--danger btn--sm" id="jobCancelBtn">' +
                '<i class="bi bi-x-octagon"></i>取消任务</button>' : '') +
            '</div>' +
            '<div class="fw-600 mb-8">' + esc(job.title || '(无标题任务)') + '</div>' +
            '<div class="job-progress-row mb-8">' +
            '<div class="progress progress--thick"><div class="progress__bar' +
            (job.status === 'FAILED' ? ' progress__bar--warn' : '') +
            '" style="width: ' + pct + '%"></div></div>' +
            '<span class="job-progress-row__pct">' + pct + '%</span>' +
            '</div>' +
            '<div class="fs-12 muted mb-12">' + esc(timeLine) + '</div>' +
            messageHtml +
            '<div class="divider mt-12 mb-12"></div>' +
            '<div class="fw-600 mb-8"><i class="bi bi-sliders"></i> 任务属性</div>' +
            attributesHtml +
            '<div class="fw-600 mt-16 mb-8"><i class="bi bi-terminal"></i> 执行日志（' + log.length + ' 行）</div>' +
            logHtml;
    }

    function cancelJob(jobId, button) {
        DBM.confirm({
            title: '取消任务',
            message: '取消后任务会在下一个检查点停止，已经产生的部分结果可能不完整。',
            tone: 'warn',
            confirmText: '取消任务',
            cancelText: '继续等待'
        }).then(function (ok) {
            if (!ok) {
                return;
            }
            if (button) {
                DBM.setBusy(button, true, '取消中…');
            }
            DBM.post('/api/jobs/' + encodeURIComponent(jobId) + '/cancel').then(function (res) {
                DBM.toast(res.message || '已发送取消请求。', res.cancelled ? 'warn' : 'info');
                if (!res.cancelled && button) {
                    // 任务已结束（无法取消）时恢复按钮，避免停留在「取消中…」状态
                    DBM.setBusy(button, false);
                }
                fetchJobs(true);
            }).catch(function (e) {
                if (button) {
                    DBM.setBusy(button, false);
                }
                DBM.error(e);
            });
        });
    }

    function openDetail(jobId) {
        var modal = DBM.modal({
            title: '任务详情',
            icon: 'bi-activity',
            size: 'modal--wide',
            body: '<div class="muted fs-12"><span class="spinner"></span> 正在读取任务详情…</div>',
            confirmText: '关闭',
            cancelText: '',
            showFooter: true
        });
        var detailTimer = null;
        var lastKey = '';

        function stopTimer() {
            if (detailTimer) {
                window.clearInterval(detailTimer);
                detailTimer = null;
            }
        }

        function renderDetail(job) {
            var key = job.status + '|' + job.progress + '|' + (job.log ? job.log.length : 0) + '|' + (job.message || '');
            if (key === lastKey) {
                return;
            }
            lastKey = key;
            modal.body.innerHTML = detailHtml(job);
            var cancelBtn = modal.body.querySelector('#jobCancelBtn');
            if (cancelBtn) {
                cancelBtn.addEventListener('click', function () {
                    cancelJob(job.id, cancelBtn);
                });
            }
        }

        function loadDetail() {
            if (!modal.element || !document.documentElement.contains(modal.element)) {
                stopTimer();
                return;
            }
            DBM.get('/api/jobs/' + encodeURIComponent(jobId)).then(function (job) {
                renderDetail(job);
                if (!isRunning(job)) {
                    stopTimer();
                    fetchJobs(true);
                }
            }).catch(function (e) {
                stopTimer();
                modal.body.innerHTML = '<div class="alert alert--danger"><i class="bi bi-x-octagon"></i>' +
                    '<div class="alert__body"><div class="alert__title">读取任务详情失败</div>' +
                    esc(e.message || '未知错误') + '</div></div>';
            });
        }

        loadDetail();
        detailTimer = window.setInterval(loadDetail, 1200);
    }

    /* ------------------------------------------------------------- 初始化 */

    function applyFilterUi() {
        var group = byId('jobStatusFilter');
        if (!group) {
            return;
        }
        Array.prototype.forEach.call(group.querySelectorAll('.segmented__item'), function (item) {
            item.classList.toggle('is-active', item.getAttribute('data-status') === state.status);
        });
    }

    ready(function () {
        body = byId('jobsBody');
        if (!body) {
            return;
        }

        var group = byId('jobStatusFilter');
        if (group) {
            group.addEventListener('click', function (event) {
                var item = event.target.closest('.segmented__item');
                if (!item) {
                    return;
                }
                state.status = item.getAttribute('data-status') || 'ALL';
                applyFilterUi();
                render();
            });
        }

        var search = byId('jobSearch');
        if (search) {
            search.addEventListener('input', DBM.debounce(function () {
                state.query = search.value.trim();
                render();
            }, 200));
        }

        body.addEventListener('click', function (event) {
            var row = event.target.closest('tr.js-job-row');
            if (row) {
                openDetail(row.getAttribute('data-id'));
            }
        });

        var auto = byId('autoRefreshJobs');
        if (auto) {
            auto.addEventListener('change', function () {
                if (auto.checked) {
                    pollStart();
                    fetchJobs(true);
                } else {
                    pollStop();
                }
                fetchJobs(true);
            });
        }

        var refresh = byId('refreshJobs');
        if (refresh) {
            refresh.addEventListener('click', function () {
                DBM.setBusy(refresh, true, '刷新中…');
                DBM.get('/api/jobs').then(function (jobs) {
                    DBM.setBusy(refresh, false);
                    state.jobs = Array.isArray(jobs) ? jobs : (jobs.jobs || []);
                    render();
                    renderStats(state.jobs);
                    DBM.toast('任务列表已刷新。', 'ok', 1500);
                }).catch(function (e) {
                    DBM.setBusy(refresh, false);
                    DBM.error(e);
                });
            });
        }

        document.addEventListener('visibilitychange', function () {
            if (document.hidden) {
                pollStop();
            } else {
                fetchJobs(true);
                pollStart();
            }
        });
        window.addEventListener('pagehide', pollStop);

        renderStats(Array.prototype.slice.call(document.querySelectorAll('#jobsBody tr.js-job-row')).map(function (row) {
            return { status: row.getAttribute('data-status') };
        }));
        fetchJobs(true);
        pollStart();

        /* 支持从仪表盘「最近任务」点击跳转：/jobs?job=<id> 直接打开任务详情 */
        var deepLinkJob = '';
        try {
            deepLinkJob = new URLSearchParams(window.location.search).get('job') || '';
        } catch (ignore) {
            deepLinkJob = '';
        }
        if (deepLinkJob) {
            openDetail(deepLinkJob);
            try {
                window.history.replaceState(null, '', window.location.pathname);
            } catch (ignore) {
                /* 老浏览器不支持时保留 query，不影响功能 */
            }
        }
    });
})();
