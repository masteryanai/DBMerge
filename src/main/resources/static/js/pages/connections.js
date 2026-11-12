/* 连接管理页面：连接卡片的新建 / 编辑 / 测试 / 列出数据库 / 删除。
 * 原生实现（无 jQuery），所有数据都通过 DBM.* 工具库请求 REST 接口。 */
(function () {
    'use strict';

    var esc = DBM.escapeHtml;
    var tpl = null;
    var formEl = null;
    var saving = false;
    var deleting = false;

    function ready(fn) {
        if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', fn);
        } else {
            fn();
        }
    }

    function $(selector, root) {
        return (root || document).querySelector(selector);
    }

    function $all(selector, root) {
        return Array.prototype.slice.call((root || document).querySelectorAll(selector));
    }

    function showFormError(message) {
        var box = formEl.querySelector('#connectionFormError');
        if (!box) {
            DBM.toast(message, 'error');
            return;
        }
        box.textContent = message;
        box.classList.remove('hidden');
    }

    function clearFormError() {
        var box = formEl.querySelector('#connectionFormError');
        if (box) {
            box.textContent = '';
            box.classList.add('hidden');
        }
    }

    function modalConfirmButton() {
        return document.querySelector('.modal-backdrop .modal__foot .btn--primary');
    }

    function toastAndReload(message) {
        DBM.toast(message, 'ok', 1200);
        window.setTimeout(function () {
            window.location.reload();
        }, 450);
    }

    /* 从卡片上的 data-* 还原一个「轻量连接对象」，交给 DBM.profileLabel 统一输出
     * 形如「[旧] ERP_OLD（升级前 · 基准） · SQL Server」的标签，避免各页面自行拼字符串。 */
    function profileOf(card) {
        if (!card) {
            return null;
        }
        var typeEl = card.querySelector('.conn-card__type span');
        return {
            role: card.getAttribute('data-role') || '',
            displayName: card.getAttribute('data-display') || card.getAttribute('data-name') || '',
            dbTypeLabel: card.getAttribute('data-db-type-label') ||
                (typeEl ? typeEl.textContent.replace(/\s+/g, ' ').trim() : ''),
            database: card.getAttribute('data-database') || '',
            readOnly: card.getAttribute('data-readonly') === 'true'
        };
    }

    function labelOf(card) {
        var label = DBM.profileLabel(profileOf(card));
        return label && label !== '-' ? label : '';
    }

    /* ------------------------------------------------------------ 表单 */

    function readOnlyInput() {
        return formEl.querySelector('#fReadOnly');
    }

    function syncRoleState() {
        var role = formEl.querySelector('#fRole').value;
        var isSource = role === 'OLD';
        var cb = readOnlyInput();
        var wrap = formEl.querySelector('#fReadOnlyWrap');
        var hint = formEl.querySelector('#fReadOnlyHint');
        var replica = formEl.querySelector('#fReplicaFields');
        if (replica) {
            replica.classList.toggle('hidden', role !== 'REPLICA');
        }
        if (isSource) {
            cb.checked = true;
            cb.disabled = true;
            wrap.classList.add('is-disabled');
            hint.textContent = '正式旧库（升级目标）由安全策略强制只读，且不允许直接合并；该开关不可关闭。';
        } else if (role === 'REPLICA') {
            cb.disabled = false;
            wrap.classList.remove('is-disabled');
            hint.textContent = '旧库副本可在界面执行合并演练；建议保持可写，并绑定来源正式旧库。';
        } else {
            cb.disabled = false;
            wrap.classList.remove('is-disabled');
            hint.textContent = '只读连接禁止一切写入；建议对生产库保持只读。';
        }
    }

    function syncDbTypeState() {
        var select = formEl.querySelector('#fDbType');
        var option = select.options[select.selectedIndex];
        var port = option ? option.getAttribute('data-port') : null;
        var portInput = formEl.querySelector('#fPort');
        portInput.placeholder = port ? '默认 ' + port : '留空使用默认端口';
        var oracle = select.value === 'ORACLE';
        formEl.querySelector('#fOracleSidField').classList.toggle('hidden', !oracle);
    }

    var connMode = 'host';

    function syncConnMode() {
        var seg = formEl.querySelector('#fConnMode');
        if (!seg) {
            return;
        }
        Array.prototype.forEach.call(seg.querySelectorAll('.segmented__item'), function (item) {
            item.classList.toggle('is-active', item.getAttribute('data-mode') === connMode);
        });
        Array.prototype.forEach.call(formEl.querySelectorAll('.js-host-field'), function (field) {
            field.classList.toggle('hidden', connMode === 'url');
        });
        var label = formEl.querySelector('#fJdbcUrlLabel');
        var req = formEl.querySelector('#fJdbcUrlReq');
        var hint = formEl.querySelector('#fJdbcUrlHint');
        var input = formEl.querySelector('#fJdbcUrl');
        var modeHint = formEl.querySelector('#fConnModeHint');
        if (connMode === 'url') {
            label.textContent = 'JDBC URL';
            req.classList.remove('hidden');
            input.placeholder = 'jdbc:sqlserver://db.example.com:1433;databaseName=ERP;encrypt=false;trustServerCertificate=true';
            hint.textContent = '直接粘贴包含端口的完整 JDBC URL；主机 / 端口 / 数据库名不再参与拼接。';
            modeHint.textContent = '当前使用完整 JDBC URL 连接，适合端口映射、实例名等特殊场景。';
        } else {
            label.textContent = '自定义 JDBC URL（可选）';
            req.classList.add('hidden');
            input.placeholder = '留空则按上方主机 / 端口 / 数据库自动拼接';
            hint.textContent = '填写后将忽略上方主机与数据库名的自动拼接，可直接指定 instanceName 等参数。';
            modeHint.textContent = '按主机与端口填写；跨网络映射或非默认端口场景，可直接切换到「JDBC URL」粘贴完整地址。';
        }
    }

    function setConnMode(mode) {
        connMode = mode === 'url' ? 'url' : 'host';
        syncConnMode();
    }

    function setFieldValue(id, value) {
        var el = formEl.querySelector('#' + id);
        if (!el) {
            return;
        }
        el.value = value === undefined || value === null ? '' : String(value);
    }

    function resetForm(role, dbType) {
        formEl.reset();
        clearFormError();
        setFieldValue('fId', '');
        var roleSelect = formEl.querySelector('#fRole');
        if (role) {
            roleSelect.value = role;
        }
        var dbSelect = formEl.querySelector('#fDbType');
        if (dbType) {
            dbSelect.value = dbType;
        }
        readOnlyInput().checked = false;
        readOnlyInput().disabled = false;
        formEl.querySelector('#fReadOnlyWrap').classList.remove('is-disabled');
        setFieldValue('fParentProfileId', '');
        setFieldValue('fCopiedDatabase', '');
        setFieldValue('fBackupFilePath', '');
        formEl.querySelector('#fPassword').placeholder = '新建连接必须填写密码';
        syncRoleState();
        syncDbTypeState();
        setConnMode('host');
    }

    function fillForm(card) {
        var d = card.dataset;
        clearFormError();
        setFieldValue('fId', d.id);
        setFieldValue('fName', d.name);
        setFieldValue('fRole', d.role);
        setFieldValue('fDbType', d.dbType);
        setFieldValue('fHost', d.host);
        setFieldValue('fPort', d.port);
        setFieldValue('fDatabase', d.database);
        setFieldValue('fUsername', d.username);
        setFieldValue('fJdbcUrl', d.jdbcUrl);
        setFieldValue('fRemark', d.remark);
        setFieldValue('fPassword', '');
        formEl.querySelector('#fPassword').placeholder = '留空 = 保留原密码';
        formEl.querySelector('#fOracleSid').checked = d.oracleSid === 'true';
        setFieldValue('fParentProfileId', d.parentProfileId);
        setFieldValue('fCopiedDatabase', d.copiedDatabase);
        setFieldValue('fBackupFilePath', d.backupFilePath);
        readOnlyInput().checked = d.readonly === 'true';
        syncRoleState();
        syncDbTypeState();
        setConnMode(d.jdbcUrl ? 'url' : 'host');
    }

    function collect() {
        var role = formEl.querySelector('#fRole').value;
        var portText = formEl.querySelector('#fPort').value;
        var cleanPort = '';
        if (portText !== null && String(portText).trim() !== '') {
            cleanPort = String(portText).trim();
        }
        return {
            id: formEl.querySelector('#fId').value || null,
            name: formEl.querySelector('#fName').value.trim(),
            role: role,
            dbType: formEl.querySelector('#fDbType').value,
            host: formEl.querySelector('#fHost').value.trim(),
            port: cleanPort,
            database: formEl.querySelector('#fDatabase').value.trim(),
            username: formEl.querySelector('#fUsername').value.trim(),
            password: formEl.querySelector('#fPassword').value,
            readOnly: role === 'OLD' ? true : readOnlyInput().checked,
            jdbcUrl: formEl.querySelector('#fJdbcUrl').value.trim(),
            oracleSid: formEl.querySelector('#fOracleSid').checked,
            remark: formEl.querySelector('#fRemark').value.trim(),
            parentProfileId: (formEl.querySelector('#fParentProfileId') || {}).value || '',
            copiedDatabase: ((formEl.querySelector('#fCopiedDatabase') || {}).value || '').trim(),
            backupFilePath: ((formEl.querySelector('#fBackupFilePath') || {}).value || '').trim()
        };
    }

    function validate(data, creating) {
        if (!data.name) {
            return '请填写连接名称。';
        }
        if (data.name.length > 60) {
            return '连接名称不能超过 60 个字符。';
        }
        if (data.jdbcUrl.length > 500) {
            return 'JDBC URL 不能超过 500 个字符。';
        }
        if (data.jdbcUrl && !/^jdbc:/i.test(data.jdbcUrl)) {
            return 'JDBC URL 需以 jdbc: 开头。';
        }
        if (connMode === 'url' && !data.jdbcUrl) {
            return '请填写完整的 JDBC URL。';
        }
        if (!data.jdbcUrl) {
            if (!data.host) {
                return '请填写主机地址，或填写自定义 JDBC URL。';
            }
            if (!data.database) {
                return '请填写数据库名，或填写自定义 JDBC URL。';
            }
        }
        if (!data.username) {
            return '请填写连接用户名。';
        }
        if (data.port) {
            var port = Number(data.port);
            if (!isFinite(port) || Math.floor(port) !== port || port < 1 || port > 65535) {
                return '端口必须是 1 ~ 65535 之间的整数。';
            }
        }
        if (creating && !data.password) {
            return '新建连接时密码不能为空。';
        }
        if (data.role === 'REPLICA' && !data.parentProfileId) {
            return '「旧库副本」必须选择它的来源（正式旧库连接）。';
        }
        return null;
    }

    function payloadOf(data) {
        return {
            id: data.id,
            name: data.name,
            role: data.role,
            dbType: data.dbType,
            host: data.host,
            port: data.port ? Number(data.port) : null,
            database: data.database,
            username: data.username,
            password: data.password,
            readOnly: data.readOnly,
            jdbcUrl: data.jdbcUrl,
            oracleSid: data.oracleSid,
            remark: data.remark,
            parentProfileId: data.parentProfileId || null,
            copiedDatabase: data.copiedDatabase || null,
            backupFilePath: data.backupFilePath || null
        };
    }

    /* ------------------------------------------------------------ 弹窗 */

    function restoreForm() {
        if (formEl && formEl.parentNode !== tpl) {
            tpl.appendChild(formEl);
        }
    }

    function openForm(card) {
        restoreForm();
        var editing = !!card;
        if (editing) {
            fillForm(card);
        } else {
            resetForm();
        }
        var title = editing ? '编辑连接' : '新建连接';
        var modal = DBM.modal({
            title: title,
            icon: 'bi-plug',
            size: 'modal--wide',
            body: formEl,
            confirmText: '保存连接',
            cancelText: '取消',
            confirmClass: 'btn--primary',
            onConfirm: function (close) {
                clearFormError();
                var data = collect();
                var error = validate(data, !editing);
                if (error) {
                    showFormError(error);
                    return false;
                }
                if (saving) {
                    return false;
                }
                saving = true;
                var btn = modalConfirmButton();
                if (btn) {
                    DBM.setBusy(btn, true, '保存中…');
                }
                DBM.post('/api/connections', payloadOf(data)).then(function (res) {
                    saving = false;
                    DBM.toast((editing ? '已更新连接：' : '已创建连接：') + (res.profile ? res.profile.name : data.name), 'ok');
                    var savedId = res.profile && res.profile.id;
                    if (savedId) {
                        try {
                            window.sessionStorage.setItem('dbm.retestConnectionId', savedId);
                        } catch (e) { /* 存储不可用时忽略 */ }
                    }
                    restoreForm();
                    close();
                    toastAndReload('配置已保存。');
                }).catch(function (e) {
                    saving = false;
                    if (btn) {
                        DBM.setBusy(btn, false);
                    }
                    showFormError(e.message || '保存失败。');
                });
                return false;
            }
        });
        // 表单被移入弹窗后重新绑定联动事件（每次打开都绑定在表单本体上，重复绑定无副作用）
        formEl.querySelector('#fRole').onchange = syncRoleState;
        formEl.querySelector('#fDbType').onchange = syncDbTypeState;
        var modeGroup = formEl.querySelector('#fConnMode');
        if (modeGroup) {
            modeGroup.onclick = function (event) {
                var btn = event.target.closest ? event.target.closest('.segmented__item') : null;
                if (btn) {
                    setConnMode(btn.getAttribute('data-mode'));
                }
            };
        }
        syncRoleState();
        syncDbTypeState();
        syncConnMode();
        initFormTest(editing ? card : null);
        var first = formEl.querySelector('#fName');
        if (first) {
            window.setTimeout(function () {
                first.focus();
            }, 60);
        }
        return modal;
    }

    /* ------------------------------------------------------------ 测试连接（配置详情弹窗内） */

    var testedCard = null;

    function fmtDateTime(ts) {
        var d = ts ? new Date(ts) : new Date();
        function pad(n) { return n < 10 ? '0' + n : '' + n; }
        return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate())
            + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
    }

    function setCardState(card, healthy, detail) {
        if (!card) {
            return;
        }
        var state = card.querySelector('.js-conn-state');
        if (!state) {
            return;
        }
        state.setAttribute('data-state', healthy ? 'ok' : 'error');
        state.setAttribute('title', detail || (healthy ? '连接成功' : '连接失败'));
        var label = state.querySelector('.conn-card__state-label');
        if (label) {
            label.textContent = healthy ? '连接成功' : '连接失败';
        }
        var dot = state.querySelector('.dot');
        if (dot) {
            dot.classList.toggle('dot--ok', healthy);
            dot.classList.toggle('dot--danger', !healthy);
        }
    }

    function renderFormTestResult(out, data, card) {
        var healthy = !!data.healthy;
        var message = data.message || (healthy ? '连接成功' : '连接失败');
        var parts = [];
        if (healthy) {
            parts.push('连接成功');
            if (data.serverVersion) { parts.push(data.serverVersion); }
            if (data.database) { parts.push(data.database); }
            if (data.millis != null) { parts.push(data.millis + ' ms'); }
            parts.push(fmtDateTime());
        } else {
            parts.push(message);
        }
        var text = parts.join(' · ');
        out.classList.remove('is-muted');
        out.innerHTML = '<span class="dot ' + (healthy ? 'dot--ok' : 'dot--danger') + '"></span>'
            + '<span class="' + (healthy ? '' : 'text-danger') + '">' + esc(text) + '</span>';
        setCardState(card, healthy, text);
        if (!healthy) {
            DBM.toast('连接失败：' + message, 'error', 8000);
        }
    }

    /** 对「已保存配置」发起真实连接测试：点击卡片状态徽标触发；只更新状态，成功不弹提示。 */
    function testSavedConnection(card, options) {
        options = options || {};
        if (!card || card.getAttribute('data-testing') === '1') {
            return;
        }
        var state = card.querySelector('.js-conn-state');
        var id = card.getAttribute('data-id');
        if (!state || !id) {
            return;
        }
        var label = state.querySelector('.conn-card__state-label');
        card.setAttribute('data-testing', '1');
        state.disabled = true;
        state.classList.add('is-testing');
        if (label) {
            label.textContent = '测试中…';
        }
        function finish() {
            card.removeAttribute('data-testing');
            state.disabled = false;
            state.classList.remove('is-testing');
        }
        DBM.post('/api/connections/' + encodeURIComponent(id) + '/test', {}).then(function (res) {
            finish();
            // 注意：res.ok 只代表请求成功，连接是否可用只看 healthy
            var healthy = !!(res && res.healthy === true);
            var message = (res && res.message) || '';
            var messageText = message.replace(/^连接失败：/, '');
            var parts = [];
            if (healthy) {
                parts.push('连接成功');
                if (res.serverVersion) { parts.push(res.serverVersion); }
                if (res.database) { parts.push(res.database); }
                if (res.millis != null) { parts.push(res.millis + ' ms'); }
            } else {
                parts.push('连接失败');
                if (messageText) { parts.push(messageText); }
            }
            parts.push(fmtDateTime());
            setCardState(card, healthy, parts.join(' · '));
            state.setAttribute('title', parts.join(' · ') + ' · 点击可重新测试');
            if (!healthy && !options.silent) {
                DBM.toast('连接失败：' + (messageText || '未知错误'), 'error', 8000);
            }
        }).catch(function (e) {
            finish();
            setCardState(card, false, '连接失败 · ' + fmtDateTime());
            state.setAttribute('title', '连接失败 · 点击可重新测试');
            if (!options.silent) {
                DBM.toast('连接失败：' + ((e && e.message) || '未知错误'), 'error', 8000);
            }
        });
    }

    function initFormTest(card) {
        testedCard = card || null;
        var row = formEl.querySelector('#connTestRow');
        var btn = formEl.querySelector('#btnTestInForm');
        var out = formEl.querySelector('#connTestResult');
        if (!row || !btn || !out) {
            return;
        }
        row.classList.remove('hidden');
        btn.disabled = false;
        out.innerHTML = '';
        out.classList.remove('is-muted');
        out.textContent = '测试会使用当前表单里填写的地址、账号与密码（即使尚未保存）。';
        out.classList.add('is-muted');
        btn.onclick = function () {
            var data = collect();
            var error = validateDraft(data);
            if (error) {
                DBM.toast(error, 'warn', 5000);
                return;
            }
            DBM.setBusy(btn, true, '测试中…');
            DBM.post('/api/connections/test-draft', payloadOf(data)).then(function (res) {
                DBM.setBusy(btn, false);
                renderFormTestResult(out, res, null);
            }).catch(function (e) {
                DBM.setBusy(btn, false);
                DBM.error(e);
            });
        };
    }

    /** 草稿测试只校验「连得上」所需字段，不要求名称 / 副本来源等保存时才用的信息。 */
    function validateDraft(data) {
        if (connMode === 'url' && !data.jdbcUrl) {
            return '请填写完整的 JDBC URL。';
        }
        if (!data.jdbcUrl) {
            if (!data.host) {
                return '请填写主机地址，或填写自定义 JDBC URL。';
            }
            if (!data.database) {
                return '请填写数据库名，或填写自定义 JDBC URL。';
            }
        }
        if (!data.username) {
            return '请填写连接用户名。';
        }
        if (data.port) {
            var port = Number(data.port);
            if (!isFinite(port) || Math.floor(port) !== port || port < 1 || port > 65535) {
                return '端口必须是 1 ~ 65535 之间的整数。';
            }
        }
        if (!data.id && !data.password) {
            return '新建连接测试前，请先填写密码。';
        }
        return null;
    }

    /* ------------------------------------------------------------ 页面帮助 */

    var HELP_HTML = ''
        + '<div class="conn-help">'
        + '<p class="mb-10">本页维护旧库（源库）、基准库以及旧库副本的连接配置，密码使用本地密钥加密后保存在 '
        + '<span class="mono">data/profiles.json</span>，页面上只显示打码密码，明文永不回显。</p>'
        + '<h4>连接类型</h4>'
        + '<ul><li><b>正式旧库</b>：源数据库，工具内强制只读，任何写入在发出前即被拦截。</li>'
        + '<li><b>基准库</b>：升级完成后存放期望状态的数据库，比对时作为基准。</li>'
        + '<li><b>旧库副本</b>：由备份还原产生的可写副本，允许在界面执行合并演练；正式脚本仍交 DBA 在正式旧库执行。</li>'
        + '<li><b>其他</b>：只做只读查询或比对参考的连接。</li></ul>'
        + '<h4>地址怎么填</h4>'
        + '<ul><li><b>主机 + 端口</b>：主机可写 <span class="mono">host</span> 或 <span class="mono">host:端口</span>；端口留空时按数据库类型使用默认端口（SQL Server 1433 / MySQL 3306 / PostgreSQL 5432 / Oracle 1521）。</li>'
        + '<li><b>JDBC URL</b>：跨网络隧道或需要实例名等参数时，直接粘贴完整地址，例如 '
        + '<span class="mono">jdbc:sqlserver://域名:端口;databaseName=库名;encrypt=false;trustServerCertificate=true</span>。</li></ul>'
        + '<h4>测试连接放在哪</h4>'
        + '<ul><li>卡片的「编辑」详情弹窗内提供「测试连接」：验证弹窗里当前填写的配置，未保存也能测；新建连接测试前需先填写密码。</li>'
        + '<li><b>卡片右上角的状态徽标可直接点击</b>：对已保存的配置发起测试并刷新状态（测试成功只更新状态，失败会在右下角弹出错误详情）。</li>'
        + '<li>保存连接后会按已保存的配置自动复测一次，因此外部状态始终对应“已生效”的配置。</li>'
        + '<li>卡片右上角显示最近一次检测状态（未测试 / 连接成功 / 连接失败），悬浮可看上次检测时间与信息。</li></ul>'
        + '<h4>安全兜底</h4>'
        + '<ul><li>旧库连接在 JDBC 层被包装为只读代理，并叠加 SQL 检测与目标库守卫三层保护；受保护库（如正式生产库）拒绝一切写入。</li></ul>'
        + '</div>';

    function openConnectionsHelp() {
        var m = DBM.modal({
            title: '连接配置说明',
            icon: 'bi-question-circle',
            size: 'modal--wide',
            body: HELP_HTML,
            confirmText: '知道了',
            cancelText: '',
            showFooter: true
        });
        var cancel = m.element.querySelector('[data-role="cancel"]');
        if (cancel) {
            cancel.style.display = 'none';
        }
    }

    /* ------------------------------------------------------------ 数据库列表 */

    function openDatabases(button) {
        var card = button.closest('.conn-card');
        var id = button.getAttribute('data-id');
        var name = labelOf(card) || button.getAttribute('data-name') || '';
        var modal = DBM.modal({
            title: '数据库列表 · ' + name,
            icon: 'bi-database',
            size: 'modal--wide',
            body: '<div class="muted fs-12"><span class="spinner"></span> 正在读取数据库列表…</div>',
            confirmText: '关闭',
            cancelText: '',
            showFooter: true
        });
        DBM.get('/api/connections/' + encodeURIComponent(id) + '/databases').then(function (res) {
            var names = res.databases || [];
            if (!names.length) {
                modal.body.innerHTML = '<div class="empty"><div class="empty__icon"><i class="bi bi-database-x"></i></div>' +
                    '<div class="empty__title">没有可访问的数据库</div>' +
                    '<div class="empty__desc">该连接可能没有查看数据库列表的权限。</div></div>';
                return;
            }
            var rows = names.map(function (item) {
                return '<div class="obj-row"><i class="bi bi-database muted"></i>' +
                    '<span class="obj-row__name">' + esc(item) + '</span></div>';
            }).join('');
            modal.body.innerHTML = '<div class="obj-list">' + rows + '</div>' +
                '<div class="fs-11 muted mt-8">共 ' + DBM.fmtNumber(names.length) + ' 个数据库（通过只读连接查询）</div>';
        }).catch(function (e) {
            modal.body.innerHTML = '<div class="alert alert--danger"><i class="bi bi-x-octagon"></i>' +
                '<div class="alert__body"><div class="alert__title">读取失败</div>' + esc(e.message || '未知错误') +
                '</div></div>';
        });
    }

    /* ------------------------------------------------------------ 删除连接 */

    function deleteConnection(button) {
        if (deleting) {
            return;
        }
        var card = button.closest('.conn-card');
        var id = button.getAttribute('data-id');
        var name = button.getAttribute('data-name') || '';
        var label = labelOf(card) || name;
        var role = card ? (card.getAttribute('data-role') || '') : '';
        var url = card ? card.querySelector('.conn-card__url').textContent : '';
        var details = [
            '<i class="bi bi-plug"></i>连接：' + esc(label),
            '<i class="bi bi-link-45deg"></i>地址：<span class="mono fs-11">' + esc(url) + '</span>'
        ];
        if (role === 'OLD') {
            details.push('<i class="bi bi-exclamation-triangle"></i>这是旧数据库（源库）连接，删除后需要重新创建才能继续做结构/数据比对。');
        }
        deleting = true;
        DBM.confirm({
            title: '删除连接配置',
            message: '删除后该连接将从本地配置中移除，已产生的比对结果文件不受影响。',
            details: details,
            tone: 'danger',
            confirmText: '永久删除',
            cancelText: '取消',
            requireTyping: name
        }).then(function (ok) {
            if (!ok) {
                deleting = false;
                return;
            }
            if (button && button.isConnected) {
                DBM.setBusy(button, true, '删除中…');
            }
            DBM.post('/api/connections/' + encodeURIComponent(id) + '/delete').then(function (res) {
                deleting = false;
                DBM.toast(res.message || ('已删除连接：' + label), 'ok');
                if (card && card.parentNode) {
                    card.parentNode.removeChild(card);
                }
                refreshEmptyState();
                if (!document.querySelector('#connectionGrid .conn-card')) {
                    window.setTimeout(function () {
                        window.location.reload();
                    }, 500);
                }
            }).catch(function (e) {
                deleting = false;
                if (button && button.isConnected) {
                    DBM.setBusy(button, false);
                }
                DBM.error(e);
            });
        });
    }

    /* ------------------------------------------------------------ 空状态 */

    // 卡片标题只显示库名：角色已由左侧徽标展示，去掉名称中的括号说明（页面展示层，不改数据）
    function stripConnectionCardNameSuffixes() {
        [].slice.call(document.querySelectorAll('.conn-card__name')).forEach(function (el) {
            var text = (el.textContent || '').trim();
            var shortName = text.replace(/[（(][^（）()]*[）)]\s*$/, '').trim();
            if (shortName) {
                el.textContent = shortName;
            }
        });
    }

    function refreshEmptyState() {
        var empty = document.getElementById('connectionsEmpty');
        if (!empty) {
            return;
        }
        var hasCards = !!document.querySelector('#connectionGrid .conn-card');
        empty.classList.toggle('hidden', hasCards);
    }

    /* ------------------------------------------------------------ 初始化 */

    ready(function () {
        var grid = document.getElementById('connectionGrid');
        var tplEl = document.getElementById('connectionFormTpl');
        if (!grid || !tplEl) {
            return;
        }
        tpl = tplEl;
        formEl = document.getElementById('connectionForm');
        refreshEmptyState();

        grid.addEventListener('click', function (event) {
            var button = event.target.closest('button');
            if (!button) {
                return;
            }
            if (button.classList.contains('js-edit')) {
                var card = button.closest('.conn-card');
                if (card) {
                    openForm(card);
                }
            } else if (button.classList.contains('js-conn-state')) {
                var stateCard = button.closest('.conn-card');
                if (stateCard) {
                    testSavedConnection(stateCard);
                }
            } else if (button.classList.contains('js-dbs')) {
                openDatabases(button);
            } else if (button.classList.contains('js-delete')) {
                deleteConnection(button);
            }
        });

        var createBtn = document.getElementById('createConnection');
        if (createBtn) {
            createBtn.addEventListener('click', function () {
                openForm(null);
            });
        }
        var emptyCreate = document.querySelector('#connectionsEmpty [data-action="create"]');
        if (emptyCreate) {
            emptyCreate.addEventListener('click', function () {
                openForm(null);
            });
        }
        var refreshBtn = document.getElementById('refreshConnections');
        if (refreshBtn) {
            refreshBtn.addEventListener('click', function () {
                window.location.reload();
            });
        }
        var helpBtn = document.getElementById('connectionsHelp');
        if (helpBtn) {
            helpBtn.addEventListener('click', openConnectionsHelp);
        }
        stripConnectionCardNameSuffixes();

        // 保存连接后自动用「已保存配置」复测一次，刷新卡片状态（失败会弹右下角错误提示）
        var pendingRetestId = null;
        try {
            pendingRetestId = window.sessionStorage.getItem('dbm.retestConnectionId');
        } catch (e) {
            pendingRetestId = null;
        }
        if (pendingRetestId) {
            try {
                window.sessionStorage.removeItem('dbm.retestConnectionId');
            } catch (e) { /* 忽略 */ }
            var retestCard = null;
            var cards = document.querySelectorAll('#connectionGrid .conn-card');
            for (var i = 0; i < cards.length; i++) {
                if (cards[i].getAttribute('data-id') === pendingRetestId) {
                    retestCard = cards[i];
                    break;
                }
            }
            if (retestCard) {
                window.setTimeout(function () {
                    testSavedConnection(retestCard);
                }, 250);
            }
        }
    });
})();
