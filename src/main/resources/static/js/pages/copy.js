/* ============================================================================
 * 备份 / 还原副本页面（SQL Server 原生 BACKUP + RESTORE，等同于 SSMS 备份→还原）
 * 说明：app.js 在 body 末尾加载，所有逻辑必须在 DOMContentLoaded 后启动。
 * ========================================================================== */
(function () {
    'use strict';

    const PAGE = window.PAGE || { profiles: [], protectedDatabases: [] };
    const profiles = Array.isArray(PAGE.profiles) ? PAGE.profiles : [];
    const protectedDbs = Array.isArray(PAGE.protectedDatabases) ? PAGE.protectedDatabases : [];

    const $ = (id) => document.getElementById(id);
    const esc = (v) => DBM.escapeHtml(v == null ? '' : String(v));
    const num = (v) => DBM.fmtNumber(v == null ? 0 : v);
    const NAME_RE = /^[A-Za-z_][A-Za-z0-9_]{0,63}$/;

    const state = {
        job: null,
        lastPlan: null,
        lastCopy: null
    };

    function profileById(id) {
        return profiles.find(p => p.id === id) || null;
    }

    function isProtected(name) {
        if (!name) return false;
        return protectedDbs.some(db => String(db).toLowerCase() === String(name).toLowerCase());
    }

    /* --------------------------------------------------------------- 连接下拉 */
    function fillProfiles() {
        const opts = profiles.map(p => ({
            id: p.id,
            role: p.role,
            dbType: p.dbType,
            database: p.database,
            readOnly: p.readOnly,
            label: DBM.profileOptionLabel(p)
        }));
        const fill = (selId, pick) => {
            const sel = $(selId);
            if (!sel) return;
            if (!opts.length) {
                sel.innerHTML = '<option value="">请先在「连接管理」中配置连接</option>';
                return;
            }
            sel.innerHTML = opts.map(o => '<option value="' + esc(o.id) + '">' + esc(o.label) +
                '</option>').join('');
            const chosen = pick(opts) || opts[0];
            sel.value = chosen.id;
        };
        fill('sourceProfile', list => list.find(o => o.role === 'OLD') || list[0]);
        fill('targetProfile', list => list.find(o => o.role === 'NEW') ||
            list.find(o => !o.readOnly) || list[0]);
        loadSourceDatabases();
    }

    /** 加载所选源连接上的数据库列表（任意库都可以作为备份来源）。 */
    async function loadSourceDatabases() {
        const sel = $('sourceDatabase');
        if (!sel) return;
        const profile = profileById($('sourceProfile').value);
        const fallback = profile && profile.database ? String(profile.database) : '';
        if (!profile) {
            sel.innerHTML = '<option value="">请先选择源连接</option>';
            return;
        }
        sel.innerHTML = '<option value="' + esc(fallback) + '">' +
            esc(fallback ? fallback + '（读取中…）' : '读取中…') + '</option>';
        sel.value = fallback;
        try {
            const dbs = await DBM.get('/api/databases?profileId=' + encodeURIComponent(profile.id));
            if (Array.isArray(dbs) && dbs.length) {
                const preferred = fallback && dbs.some(d => String(d).toLowerCase() === fallback.toLowerCase())
                    ? dbs.find(d => String(d).toLowerCase() === fallback.toLowerCase())
                    : dbs[0];
                sel.innerHTML = dbs.map(db => '<option value="' + esc(db) + '">' + esc(db) +
                    (isProtected(db) ? '（受保护：只能作为备份来源）' : '') + '</option>').join('');
                sel.value = preferred;
            }
        } catch (e) {
            if (fallback) sel.value = fallback;
            DBM.toast('无法读取源连接的数据库列表：' + ((e && e.message) || e) +
                '（可直接填写/保留默认库继续）', 'warn', 7000);
        }
    }

    function validateName() {
        const input = $('newDatabaseName');
        const name = (input.value || '').trim();
        if (!name) {
            input.style.borderColor = '';
            return false;
        }
        const ok = NAME_RE.test(name) && !isProtected(name);
        input.style.borderColor = ok ? '' : 'var(--danger-500)';
        return ok;
    }

    /** 生成建议副本名：<源库名>_copy_<yyyyMMdd_HHmm>，只填进输入框，用户可继续修改。 */
    function suggestName() {
        const sel = $('sourceDatabase');
        const profile = profileById($('sourceProfile').value);
        const source = ((sel && sel.value) || (profile && profile.database) || 'db').trim();
        const now = new Date();
        const pad = (value) => String(value).padStart(2, '0');
        const stamp = '' + now.getFullYear() + pad(now.getMonth() + 1) + pad(now.getDate()) +
            '_' + pad(now.getHours()) + pad(now.getMinutes());
        let name = (source + '_copy_' + stamp).replace(/[^A-Za-z0-9_]/g, '_');
        if (/^[0-9]/.test(name)) name = 'db_' + name;
        if (name.length > 120) name = name.substring(0, 120);
        $('newDatabaseName').value = name;
        validateName();
        $('planCard').classList.add('hidden');
        DBM.toast('已填入建议名称：' + name + '（可继续修改）', 'info', 4000);
    }

    /* --------------------------------------------------------------- 请求体 */
    function copyRequest() {
        const sourceDatabase = ($('sourceDatabase') && $('sourceDatabase').value || '').trim();
        const backupPath = ($('backupFilePath') && $('backupFilePath').value || '').trim();
        return {
            sourceProfileId: $('sourceProfile').value,
            sourceDatabase: sourceDatabase || null,
            targetProfileId: $('targetProfile').value,
            newDatabaseName: ($('newDatabaseName').value || '').trim(),
            backupFilePath: backupPath || null,
            deleteBackupFile: false,
            dropIfExists: $('optDropIfExists').checked
        };
    }

    function validateRequest(silent) {
        const req = copyRequest();
        if (!req.sourceProfileId) {
            if (!silent) DBM.toast('请选择源连接', 'warn');
            return null;
        }
        if (!req.sourceDatabase) {
            if (!silent) DBM.toast('请选择要备份的源数据库', 'warn');
            return null;
        }
        if (!req.targetProfileId) {
            if (!silent) DBM.toast('请选择副本还原位置（目标服务器连接）', 'warn');
            return null;
        }
        if (req.sourceProfileId === req.targetProfileId) {
            if (!silent) DBM.toast('源连接与目标服务器不能是同一个连接配置', 'warn');
            return null;
        }
        if (!req.newDatabaseName) {
            if (!silent) DBM.toast('请填写副本数据库名称', 'warn');
            return null;
        }
        if (!NAME_RE.test(req.newDatabaseName)) {
            if (!silent) DBM.toast('副本库名只能包含字母、数字、下划线，且不能以数字开头（最长 64）', 'warn', 6000);
            return null;
        }
        if (isProtected(req.newDatabaseName)) {
            if (!silent) DBM.toast('该名称属于受保护库，禁止创建或覆盖', 'error');
            return null;
        }
        const source = profileById(req.sourceProfileId);
        if (source && source.dbType !== 'SQLSERVER') {
            if (!silent) DBM.toast('备份还原只支持 SQL Server 源库', 'error', 6000);
            return null;
        }
        const target = profileById(req.targetProfileId);
        if (target && (target.role === 'OLD' || target.readOnly)) {
            if (!silent) DBM.toast('目标连接是只读连接，无法在其上还原数据库', 'error');
            return null;
        }
        return req;
    }

    /* ------------------------------------------------------------- 预检查面板 */
    function renderPlan(plan) {
        state.lastPlan = plan;
        $('planCard').classList.remove('hidden');
        const badge = $('planBadge');
        badge.className = 'badge ' + (plan.ok ? 'badge--soft-ok' : 'badge--soft-danger');
        badge.innerHTML = plan.ok
            ? '<i class="bi bi-check-circle"></i> 可以开始还原'
            : '<i class="bi bi-x-circle"></i> 存在阻塞问题';

        const alerts = [];
        if (plan.blockingProblems && plan.blockingProblems.length) {
            alerts.push('<div class="alert alert--danger"><i class="bi bi-exclamation-octagon"></i>' +
                '<div class="alert__body"><div class="alert__title">阻塞问题（必须处理）</div><ul>' +
                plan.blockingProblems.map(p => '<li>' + esc(p) + '</li>').join('') + '</ul></div></div>');
        }
        if (plan.warnings && plan.warnings.length) {
            alerts.push('<div class="alert alert--warn"><i class="bi bi-exclamation-triangle"></i>' +
                '<div class="alert__body"><div class="alert__title">提示</div><ul>' +
                plan.warnings.map(p => '<li>' + esc(p) + '</li>').join('') + '</ul></div></div>');
        }
        if (plan.databaseExists && !$('optDropIfExists').checked) {
            alerts.push('<div class="alert alert--warn"><i class="bi bi-database-exclamation"></i>' +
                '<div class="alert__body"><div class="alert__title">目标库已存在</div>' +
                '数据库 <span class="mono">' + esc(plan.newDatabaseName) + '</span> 已存在。' +
                '当前未启用「已存在则删除并还原」，操作会被拒绝；如确认要覆盖，请勾选该选项并重新预检查。</div></div>');
        }
        if (!alerts.length) {
            alerts.push('<div class="alert alert--ok"><i class="bi bi-check-circle"></i>' +
                '<div class="alert__body"><div class="alert__title">检查通过</div>' +
                '源库只读可访问，目标服务器可创建副本库，副本名合法。</div></div>');
        }
        $('planAlerts').innerHTML = alerts.join('');

        const cells = [
            ['复制方式', plan.copyMethodLabel || '物理备份还原（同 SSMS：备份 → 还原）', true],
            ['源连接', plan.sourceProfileName || '—', true],
            ['源数据库', plan.sourceDatabase || '—', true],
            ['目标服务器', plan.targetServer || '—', true],
            ['副本名称', plan.newDatabaseName || '—', true],
            ['备份文件', plan.backupFilePath || '（自动生成）', true],
            ['内容', '整库（结构 + 数据 + 视图 + 全部对象）', false],
            ['估算大小', plan.estimatedBytes ? DBM.fmtBytes(plan.estimatedBytes) : '—', false]
        ];
        $('planSummary').innerHTML = cells.map(c =>
            '<div class="kv"><span class="kv__label">' + esc(c[0]) + '</span>' +
            '<span class="kv__value' + (c[2] ? ' mono' : ' kv__value--num') + '">' + esc(c[1]) + '</span></div>').join('');
    }

    /* ----------------------------------------------------------------- 预检查 */
    async function preflight() {
        const req = validateRequest();
        if (!req) return;
        const btn = $('btnPreflight');
        DBM.setBusy(btn, true, '检查中');
        try {
            const plan = await DBM.post('/api/copy/preflight', req);
            renderPlan(plan);
            DBM.toast(plan.ok ? '预检查通过' : '预检查未通过，请查看阻塞问题', plan.ok ? 'ok' : 'warn', 5000);
        } catch (e) {
            DBM.error(e);
        } finally {
            DBM.setBusy(btn, false);
        }
    }

    /* ----------------------------------------------------------------- 执行还原 */
    async function executeCopy() {
        const req = validateRequest();
        if (!req) return;
        const btn = $('btnExecute');
        DBM.setBusy(btn, true, '准备中');
        try {
            const prep = await DBM.post('/api/copy/prepare', req);
            if (prep.plan) renderPlan(prep.plan);
            if (!prep.ok) {
                DBM.toast('预检查未通过，原因见下方阻塞列表。', 'warn', 6000);
                return;
            }
            showExecuteConfirm(prep, req);
        } catch (e) {
            DBM.error(e);
        } finally {
            DBM.setBusy(btn, false);
        }
    }

    function showExecuteConfirm(prep, req) {
        const target = profileById(req.targetProfileId);
        const plan = prep.plan || {};
        const backupFile = plan.backupFilePath || prep.backupFilePath || null;
        const html =
            '<div class="alert alert--warn mb-12"><i class="bi bi-exclamation-triangle"></i>' +
            '<div class="alert__body"><div class="alert__title">即将在目标服务器创建并写入副本库（物理备份还原）</div>' +
            '源库 <span class="mono">' + esc((req.sourceDatabase || '') + ' @ ' + (prep.sourceProfileName || req.sourceProfileId)) + '</span>' +
            ' <i class="bi bi-arrow-right"></i> 目标服务器 <span class="mono">' +
            esc(prep.targetServer || (target && target.host) || '') + '</span>，副本 <span class="mono fw-600">' +
            esc(prep.newDatabaseName) + '</span>。</div></div>' +
            '<div class="kv-list mb-12">' +
            '<div class="kv"><span class="kv__label">副本名称</span>' +
            '<span class="kv__value mono">' + esc(prep.newDatabaseName) + '</span></div>' +
            '<div class="kv"><span class="kv__label">备份文件</span>' +
            '<span class="kv__value mono">' + esc(backupFile || '（由服务器自动生成）') + '</span></div>' +
            '<div class="kv"><span class="kv__label">库大小</span>' +
            '<span class="kv__value kv__value--num">' + (prep.estimatedBytes ? DBM.fmtBytes(prep.estimatedBytes) : '—') + '</span></div>' +
            '</div>' +
            (req.dropIfExists ? '<div class="alert alert--danger mb-12"><i class="bi bi-trash3"></i>' +
                '<div class="alert__body"><div class="alert__title">已启用「已存在则删除并还原」</div>' +
                '如果目标库已存在，会先删除它 —— 该操作不可恢复，请确认目标库不是任何正在使用的数据库。</div></div>' : '') +
            '<div class="alert alert--info mb-12"><i class="bi bi-shield-check"></i>' +
            '<div class="alert__body">源库全程只读：使用 COPY_ONLY 备份（不修改数据、不影响正式备份链），' +
            '再在目标服务器上还原成新副本。</div></div>' +
            '<div class="field mt-16"><label class="field__label">请输入副本库名 <span class="mono fw-600">' +
            esc(prep.newDatabaseName) + '</span> 以确认执行</label>' +
            '<input class="input input--mono" id="copyTyping" autocomplete="off" spellcheck="false" autofocus ' +
            'placeholder="' + esc(prep.newDatabaseName) + '"></div>';

        DBM.modal({
            title: '确认执行备份还原',
            icon: 'bi-files',
            size: 'modal--wide',
            danger: true,
            body: html,
            confirmText: '确认开始备份还原',
            cancelText: '取消',
            confirmClass: 'btn--danger',
            onConfirm: async () => {
                const input = $('copyTyping');
                const typed = ((input && input.value) || '').trim();
                if (!typed) {
                    DBM.toast('请先输入副本库名「' + prep.newDatabaseName + '」再确认执行', 'warn');
                    if (input) { input.focus(); }
                    return false;
                }
                if (typed !== prep.newDatabaseName) {
                    DBM.toast('输入的数据库名与副本库不一致，请重新输入', 'warn');
                    if (input) { input.focus(); input.select(); }
                    return false;
                }
                try {
                    // 把预检查时生成的备份文件路径固定下来，避免执行阶段重新生成另一个带时间戳的路径
                    const payload = Object.assign({}, req, { token: prep.token });
                    if (!payload.backupFilePath && backupFile) {
                        payload.backupFilePath = backupFile;
                    }
                    const res = await DBM.post('/api/copy/execute', payload);
                    DBM.toast('备份还原任务已提交，正在执行…', 'info');
                    $('doneCard').classList.add('hidden');
                    bindJobPanel(res.jobId, {
                        onDone: () => {
                            showDone(res.newDatabaseName || req.newDatabaseName,
                                res.targetServer || prep.targetServer, prep.plan || null);
                            reloadPageJobs();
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

    function showDone(dbName, server, plan) {
        // 记录本次副本的来源正式旧库 + 备份文件，创建副本连接时一并写入（导出正式脚本时自动带出正式目标）
        state.lastCopy = {
            newDatabaseName: dbName,
            targetProfileId: $('targetProfile').value,
            sourceProfileId: $('sourceProfile').value,
            sourceDatabase: ($('sourceDatabase').value || '').trim(),
            backupFilePath: (plan && plan.backupFilePath) || null
        };
        $('doneCard').classList.remove('hidden');
        $('doneTitle').textContent = '副本已创建：' + dbName;
        $('doneText').textContent = '已在 ' + (server || '目标服务器') +
            ' 通过物理备份还原（与 SSMS 备份 → 还原一致，保留全部库级设置）创建副本库。' +
            (plan && plan.backupFilePath ? '备份文件保留在：' + plan.backupFilePath + '。' : '') +
            '建议先为副本创建连接配置，然后把「表结构比对 / 数据比对」切换成「基准=基准库、待升级=该副本」，' +
            '在副本上完整演练一次升级，最后到「合并向导」执行合并并导出正式脚本。';
        $('newProfileName').value = dbName;
        try {
            $('doneCard').scrollIntoView({ behavior: 'smooth', block: 'center' });
        } catch (e) { /* 忽略不支持平滑滚动的环境 */ }
        DBM.toast('副本库创建完成：' + dbName, 'ok', 8000);
    }

    async function addProfile() {
        if (!state.lastCopy) {
            DBM.toast('请先完成一次备份还原', 'warn');
            return;
        }
        const name = ($('newProfileName').value || '').trim() || state.lastCopy.newDatabaseName;
        const btn = $('btnAddProfile');
        DBM.setBusy(btn, true, '创建中');
        try {
            const res = await DBM.post('/api/copy/add-profile', {
                targetProfileId: state.lastCopy.targetProfileId,
                newDatabaseName: state.lastCopy.newDatabaseName,
                name: name,
                parentProfileId: state.lastCopy.sourceProfileId || null,
                copiedDatabase: state.lastCopy.sourceDatabase || null,
                backupFilePath: state.lastCopy.backupFilePath || null
            });
            DBM.toast('已创建连接配置「' + (res.profile && res.profile.name || name) + '」' +
                (res.hasPassword ? '' : '（密码需要手工补充）'), res.hasPassword ? 'ok' : 'warn', 8000);
            window.setTimeout(() => { window.location.href = '/connections'; }, 1200);
        } catch (e) {
            DBM.error(e);
        } finally {
            DBM.setBusy(btn, false);
        }
    }

    /* --------------------------------------------------------------- 任务进度 */
    function bindJobPanel(jobId, handlers) {
        const panel = $('jobPanel');
        panel.classList.remove('hidden');
        $('jobTitle').textContent = '备份还原副本库';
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
                DBM.toast('备份还原失败：' + (job.message || '未知错误'), 'error', 12000);
            },
            onCancel: (job) => {
                DBM.renderJobProgress($('jobProgress'), job);
                $('jobTime').textContent = '已取消';
            },
            onError: (e) => DBM.error(e)
        });
    }

    const JOB_STATUS_CLASS = {
        SUCCESS: 'badge--soft-ok', FAILED: 'badge--soft-danger', CANCELLED: 'badge--muted',
        RUNNING: 'badge--brand', QUEUED: 'badge--soft-warn'
    };
    const JOB_STATUS_LABEL = {
        SUCCESS: '成功', FAILED: '失败', CANCELLED: '已取消', RUNNING: '执行中', QUEUED: '排队中'
    };

    /** 还原完成后就地刷新「最近的备份还原任务」表，不整页重载（保留完成卡片）。 */
    async function reloadPageJobs() {
        const body = $('copyJobBody');
        if (!body) return;
        try {
            const res = await DBM.get('/api/jobs');
            const jobs = (Array.isArray(res) ? res : (res.jobs || []))
                .filter(j => j.type === 'DB_COPY')
                .slice(0, 8);
            if (!jobs.length) {
                body.innerHTML = '<tr><td colspan="6" class="table-empty">还没有备份还原任务</td></tr>';
                return;
            }
            body.innerHTML = jobs.map(j => {
                const created = j.createdAtText ? j.createdAtText.slice(5) : '—';
                const dur = j.durationMs > 0 ? (j.durationMs >= 1000 ? (j.durationMs / 1000).toFixed(1) + ' 秒' : j.durationMs + ' 毫秒') : '—';
                return '<tr>' +
                    '<td class="muted fs-11 mono nowrap">' + esc(created) + '</td>' +
                    '<td class="ellipsis" title="' + esc(j.title || '') + '">' + esc(j.title || '—') + '</td>' +
                    '<td><span class="badge badge--muted">备份还原</span></td>' +
                    '<td><span class="badge ' + (JOB_STATUS_CLASS[j.status] || 'badge--muted') + '">' +
                    esc(JOB_STATUS_LABEL[j.status] || j.status) + '</span></td>' +
                    '<td class="num fs-12">' + esc(dur) + '</td>' +
                    '<td class="ellipsis" title="' + esc(j.message || '') + '">' + esc(j.message || '—') + '</td>' +
                    '</tr>';
            }).join('');
        } catch (e) {
            console.warn('刷新最近任务失败', e);
        }
    }

    /* --------------------------------------------------------- 查看服务器数据库 */
    async function listDatabases() {
        const profileId = $('targetProfile').value;
        if (!profileId) {
            DBM.toast('请先选择目标服务器连接', 'warn');
            return;
        }
        const btn = $('btnListDatabases');
        DBM.setBusy(btn, true, '读取中');
        try {
            const list = await DBM.get('/api/databases?profileId=' + encodeURIComponent(profileId));
            const target = profileById(profileId);
            const current = ($('newDatabaseName').value || '').trim();
            const rows = (list || []).map(name => {
                const isCur = name === current;
                const prot = isProtected(name);
                return '<div class="obj-row" data-db="' + esc(name) + '"' +
                    (isCur ? ' style="background:var(--brand-50)"' : '') + '>' +
                    '<div style="min-width:0;flex:1 1 auto"><div class="obj-row__name">' + esc(name) + '</div></div>' +
                    (prot ? '<span class="badge badge--soft-danger">受保护</span>' : '') +
                    (isCur ? '<span class="badge badge--brand">当前填写</span>' : '') +
                    '</div>';
            }).join('');
            DBM.modal({
                title: '目标服务器上的数据库',
                icon: 'bi-hdd-network',
                size: 'modal--wide',
                body: '<div class="alert alert--info mb-12"><i class="bi bi-info-circle"></i>' +
                    '<div class="alert__body">服务器：' + esc((target && target.host) || '') +
                    ' · 共 ' + num((list || []).length) + ' 个数据库。点击名称可填入副本名称。</div></div>' +
                    '<div class="obj-list">' + (rows || '<div class="empty"><div class="empty__title">没有数据库</div></div>') +
                    '</div>',
                confirmText: '关闭',
                showFooter: true,
                onConfirm: () => true
            });
            const modalBody = document.querySelector('.modal__body');
            if (modalBody) {
                modalBody.querySelectorAll('[data-db]').forEach(row => {
                    row.addEventListener('click', () => {
                        const name = row.getAttribute('data-db');
                        if (isProtected(name)) {
                            DBM.toast('受保护库不能作为副本目标', 'error');
                            return;
                        }
                        $('newDatabaseName').value = name;
                        validateName();
                        $('planCard').classList.add('hidden');
                    });
                });
            }
        } catch (e) {
            DBM.error(e);
        } finally {
            DBM.setBusy(btn, false);
        }
    }

    /* ----------------------------------------------------------------- 说明 */
    function showGuide() {
        DBM.modal({
            title: '备份 / 还原副本使用说明',
            icon: 'bi-question-circle',
            size: 'modal--wide',
            showFooter: false,
            body:
                '<div class="field__label mb-8">这个功能做什么</div>' +
                '<div class="alert alert--info mb-12"><i class="bi bi-files"></i>' +
                '<div class="alert__body">用 SQL Server 原生备份，把<strong>任意一个库</strong>还原成一个新命名的副本库' +
                '（等同于 SSMS 的「备份 → 还原成另一个库」）；后续升级验证都在副本上进行，源库保持原样不被触碰。</div></div>' +
                '<div class="alert alert--danger mb-12"><i class="bi bi-exclamation-octagon"></i>' +
                '<div class="alert__body"><div class="alert__title">备份过程对源库只读</div>' +
                '本功能使用 SQL Server 原生 <span class="mono">BACKUP DATABASE … WITH COPY_ONLY</span> 读取源库，' +
                '再 <span class="mono">RESTORE DATABASE … WITH MOVE</span> 还原成新副本：' +
                'COPY_ONLY 不修改源库数据、也不影响正式备份链，副本保留排序规则、文件组等库级设置。' +
                '建库、写文件、写数据全部发生在<strong>目标服务器</strong>上，副本库名必须通过命名校验；' +
                '受保护库（<span class="mono">' + esc(protectedDbs.join('、') || '无') + '</span>）永远不会被创建、删除或覆盖。' +
                '</div></div>' +
                '<div class="field__label mb-8">为什么要先还原副本</div>' +
                '<div class="alert alert--info mb-12"><i class="bi bi-shield-check"></i>' +
                '<div class="alert__body">升级要建表、改列、灌数据。直接在生产库上试错风险极高，' +
                '所以本工具提供「备份 → 还原成新副本」：选择<strong>任意一个库</strong>备份并还原成<strong>新名字的副本</strong>，' +
                '所有验证都在副本上进行，源库保持原样。</div></div>' +
                '<div class="field__label mb-8">推荐流程</div>' +
                '<ol class="fs-12" style="padding-left:18px;line-height:1.9">' +
                '<li>选择<strong>源连接 + 源数据库</strong>（要备份的库）与<strong>目标服务器</strong>（副本还原到哪）。</li>' +
                '<li>填写<strong>副本库名</strong>（由你自定义，仅字母/数字/下划线，不能以数字开头）；备份文件路径可留空（落在实例默认备份目录）。</li>' +
                '<li>点「预检查」确认无阻塞，再点「开始备份还原」，输入副本库名确认。' +
                '后台执行 BACKUP DATABASE … WITH COPY_ONLY → RESTORE DATABASE … WITH MOVE。</li>' +
                '<li>点「为副本创建连接配置」，把这个副本加入连接列表。</li>' +
                '<li>到「表结构比对 / 数据比对」：<strong>基准 = 基准库</strong>，<strong>待升级 = 刚创建的副本</strong>，' +
                '逐项审阅差异。</li>' +
                '<li>到「合并向导」：在副本上按步骤执行结构 + 数据合并，全部通过后导出正式合并脚本。</li>' +
                '<li>把脚本交给 DBA（或按工具给出的步骤）在正式旧库上执行最终合并。</li>' +
                '</ol>' +
                '<div class="field__label mt-16 mb-8">说明</div>' +
                '<ul class="fs-12" style="padding-left:18px;line-height:1.9">' +
                '<li><strong>物理备份还原</strong>：保留排序规则、文件组、统计信息等库级设置，5GB 级库约 1 分钟；' +
                '要求源/目标在<strong>同一 SQL Server 实例</strong>，并会留下一个 .bak 文件（默认保留，便于回滚/归档）。</li>' +
                '<li>副本是「无限次测试」的安全对象：验证失败可以直接删掉重新还原。</li>' +
                '</ul>' +
                '<div class="field__label mt-16 mb-8">安全边界</div>' +
                '<ul class="fs-12" style="padding-left:18px;line-height:1.9">' +
                '<li>源库连接是只读代理：JDBC 层拒绝任何写语句，备份使用 COPY_ONLY，不修改数据、不影响备份链。</li>' +
                '<li>受保护库（' + esc(protectedDbs.join('、') || '无') + '）永远不会被创建、删除或覆盖。</li>' +
                '<li>执行前需要一次性确认令牌 + 手工输入副本库名，避免误触。</li>' +
                '</ul>',
        });
    }

    /* ----------------------------------------------------------------- 事件 */
    function bindEvents() {
        $('btnPreflight').addEventListener('click', preflight);
        $('btnExecute').addEventListener('click', executeCopy);
        $('btnGuide').addEventListener('click', showGuide);
        $('btnListDatabases').addEventListener('click', listDatabases);
        if ($('btnSuggestName')) {
            $('btnSuggestName').addEventListener('click', suggestName);
        }
        $('btnAddProfile').addEventListener('click', addProfile);

        if ($('backupFilePath')) {
            $('backupFilePath').addEventListener('input', () => $('planCard').classList.add('hidden'));
        }
        $('newDatabaseName').addEventListener('input', () => {
            validateName();
            $('planCard').classList.add('hidden');
        });
        $('sourceProfile').addEventListener('change', () => {
            loadSourceDatabases();
            $('planCard').classList.add('hidden');
            $('doneCard').classList.add('hidden');
        });
        if ($('sourceDatabase')) {
            $('sourceDatabase').addEventListener('change', () => {
                $('planCard').classList.add('hidden');
                $('doneCard').classList.add('hidden');
            });
        }
        $('targetProfile').addEventListener('change', () => {
            $('planCard').classList.add('hidden');
            $('doneCard').classList.add('hidden');
        });

        ['optDropIfExists'].forEach(id => {
            $(id).addEventListener('change', () => {
                $('planCard').classList.add('hidden');
                if ($('optDropIfExists').checked) {
                    DBM.toast('已启用「已存在则删除并还原」：目标库会被删除，请谨慎操作', 'warn', 7000);
                }
            });
        });
    }

    /* ------------------------------------------------------------------ 启动 */
    document.addEventListener('DOMContentLoaded', () => {
        fillProfiles();
        bindEvents();
        if (!profiles.length) {
            DBM.toast('还没有连接配置，请先到「连接管理」添加源连接与目标服务器', 'warn', 8000);
        }
    });
})();
