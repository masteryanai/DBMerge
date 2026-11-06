/* 仪表盘页面：每 5 秒刷新最近任务与运行中任务数；页面隐藏时暂停轮询。 */
(function () {
    'use strict';

    var esc = DBM.escapeHtml;
    var POLL_MS = 5000;
    var RECENT_LIMIT = 8;

    var timer = null;
    var loading = false;
    var lastError = null;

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
        return Math.round(Math.min(100, Math.max(0, pct)));
    }

    function isRunning(job) {
        return job.status === 'RUNNING' || job.status === 'QUEUED';
    }

    /** 仪表盘空间有限，时间只显示「MM-dd HH:mm」，完整时间放 title 悬停。 */
    function briefTime(job) {
        var text = job.createdAtText || '';
        return text.length >= 16 ? text.slice(5, 16) : (text || '—');
    }

    function rowHtml(job) {
        var pct = percentOf(job);
        return '<tr class="js-dash-job" style="cursor: pointer;" data-id="' + esc(job.id) + '">' +
            '<td>' +
            '<div class="fw-600 ellipsis" style="max-width: 250px;" title="' + esc(job.title || '') + '">' + esc(job.title || '(无标题任务)') + '</div>' +
            '<div class="fs-11 muted ellipsis">' + esc(job.typeLabel || job.type || '未知') + ' · ' + esc(job.id || '') + '</div>' +
            '</td>' +
            '<td><span class="badge ' + esc(job.statusClass || 'badge--muted') + '">' + esc(job.statusLabel || job.status) + '</span></td>' +
            '<td>' +
            '<div class="job-progress-row">' +
            '<div class="progress"><div class="progress__bar' + (job.status === 'FAILED' ? ' progress__bar--warn' : '') +
            '" style="width: ' + pct + '%"></div></div>' +
            '<span class="job-progress-row__pct">' + pct + '%</span>' +
            '</div>' +
            '</td>' +
            '<td class="num nowrap">' + esc(job.durationText || '—') + '</td>' +
            '<td class="fs-12 muted nowrap" title="' + esc(job.createdAtText || '') + '">' + esc(briefTime(job)) + '</td>' +
            '</tr>';
    }

    function render(jobs) {
        var list = Array.isArray(jobs) ? jobs : (jobs.jobs || []);
        var tbody = byId('dashboardJobsBody');
        var wrap = byId('dashboardJobsWrap');
        var empty = byId('dashboardJobsEmpty');

        if (tbody) {
            tbody.innerHTML = list.slice(0, RECENT_LIMIT).map(rowHtml).join('');
        }
        var hasJobs = list.length > 0;
        if (wrap) {
            wrap.classList.toggle('hidden', !hasJobs);
        }
        if (empty) {
            empty.classList.toggle('hidden', hasJobs);
        }

        var active = list.filter(isRunning).length;
        var activeEl = byId('dashActiveJobs');
        if (activeEl) {
            activeEl.textContent = String(active);
            var stat = activeEl.closest('.stat');
            if (stat) {
                stat.classList.toggle('stat--brand', active > 0);
            }
        }
        var updated = byId('dashboardJobsUpdated');
        if (updated) {
            updated.textContent = '更新于 ' + clockText() + ' · 共 ' + list.length + ' 个任务' +
                (document.hidden ? ' · 自动刷新已暂停' : ' · 每 5 秒自动刷新');
        }
    }

    function load() {
        if (loading) {
            return;
        }
        loading = true;
        DBM.get('/api/jobs').then(function (jobs) {
            loading = false;
            lastError = null;
            render(jobs);
        }).catch(function (e) {
            loading = false;
            var key = (e && e.message) || '未知错误';
            if (lastError !== key) {
                lastError = key;
                DBM.toast('刷新最近任务失败：' + key, 'error');
            }
            var updated = byId('dashboardJobsUpdated');
            if (updated) {
                updated.textContent = '刷新失败（' + clockText() + '）：' + key;
            }
        });
    }

    function pollStop() {
        if (timer) {
            window.clearInterval(timer);
            timer = null;
        }
    }

    function pollStart() {
        pollStop();
        if (document.hidden) {
            return;
        }
        timer = window.setInterval(load, POLL_MS);
    }

    ready(function () {
        var tbody = byId('dashboardJobsBody');
        if (!tbody) {
            return;
        }
        tbody.addEventListener('click', function (event) {
            var row = event.target.closest('tr.js-dash-job');
            if (row) {
                var jobId = row.getAttribute('data-id') || '';
                window.location.href = jobId ? ('/jobs?job=' + encodeURIComponent(jobId)) : '/jobs';
            }
        });
        document.addEventListener('visibilitychange', function () {
            if (document.hidden) {
                pollStop();
                var updated = byId('dashboardJobsUpdated');
                if (updated) {
                    updated.textContent = '页面不可见，自动刷新已暂停';
                }
            } else {
                load();
                pollStart();
            }
        });
        window.addEventListener('pagehide', pollStop);
        load();
        pollStart();
    });
})();
