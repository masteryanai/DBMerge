/*!
 * DBMerge — 中英文界面运行时翻译 (zh -> en)
 * ---------------------------------------------------------------------------
 * 文件：src/main/resources/static/js/i18n.js（UTF-8 无 BOM，纯 ES5，无依赖）
 *
 * 设计目标
 *   现有 Thymeleaf 模板与页面脚本全部输出中文。本文件不修改任何模板，
 *   而是在运行时遍历 DOM，把「中文原文」精确匹配成英文；切回中文时用
 *   记录的原文还原，因此模板无需改动即可获得中英切换能力。
 *
 * 引入方式（由 layout 统一引入，放在 app.js 之后即可）
 *   <script src="/js/app.js"></script>
 *   <script src="/js/i18n.js"></script>
 *
 * 常用 API（全局 window.DBM_I18N；若 window.DBM 已存在，同时挂到
 *          window.DBM.i18n，供页面脚本以 DBM.i18n.t(...) 使用）
 *
 *   DBM_I18N.getLang()                 -> 'zh' | 'en'
 *   DBM_I18N.setLang('en')             -> 立即翻译整页并写入 localStorage
 *   DBM_I18N.t('仪表盘')               -> 'Dashboard'
 *   DBM_I18N.t('当前筛选结果里 {count} 张表', { count: 3 })
 *   DBM_I18N.has('任务已取消')         -> true / false
 *   DBM_I18N.translate(element)        -> 手动翻译某个新插入的子树
 *   DBM_I18N.restore(element)          -> 手动还原某个子树（按记录）
 *   DBM_I18N.refresh()                 -> 重新应用当前语言（修复遗漏）
 *   DBM_I18N.onChange(fn)              -> 语言切换回调，返回取消函数
 *   DBM_I18N.languages                 -> ['zh', 'en']
 *   DBM_I18N.version                   -> 版本号
 *
 * 语言状态
 *   localStorage['dbm.lang'] 保存 'zh' / 'en'，默认 'zh'；首次加载时依次读取
 *   localStorage、window.DBM_PREFS.lang（layout 已在 head 中写入）。
 *   setLang 会同步更新 document.documentElement.lang（zh -> 'zh-CN'）。
 *
 * 翻译引擎
 *   1) 文本节点：对「去首尾空白、折叠内部空白」后的文本做精确匹配；命中后
 *      保留原文前后空白再写入译文（"  差异清单 " -> "  Diff list "），并用
 *      WeakMap（不支持时退化为节点上的 expando 属性）记录 { 原文, 译文 }。
 *      切回中文时，仅当节点仍是我们写入的译文才写回原文，避免覆盖动态内容。
 *   2) 属性：title / placeholder / aria-label / alt，规则与文本节点相同，
 *      每个元素用一张 { 属性名: { 原文, 译文 } } 表记录。
 *   3) document.title：整串不在字典时按分隔符（' · '、' | '、' - ' 等）拆出
 *      前缀查字典，再拼回后缀，例如「仪表盘 · DBMerge」->「Dashboard · DBMerge」。
 *   4) MutationObserver 监听 document.documentElement 的 childList /
 *      characterData / 上述四个属性，用于翻译 JS 动态渲染的内容（toast、弹窗、
 *      异步表格等）。批量应用时会先 disconnect，避免自己写入触发死循环。
 *      中文模式下 observer 只记录变更、不做替换；切到英文时再由全量遍历和
 *      后续 observer 回调统一翻译，因此切语言后动态内容同样正确。
 *   5) 跳过：script / style / noscript / template / code / pre / kbd / samp 子树、
 *      带 data-no-i18n 属性的子树、translate="no" 元素。
 *   6) 动态模式（DYNAMIC_RULES）：字典精确匹配失败后，再尝试少量正则规则，
 *      覆盖无法穷举的「数字 + 单位 / 时间 / 角色标签」拼接文本，例如
 *      「0 份历史快照」->「0 historical snapshots」、
 *      「更新于 03:34:11 · 共 0 条任务 · 每 2 秒自动刷新」、
 *      「方式=COPY」->「Method=COPY」、「scc（旧库 · 待升级）」等。
 *      动态译文与字典译文一样记录原文，切回中文时精确还原。
 *
 * data-no-i18n 保留原文
 *   任何需要保持中文原文的区块（如 SQL 预览、代码示例）加上该属性即可，
 *   其整个子树（含文本与属性）都不参与翻译，切换语言时也不会被还原逻辑触碰：
 *     <pre data-no-i18n>SELECT * FROM [dbo].[Users];</pre>
 *
 * 扩展其它语言（例如日语）
 *   1) 增加字典：var ZH_JA = { '仪表盘': 'ダッシュボード', ... };
 *   2) 注册：var TRANSLATIONS = { en: ZH_EN, ja: ZH_JA };
 *   3) HTML_LANG 增加 ja: 'ja'；normalizeLang 会自动接受 'ja' / 'ja-JP'。
 *   4) 新增语言同样以中文原文为 key，正文即「中文 -> 目标语言」映射；
 *      setLang('ja') 即生效，localStorage['dbm.lang'] 会保存 'ja'。
 *
 * 覆盖范围
 *   侧栏 / 顶栏 / 标签页 / 各页标题与卡片标题 / 统计卡标签 / 按钮 / 表头 /
 *   空态 / toast / confirm / 表单 placeholder / 帮助页标题、流程、术语与 FAQ，
 *   共 980+ 条（见文件末尾 ZH_EN），另有动态模式覆盖数字统计与角色标签。
 *   Java 后端拼接生成的动态文案（如审计详情、数据库返回的错误原文）与
 *   运行时拼接的自定义数字片段仍无法精确匹配，需在生成处调用
 *   DBM_I18N.t(...) 或在模板中使用 data-no-i18n 保留原文。
 * ---------------------------------------------------------------------------
 */
(function (window, document) {
    'use strict';

    var VERSION = '1.1.0';

    var STORAGE_KEY = 'dbm.lang';
    var DEFAULT_LANG = 'zh';
    var HTML_LANG = { zh: 'zh-CN', en: 'en' };
    var ATTRS = ['title', 'placeholder', 'aria-label', 'alt'];
    var TITLE_SEPARATORS = [' · ', ' | ', ' - ', ' — ', '·'];
    var SKIP_TAGS = {
        SCRIPT: 1,
        STYLE: 1,
        NOSCRIPT: 1,
        TEMPLATE: 1,
        CODE: 1,
        PRE: 1,
        KBD: 1,
        SAMP: 1
    };
    var OBSERVE_OPTIONS = {
        subtree: true,
        childList: true,
        characterData: true,
        attributes: true,
        attributeFilter: ATTRS
    };

    var hasOwn = function (obj, key) {
        return Object.prototype.hasOwnProperty.call(obj, key);
    };

    var canWeakMap = (typeof window.WeakMap === 'function');
    var TEXT_EXPANDO = '__dbmI18nText';
    var ATTR_EXPANDO = '__dbmI18nAttrs';
    var textRecords = canWeakMap ? new window.WeakMap() : null;
    var attrRecords = canWeakMap ? new window.WeakMap() : null;

    /* =======================================================================
     * 字典
     *   key   = 中文原文（与模板/脚本中的文本节点一致）
     *   value = 英文译文（按钮用短语式，句子首字母大写）
     * 分组注释仅用于维护，不影响运行。
     * ===================================================================== */

    /* @DICT-BEGIN */
    var ZH_EN = {
        // ===== 导航 / 布局 (navigation & layout) =====
        '合并引导': 'Merge Guide',
        '仪表盘': 'Dashboard',
        '表结构比对': 'Schema Compare',
        '数据比对': 'Data Compare',
        '备份还原副本': 'Backup / Restore Copy',
        '备份 / 还原副本': 'Backup / Restore Copy',
        '连接管理': 'Connections',
        '任务中心': 'Jobs',
        '数据清理': 'Cleanup',
        '审计与安全': 'Audit & Security',
        '使用说明': 'Help',
        '使用帮助': 'Help',
        '合并向导': 'Merge Wizard',
        '比对与同步': 'Compare & Sync',
        '概览': 'Overview',
        '数据库': 'Database',
        '系统': 'System',
        '开始': 'Start',
        '管理': 'Manage',
        '全部关闭': 'Close all',
        '关闭全部标签页': 'Close all tabs',
        '收起侧边栏': 'Collapse sidebar',
        '收起侧边栏（扩大作业空间）': 'Collapse sidebar (more workspace)',
        '只读保护': 'Read-only protection',
        '源库只读保护': 'Source read-only protection',
        '已启用': 'Enabled',
        '个任务执行中': 'jobs running',
        '数据安全模式：': 'Data safety mode:',
        // ===== 通用动作 (common actions) =====
        '关闭': 'Close',
        '取消': 'Cancel',
        '确认': 'Confirm',
        '确定': 'OK',
        '删除': 'Delete',
        '刷新': 'Refresh',
        '刷新中…': 'Refreshing…',
        '全选': 'Select all',
        '全不选': 'Deselect all',
        '保存': 'Save',
        '保存中…': 'Saving…',
        '编辑': 'Edit',
        '继续': 'Continue',
        '下载': 'Download',
        '查看差异': 'View differences',
        '查看全部任务': 'View all jobs',
        '查看审计日志': 'View audit log',
        '加载': 'Load',
        '加载中': 'Loading',
        '加载中…': 'Loading…',
        '正在处理中，请勿重复操作。': 'An operation is in progress. Please do not repeat it.',
        '正在处理…': 'Processing…',
        '请稍候': 'Please wait',
        '提交中': 'Submitting',
        '测试连接': 'Test connection',
        '测试中…': 'Testing…',
        '保存连接': 'Save connection',
        '新建连接': 'New connection',
        '编辑连接': 'Edit connection',
        '删除连接': 'Delete connection',
        '删除连接配置': 'Delete connection profile',
        '清空': 'Clear',
        '清空勾选': 'Clear selection',
        '清空本类': 'Clear this category',
        '移出忽略': 'Remove from ignored',
        '忽略已选表': 'Ignore selected tables',
        '忽略此表': 'Ignore this table',
        '开始比对': 'Start comparison',
        '开始结构比对': 'Start schema comparison',
        '开始备份还原': 'Start backup / restore',
        '开始清理': 'Start cleanup',
        '开始执行合并': 'Start merge',
        '开始进行数据库合并': 'Start database merge',
        '生成合并步骤': 'Generate merge steps',
        '导出 SQL 脚本': 'Export SQL script',
        '导出脚本': 'Export script',
        '导出正式合并脚本': 'Export final merge script',
        '导出演练报告': 'Export rehearsal report',
        '导出脚本 + 演练报告': 'Export script + rehearsal report',
        '同步到待升级库': 'Sync to target database',
        '确认同步': 'Confirm sync',
        '确认数据同步': 'Confirm data sync',
        '取消任务': 'Cancel job',
        '重新准备': 'Prepare again',
        '准备合并': 'Prepare merge',
        '审阅合并步骤': 'Review merge steps',
        '退出引导': 'Exit guide',
        '去做一次比对': 'Run a comparison',
        '去做一次结构比对': 'Run a schema comparison',
        '前往连接管理': 'Go to Connections',
        '立即刷新': 'Refresh now',
        '刷新历史': 'Refresh history',
        '下载 .sql': 'Download .sql',
        '复制目录': 'Copy directory',
        '知道了': 'Got it',
        '请选择…': 'Select…',
        '下一页': 'Next',
        '上一页': 'Previous',
        '去比对': 'Go compare',
        '继续等待': 'Keep waiting',
        '拒绝': 'Deny',
        '放行': 'Allow',
        '新建比对': 'New comparison',
        // ===== 状态 / 结果 (status) =====
        '状态': 'Status',
        '类型': 'Type',
        '全部': 'All',
        '未知': 'Unknown',
        '未知类型': 'Unknown type',
        '未知原因': 'Unknown reason',
        '未知错误': 'Unknown error',
        '已完成': 'Completed',
        '已取消': 'Canceled',
        '成功': 'Success',
        '失败': 'Failed',
        '执行中': 'Running',
        '执行中…': 'Running…',
        '运行中': 'Running',
        '进行中': 'In progress',
        '排队中': 'Queued',
        '准备中': 'Preparing',
        '准备中…': 'Preparing…',
        '检查中': 'Checking',
        '读取中': 'Reading',
        '读取中…': 'Reading…',
        '取消中…': 'Canceling…',
        '删除中…': 'Deleting…',
        '生成中': 'Generating',
        '生成中…': 'Generating…',
        '创建中': 'Creating',
        '待执行': 'Pending',
        '已执行': 'Executed',
        '已跳过': 'Skipped',
        '已清理': 'Cleaned',
        '已刷新': 'Refreshed',
        '已导出': 'Exported',
        '已删除': 'Deleted',
        '已合并': 'Merged',
        '已忽略': 'Ignored',
        '待插入': 'To insert',
        '待更新': 'To update',
        '待删除': 'To delete',
        '待升级': 'To upgrade',
        '错误': 'Error',
        '信息': 'Info',
        '消息': 'Message',
        '说明': 'Description',
        '备注': 'Notes',
        '详情': 'Details',
        '操作': 'Actions',
        '时间': 'Time',
        '创建时间': 'Created',
        '大小': 'Size',
        '端口': 'Port',
        '主机': 'Host',
        '用户名': 'Username',
        '密码': 'Password',
        '数据库名': 'Database name',
        '数据库类型': 'Database type',
        '连接名称': 'Connection name',
        '连接配置': 'Connection profile',
        '来源': 'Source',
        '级别': 'Level',
        '进度': 'Progress',
        '耗时': 'Elapsed',

        // ===== 页面 / 卡片标题 (page & card titles) =====
        '操作说明': 'Instructions',
        '使用流程': 'Workflow',
        '标准作业流程': 'Standard workflow',
        '工具定位': 'What this tool is for',
        '安全模型（三重保护）': 'Security model (triple protection)',
        '三层只读保护': 'Three layers of read-only protection',
        '数据库支持矩阵': 'Database support matrix',
        '四种数据库类型': 'Four database types',
        '术语表': 'Glossary',
        '常见问题': 'FAQ',
        '比对设置': 'Comparison settings',
        '同步选项': 'Sync options',
        '差异表清单': 'Diff tables',
        '全部差异表': 'All diff tables',
        '数据差异表': 'Data diff table',
        '行差异明细': 'Row details',
        '差异清单': 'Diff list',
        '结构比对结果': 'Schema comparison results',
        '数据比对结果': 'Data comparison results',
        '预检查结果': 'Precheck results',
        '合并结果': 'Merge result',
        '合并任务': 'Merge job',
        '合并方式': 'Merge mode',
        '合并演练': 'Merge rehearsal',
        '合并执行中': 'Merge in progress',
        '合并导出批次': 'Merge export batches',
        '历史合并记录': 'Merge history',
        '历史合并引导': 'Merge guide history',
        '历史比对': 'Comparison history',
        '最近的备份还原任务': 'Recent backup / restore jobs',
        '备份还原设置': 'Backup / restore settings',
        '最近任务': 'Recent jobs',
        '最近检测': 'Last check',
        '最近检测结果': 'Latest check result',
        '最近结构比对': 'Recent schema comparisons',
        '最近数据比对': 'Recent data comparisons',
        '运行中任务': 'Running jobs',
        '累计比对结果': 'Cumulative comparison results',
        '快捷操作': 'Quick actions',
        '空间概览': 'Space overview',
        '数据库连接': 'Database connections',
        '选择合并方式': 'Choose merge mode',
        '选择要比对的表': 'Select tables to compare',
        '选择表（默认全部）': 'Select tables (all by default)',
        '数据清理（可选）': 'Cleanup (optional)',
        '合并向导 · 操作说明': 'Merge Wizard · Instructions',
        '合并引导 ·': 'Merge Guide ·',
        '数据库列表 ·': 'Database list ·',
        '正式执行与复核': 'Formal run and review',
        '结果说明': 'Result summary',
        '变更方向约定': 'Change direction convention',
        '数据方向约定': 'Data direction convention',
        '采集范围': 'Collection scope',
        '只读采集': 'Read-only capture',
        '参与同步': 'Include in sync',
        '表属性': 'Table properties',
        '表详情': 'Table details',
        '任务详情': 'Job details',
        '任务标题': 'Job title',
        '任务总数': 'Total jobs',
        '比对对象': 'Compared objects',
        '有差异对象': 'Objects with differences',
        '破坏性变更': 'Destructive changes',
        '字段差异': 'Field differences',
        '索引差异': 'Index differences',
        '约束差异': 'Constraint differences',
        '新增行': 'Inserted rows',
        '更新行': 'Updated rows',
        '删除行': 'Deleted rows',
        '无主键表': 'Tables without primary keys',
        '比对异常': 'Comparison errors',
        '总行数': 'Total rows',
        '总占用': 'Total usage',
        '可清理数据': 'Cleanable data',
        '可清理': 'Cleanable',
        '语句数': 'Statements',
        '段落数': 'Paragraphs',
        '数据行': 'Data rows',
        '最新快照对象数': 'Objects in latest snapshot',
        '比对耗时': 'Comparison time',
        '比对时间': 'Compared at',
        '比对表': 'Compared table',
        '差异表': 'Diff tables',
        '差异': 'Difference',
        '变更数': 'Changes',
        '破坏性': 'Destructive',
        '对象': 'Object',
        '动作': 'Action',
        '主键': 'Primary key',
        '唯一键': 'Unique key',
        '唯一索引': 'Unique index',
        '普通索引': 'Regular index',
        '索引': 'Index',
        '约束': 'Constraint',
        '字段': 'Field',
        '文件：': 'File:',
        '引用:': 'Reference:',
        '开始：': 'Started:',
        '结束：': 'Ended:',
        '耗时：': 'Elapsed:',
        '创建：': 'Created:',
        '更新于': 'Updated',
        '目标服务器': 'Target server',
        '源数据库': 'Source database',
        '目标库': 'Target database',
        '旧库': 'Old database',
        '基准库': 'Baseline database',
        '基准': 'Baseline',
        '比对': 'Comparison',
        '结构比对': 'Schema comparison',
        '结构合并': 'Schema merge',
        '数据合并': 'Data merge',
        '任务': 'Job',
        '任务（Job）': 'Job',
        '连接': 'Connection',

        // ===== 空态 (empty states) =====
        '还没有任何数据库连接': 'No database connections yet',
        '还没有比对结果': 'No comparison results yet',
        '还没有任何任务': 'No jobs yet',
        '还没有审计记录': 'No audit records yet',
        '暂无历史比对': 'No comparison history',
        '暂无任务记录': 'No job records',
        '还没有表清单': 'No table list yet',
        '还没有备份还原任务': 'No backup / restore jobs yet',
        '还没有结构比对记录': 'No schema comparisons yet',
        '还没有数据比对记录': 'No data comparisons yet',
        '还没有被忽略的表': 'No ignored tables yet',
        '没有被忽略的对象': 'No ignored objects',
        '没有被忽略的对象。': 'No ignored objects.',
        '没有被忽略的数据表。': 'No ignored data tables.',
        '尚无审计文件': 'No audit files yet',
        '没有匹配的表': 'No matching tables',
        '没有匹配的表。': 'No matching tables.',
        '没有异常': 'No errors',
        '没有可执行的变更语句': 'No executable change statements',
        '没有新增 / 删除行': 'No rows inserted or deleted',
        '全部表都有键': 'All tables have keys',
        '当前列表没有已勾选的表': 'No tables selected in the current list',
        '没有符合当前筛选条件的任务': 'No jobs match the current filters',
        '没有符合当前筛选条件的审计记录': 'No audit records match the current filters',
        '当前筛选结果里': 'In current filter results',
        '没有可复制的审计目录路径。': 'No audit directory path to copy.',

        // ===== 表单 / 筛选 / placeholder =====
        '搜索表名…': 'Search table name…',
        '搜索表名 / 架构…': 'Search table / schema…',
        '搜索动作 / 对象 / 详情': 'Search action / object / details',
        '搜索标题 / 类型 / 任务 ID': 'Search title / type / job ID',
        '按级别筛选': 'Filter by level',
        '按状态筛选': 'Filter by status',
        '请选择审计文件…': 'Select an audit file…',
        '例如：scc': 'e.g. scc',
        '例如：scc_2': 'e.g. scc_2',
        '例如：新数据库 scc_2': 'e.g. new database scc_2',
        '例如 scc_copy_20261030': 'e.g. scc_copy_20261030',
        '127.0.0.1 或实例名': '127.0.0.1 or instance name',
        '留空 = 保留原密码': 'Leave blank = keep current password',
        '留空使用默认端口': 'Leave blank to use the default port',
        '留空使用该类型默认端口': 'Leave blank to use the default port for this type',
        '留空 = 使用连接配置里的库': 'Leave blank = use the database from the connection profile',
        '留空则按上方主机 / 端口 / 数据库自动拼接': 'Leave blank to build it from the host / port / database above',
        '自定义 JDBC URL（可选）': 'Custom JDBC URL (optional)',
        '备份文件路径（服务器视角，可留空）': 'Backup file path (server-side, optional)',
        '还原时使用的 .bak 路径': '.bak path used for restore',
        '连接配置名称（默认取库名）': 'Connection profile name (defaults to the database name)',
        '副本数据库名称': 'Copy database name',
        '目标数据库名（可选）': 'Target database name (optional)',
        '例如：升级前备份库，只读访问': 'e.g. pre-upgrade backup, read-only access',
        '源数据库（要备份的库）': 'Source database (to back up)',
        '目标服务器（副本还原位置）': 'Target server (copy restore destination)',
        '源连接（备份来源）': 'Source connection (backup source)',
        '备份文件（可选）': 'Backup file (optional)',
        '仅统计差异计算耗时，不含采集结构的时间': 'Only diff computation time, excluding schema collection',
        '旧数据库在整个工具中始终以只读方式访问': 'Old databases are always accessed read-only throughout the tool',
        '开启后每 2 秒自动刷新任务进度': 'Refresh job progress automatically every 2 seconds when enabled',
        '合并引导（一步步完成备份、结构合并、数据合并与整体导出）': 'Merge Guide (step-by-step backup, schema merge, data merge, and final export)',
        '数据清理（删除本地的比对结果、脚本与记录，释放磁盘空间）': 'Cleanup (delete local comparison results, scripts and records to free disk space)',
        '备份还原副本（SSMS 备份 → 还原成新库）': 'Backup / Restore Copy (SSMS backup → restore as a new database)',
        '备份 / 还原副本使用说明': 'Backup / Restore Copy guide',
        '表结构比对使用说明': 'Schema Compare guide',
        '数据比对使用说明': 'Data Compare guide',
        '允许删除对象': 'Allow object drops',
        '允许破坏性变更': 'Allow destructive changes',
        '内嵌标签页': 'Embedded tabs',
        '只读连接': 'Read-only connection',
        '可写连接': 'Writable connection',
        '受保护库': 'Protected database',
        '受保护数据库': 'Protected database',
        '源连接': 'Source connection',
        '服务器版本：': 'Server version:',
        '验证通过后': 'After validation',
        '需谨慎确认': 'Confirm with care',
        '全选可合并导出的记录（仅执行成功）': 'Select records available for merge export (successful ones only)',
        '取消当前列表里所有表的勾选（不影响其它筛选下已选的表）': 'Deselect all tables in the current list (does not affect selections under other filters)',
        '允许生成 DROP TABLE / DROP COLUMN 等删除语句': 'Allow DROP TABLE / DROP COLUMN and other destructive statements',
        '关闭后只生成新增类语句，不生成可能丢数据的变更与索引/约束重建': 'When off, only additive statements are generated; lossy changes and index / constraint rebuilds are skipped',
        '类型收窄、NULL→NOT NULL 等破坏性变更仍会生成（标记为高风险）': 'Destructive changes such as type narrowing and NULL → NOT NULL are still generated (flagged as high risk)',
        '如果同名数据库已存在，先删除再还原（危险，不可恢复）': 'Drop and restore if a database with the same name exists (dangerous, irreversible)',
        '把已勾选的表移出忽略：恢复后重新参与脚本生成 / 同步 / 合并': 'Remove selected tables from ignored: they rejoin script generation / sync / merge',
        '把已勾选的数据表标记为忽略：不导出脚本、不同步、不参与合并；可在「已忽略」里恢复': 'Ignore selected data tables: no script export, sync, or merge; restore them in Ignored',
        '按源库名 + 当前时间生成建议名，填入后仍可修改': 'The suggested name uses the source database name and current time; you can edit it after filling in',
        '查看这次结构比对结果：': 'View this schema comparison result:',
        '查看这次数据比对结果：': 'View this data comparison result:',
        '复制审计目录路径': 'Copy audit directory path',
        '该数据库在受保护列表中，禁止任何写入': 'This database is on the protected list; all writes are forbidden',
        '该名称属于受保护库，禁止创建或覆盖': 'This name belongs to a protected database; creating or overwriting is forbidden',
        '受保护库不能作为副本目标': 'Protected databases cannot be used as a copy target',
        '目标连接是只读连接，无法在其上还原数据库': 'The target connection is read-only; a database cannot be restored onto it',
        '源连接与目标服务器不能是同一个连接配置': 'The source connection and target server cannot use the same connection profile',
        '基准库与待升级库不能是同一个连接配置': 'The baseline and target databases cannot use the same connection profile',
        '备份还原只支持 SQL Server 源库': 'Backup / restore supports only SQL Server source databases',
        '无法读取源连接的数据库列表：': 'Failed to read the database list for the source connection:',
        '无法行级比对，请人工处理': 'Row-level comparison is unavailable; handle this manually',
        '新建连接必须填写密码': 'A password is required for a new connection',
        '新建连接时密码不能为空。': 'The password cannot be empty for a new connection.',
        '连接名称不能超过 60 个字符。': 'The connection name cannot exceed 60 characters.',
        '端口必须是 1 ~ 65535 之间的整数。': 'The port must be an integer between 1 and 65535.',
        'JDBC URL 不能超过 500 个字符。': 'The JDBC URL cannot exceed 500 characters.',
        '副本库名只能包含字母、数字、下划线，且不能以数字开头（最长 64）': 'The copy database name may contain only letters, digits, and underscores, and must not start with a digit (max 64)',
        '副本名称只能包含字母、数字、下划线，且不能以数字开头。': 'The copy name may contain only letters, digits, and underscores, and must not start with a digit.',
        '单表最大行数必须是正整数': 'Max rows per table must be a positive integer',
        '请填写连接名称。': 'Enter a connection name.',
        '请填写连接用户名。': 'Enter the connection username.',
        '请填写数据库名，或填写自定义 JDBC URL。': 'Enter a database name, or a custom JDBC URL.',
        '请填写主机地址，或填写自定义 JDBC URL。': 'Enter a host, or a custom JDBC URL.',
        '请填写副本数据库名称': 'Enter the copy database name',
        '请填写副本数据库名称。': 'Enter the copy database name.',
        '复制失败，请手动选择路径：': 'Copy failed. Please select the path manually:',

        // ===== 统计 / 差异描述 (stats & diff labels) =====
        '目标库多出': 'Extra in target',
        '目标库缺失': 'Missing in target',
        '整表缺失': 'Missing table',
        '整表新增': 'Added table',
        '定义不同': 'Definition differs',
        '定义不同·生成 ALTER': 'Definition differs · generate ALTER',
        '定义不同 · 生成 ALTER': 'Definition differs · generate ALTER',
        '结构一致': 'Schema matches',
        '索引结构一致': 'Index structure matches',
        '约束结构一致': 'Constraint structure matches',
        '字段结构一致': 'Field structure matches',
        '两边同名表': 'Tables with the same name on both sides',
        '两边同名的全部表': 'All tables with the same name on both sides',
        '全部表与视图': 'All tables and views',
        '表 + 视图': 'Tables + views',
        '待升级库多出·需删除': 'Extra in target · to delete',
        '待升级库缺失·需创建': 'Missing in target · to create',
        '目标库缺失 · 需要在目标库创建': 'Missing in target · must be created in the target',
        '目标库多出的行（默认不同步）': 'Extra rows in the target (not synced by default)',
        '目标库多出 · 仅在「允许删除对象」时可 DROP': 'Extra in target · DROP only when Allow object drops is on',
        '主键相同但内容不同': 'Same primary key but different content',
        '无（全行匹配）': 'None (all rows match)',
        '（无详情）': '(no details)',
        '（仅列出前 8 条）': '(only the first 8 shown)',
        '（已忽略': '(ignored',
        '（可继续修改）': '(you can still edit it)',
        '（自动生成）': '(auto-generated)',
        '（由服务器自动生成）': '(generated by the server)',
        '（密码需要手工补充）': '(the password must be added manually)',
        '（同步仍可继续）': '(sync can still continue)',
        '（已在副本执行）': '(already run on the copy)',
        '（未指定数据库）': '(no database specified)',
        '（仅脚本）': '(script only)',
        '（不使用结构比对）': '(do not use schema comparison)',
        '（不使用数据比对）': '(do not use data comparison)',
        '使用当前已有库进行合并': 'Use an existing database for the merge',
        '创建新的备份库进行合并': 'Create a new backup database for the merge',
        '使用历史比对结果进行合并': 'Merge using historical comparison results',
        '选择一次结构比对 / 数据比对的结果，以及要改造的待升级库': 'Select a schema / data comparison result and the target database to upgrade',
        '复用之前已经做过的结构比对 / 数据比对结果，直接进入合并步骤，不重新比对。': 'Reuse previous schema / data comparison results and go straight to the merge steps without re-comparing.',
        '正式执行目标': 'Execution target',
        '来源正式旧库': 'From production old database',
        '来源正式旧库：': 'From production old database: ',
        '备份与复制库：': 'Backup and copy databases:',
        '基准库（期望）': 'Baseline database (expected)',
        '基准库（期望数据）': 'Baseline database (expected data)',
        '基准库（期望状态）': 'Baseline database (expected state)',
        '基准库=升级后的新库': 'Baseline DB = the upgraded new database',
        '升级后的新库': 'New upgraded database',
        '待升级库=旧库副本': 'Target DB = old DB copy',
        '待升级库（演练）': 'Target database (rehearsal)',
        '待升级库（写入目标）': 'Target database (write target)',
        '待升级库（要改造的库）': 'Target database (to be upgraded)',
        '待升级库 = 本次升级要写入的目标库': 'Target database = the database to write during this upgrade',
        '旧库 / 新库 / 其它': 'Old / New / Other',
        '旧库 / 源库（OLD）': 'Old / source (OLD)',
        '新库 / 目标库（NEW）': 'New / target (NEW)',
        '旧库连接': 'Old database connection',
        '旧库连接由安全策略强制只读': 'The old database connection is forced read-only by the security policy',
        '旧库副本的关联信息': 'Old DB copy association info',
        '旧库的副本': 'Old DB copy',
        '为副本建连接': 'Create a connection for the copy',
        '为副本创建连接配置': 'Create a connection profile for the copy',
        '副本指定为待升级库': 'Use the copy as the target database',
        '副本对应的源库名': 'Source database name of the copy',
        '副本已创建': 'Copy created',
        '副本已创建：': 'Copy created:',
        '副本已创建并已关联为「旧库副本」连接': 'Copy created and linked as the Old DB copy connection',
        '副本库创建完成：': 'Copy database created:',
        '会创建副本库': 'A copy database will be created',
        '基准库 → 待升级库': 'Baseline DB → Target DB',
        '基准库 → 演练目标库': 'Baseline DB → Rehearsal target DB',
        '准备数据库 → 结构合并 → 数据合并 → 整体导出': 'Prepare DB → Schema merge → Data merge → Final export',
        '备份文件': 'Backup file',
        '备份文件保留在：': 'The backup file is kept in:',
        '保存在本地数据目录': 'Saved in the local data directory',
        '全部保存在本地数据目录': 'All saved in the local data directory',
        '备份过程对源库只读': 'The source database stays read-only during backup',
        '物理备份还原（同 SSMS：备份 → 还原）': 'Physical backup / restore (same as SSMS: backup → restore)',
        '只读代理': 'Read-only proxy',
        '只读连接（正式旧库角色强制开启）': 'Read-only connection (forced for the production old DB role)',
        'SQL Server · 只读': 'SQL Server · read-only',
        '已按默认策略忽略': 'Ignored by the default policy',
        '默认忽略仅创建/修改时间不同的表': 'Tables differing only by created / modified time are ignored by default',
        '未选择（请至少启用一项）': 'Nothing selected (enable at least one)',
        '整库（结构 + 数据 + 视图 + 全部对象）': 'Whole database (schema + data + views + all objects)',
        '整库单事务（失败全部回滚）': 'Whole-database single transaction (rollback on failure)',
        '整库单事务，任一表失败会回滚本次全部数据': 'Single transaction for the whole database; any table failure rolls back all data',
        '按表提交，失败的表会单独回滚': 'Per-table commit; failed tables roll back individually',
        '或继续同步让工具按表回滚。': 'Or continue syncing and let the tool roll back table by table.',
        '数据合并整库单事务': 'Data merge in a single database-wide transaction',
        '部分行无法解析，已跳过。': 'Some rows could not be parsed and were skipped.',
        '检测到唯一键冲突': 'Unique key conflict detected',
        '唯一键预检未完成：': 'Unique key precheck incomplete:',
        '唯一键预检只覆盖了部分表（': 'Unique key precheck covered only some tables (',
        '个待升级库多出对象）': 'extra objects in the target database)',
        '目标库缺少、需要插入': 'Missing in the target and must be inserted',
        '当前没有运行中的任务，可以放心清理。': 'No jobs are running; it is safe to clean up.',
        '连接配置、密码与密钥不在清理范围内。': 'Connection profiles, passwords, and keys are not affected by cleanup.',
        '只删除本地保存的合并记录与脚本，不会影响任何数据库。': 'Only locally saved merge records and scripts are deleted; no database is affected.',
        '删除后无法恢复，相关数据需要重新生成。': 'Deletion cannot be undone; the related data must be regenerated.',
        '删除后无法恢复；相关的比对结果或脚本需要重新生成。': 'Deletion cannot be undone; related comparison results or scripts must be regenerated.',
        '删除后该连接将从本地配置中移除，已产生的比对结果文件不受影响。': 'The connection is removed from local configuration; existing comparison result files are unaffected.',
        '确定删除这条引导记录吗？已保存的脚本会一并删除。': 'Delete this guide record? Saved scripts will be deleted too.',
        '取消后任务会在下一个检查点停止，已经产生的部分结果可能不完整。': 'The job stops at the next checkpoint after cancellation; partial results may be incomplete.',
        '数据量大时可能需要几分钟，请勿关闭页面或重复点击。': 'Large datasets may take several minutes; do not close the page or click again.',
        '结构合并整体事务执行中，任一条失败会全部回滚；请勿重复点击。': 'Schema merge runs as a single transaction; any failure rolls everything back. Do not click again.',
        '物理备份 + 还原通常几秒到几分钟，请勿关闭页面或重复点击。': 'Physical backup and restore usually take seconds to minutes; do not close the page or click again.',
        '只做数据合并时，最终导出会允许你选一条历史结构脚本一起拼接。': 'When merging data only, the final export lets you pick a historical schema script to concatenate.',
        '已忽略「待升级库多出」的对象：它们不参与清单与脚本，可在「已忽略」标签页恢复': 'Objects that are extra in the target are ignored: they are excluded from lists and scripts; restore them on the Ignored tab',
        '当前没有参与合并的对象：全部有差异的对象都在「已忽略」里，可切过去移出。': 'No objects participate in the merge: all differing objects are ignored; switch tabs to remove them.',
        '全部有差异的数据表都在「已忽略」里，可切过去移出。': 'All differing data tables are ignored; switch tabs to remove them from ignored.',
        '当前未启用「忽略待升级库多出部分」，所以没有对象被忽略。': 'Ignore extra objects in target is disabled, so no objects are ignored.',
        '「待升级库多出」的对象会显示在这里，可点「移出忽略」恢复。': 'Objects extra in the target are shown here; click Remove from ignored to restore them.',
        '已启用「允许删除对象」：脚本可能包含 DROP 语句，请仔细核对': 'Allow object drops is on: the script may contain DROP statements, review carefully',
        '已启用「已存在则删除并还原」：目标库会被删除，请谨慎操作': 'Drop and restore if exists is on: the target database will be dropped, proceed with care',
        '已启用「同步删除行」：待升级库多出的行将被删除，请谨慎操作': 'Sync deleted rows is on: extra rows in the target database will be deleted, proceed with care',
        '合并导出脚本（已选 0 条）': 'Merge export script (0 selected)',
        '已生成合并步骤，请在下方审阅。': 'Merge steps generated, review them below.',
        '建议先生成结构合并脚本（或执行合并）再进入数据合并。': 'Generate the schema merge script (or run the merge) before starting data merge.',
        '请先在待升级库执行合并，验证通过后再导出正式脚本。': 'Run the merge on the target database first, then export the final script after validation.',
        '调整搜索关键字或筛选条件试试。': 'Try adjusting the search keyword or filters.',
        '试试清空搜索关键字或切换到「全部」。': 'Try clearing the search keyword or switching to All.',
        '试试清空关键字、切换级别为「全部」或选择另一个审计文件。': 'Try clearing the keyword, switching level to All, or choosing another audit file.',
        '「旧」= 源数据库，工具内强制只读；「新」= 升级后的目标库。': '"Old" = the source database, forced read-only in this tool; "New" = the upgraded target database.',
        '升级前的数据库（scc），在本工具中永远只读，只做 SELECT 与元数据查询。': 'The pre-upgrade database (scc) is always read-only in this tool; only SELECT and metadata queries are made.',
        '升级后的数据库（scc_2），结构或数据写操作只能指向这类目标或你显式指定的库。': 'The upgraded database (scc_2): schema or data writes only target this kind of database or a database you explicitly choose.',
        '某一时刻从数据库读取到的表结构集合，保存为本地 JSON，用于后续比对与留档。': 'A snapshot of table structures read from a database at a point in time, saved as local JSON for later comparison and records.',
        '基准库 = 升级后的新库（期望状态）；待升级库 = 旧库或旧库副本。': 'Baseline DB = the upgraded new database (expected state); Target DB = the old database or an old DB copy.',
        '按主键逐表比较两侧行数据，统计新增 / 删除 / 修改行，并生成同步语句。': 'Compare rows table by table by primary key, count inserted / deleted / modified rows, and generate sync statements.',
        '超过该行数的表将被跳过并提示，避免一次比对过久。': 'Tables exceeding this row count are skipped with a notice to keep a single comparison fast.',
        '比对结果保存在本地 data 目录，不会写入数据库': 'Comparison results are saved in the local data directory and never written to the database',
        '后台任务采集两边结构，逐表计算差异；期间可离开页面。': 'A background job collects schemas from both sides and computes differences table by table; you can leave the page meanwhile.',
        '首次比对约 20–60 秒，请勿关闭页面或重复点击。': 'The first comparison takes about 20–60 seconds. Do not close the page or click again.',
        '全库采集约 20–60 秒（视表数量），可在「任务中心」查看进度。': 'Full-schema collection takes about 20–60 seconds depending on the table count; check progress in Jobs.',
        '触发一次比对或脚本导出后，这里会每 5 秒自动刷新进度。': 'After a comparison or script export is triggered, progress refreshes here every 5 seconds.',
        '无论比对、导出还是备份，执行中的进度都会显示在这里。': 'Progress for comparisons, exports, and backups is shown here while they run.',
        '从「表结构比对」页面发起一次比对后，结果与差异统计会显示在这里。': 'After starting a comparison from Schema Compare, results and diff stats appear here.',
        '从「数据比对」页面按表比对行数据后，差异表与行数统计会显示在这里。': 'After comparing rows from Data Compare, diff tables and row counts appear here.',
        '完成，正在载入结果…': 'Done, loading results…',
        '正在查看历史比对结果 ·': 'Viewing historical comparison ·',
        '已显示全部对象（含待升级库多出的对象）': 'All objects shown (including objects extra in the target)',
        '该副本是从哪个正式旧库备份还原出来的。': 'Which production old database this copy was backed up and restored from.',
        '我已确认目标库是副本 / 非正式库，并完成备份': 'I confirm the target is a copy / non-production database, and a backup has been completed',
        '先添加旧库与新库连接，才能开始比对。': 'Add old and new database connections before comparing.',
        '点击「加载表清单」读取两边同名的表。': 'Click Load table list to load tables with the same name on both sides.',
        '左侧清单勾选要处理的表，右侧查看字段 / 索引 / 约束明细。': 'Select tables on the left; view field / index / constraint details on the right.',
        '点击任意表查看字段、索引与约束的差异明细。': 'Click any table to view field, index, and constraint differences.',
        '查看待插入 / 待更新 / 待删除的具体行数据。': 'View the exact rows to insert / update / delete.',
        // ===== 动态状态提示 (toast / confirm / progress) =====
        '正在检查…': 'Checking…',
        '正在比对表结构…': 'Comparing schemas…',
        '正在比对数据…': 'Comparing data…',
        '正在准备结构比对…': 'Preparing schema comparison…',
        '正在执行结构合并…': 'Applying schema merge…',
        '正在执行数据合并…': 'Applying data merge…',
        '正在生成脚本…': 'Generating script…',
        '正在生成结构脚本…': 'Generating schema script…',
        '正在生成数据脚本…': 'Generating data script…',
        '正在生成并保存结构脚本，请稍候…': 'Generating and saving the schema script, please wait…',
        '正在生成并保存数据脚本，请稍候…': 'Generating and saving the data script, please wait…',
        '正在备份还原副本…': 'Backing up and restoring the copy…',
        '正在准备备份还原…': 'Preparing backup / restore…',
        '正在读取审计日志…': 'Reading audit log…',
        '正在保存选择…': 'Saving selection…',
        '正在绑定所选比对结果，请稍候…': 'Binding the selected comparison results, please wait…',
        '正在保存选择并启动比对任务，请稍候；完成后会自动进入结构合并步骤。': 'Saving your selection and starting the comparison job. Please wait; the schema merge step opens automatically when it completes.',
        '备份还原执行中…': 'Backup / restore running…',
        '备份还原任务已提交，正在执行…': 'Backup / restore job submitted and running…',
        '备份还原完成，正在创建副本连接…': 'Backup / restore completed, creating the copy connection…',
        '备份还原任务提交失败': 'Backup / restore job submission failed',
        '备份还原失败': 'Backup / restore failed',
        '备份还原失败：': 'Backup / restore failed:',
        '确认开始备份还原': 'Confirm backup / restore',
        '确认执行备份还原': 'Confirm backup / restore',
        '确认执行结构同步': 'Confirm schema sync',
        '确认在待升级库执行合并': 'Confirm merge on the target database',
        '确认在待升级库执行结构合并': 'Confirm schema merge on the target database',
        '确认在待升级库执行数据合并': 'Confirm data merge on the target database',
        '确认同步删除行？': 'Sync deleted rows?',
        '仍然继续同步': 'Continue syncing anyway',
        '等待配置连接': 'Waiting for connection setup',
        '连接成功': 'Connected',
        '连接失败': 'Connection failed',
        '接口异常': 'API error',
        '任务失败：': 'Job failed:',
        '比对失败：': 'Comparison failed:',
        '读取失败：': 'Read failed:',
        '刷新失败（': 'Refresh failed (',
        '保存失败。': 'Save failed.',
        '配置已保存。': 'Configuration saved.',
        '任务已取消': 'Job canceled',
        '合并已取消': 'Merge canceled',
        '已发送取消请求。': 'Cancellation request sent.',
        '已复制到剪贴板': 'Copied to clipboard',
        '输入不一致，请重新输入': 'The input does not match. Please re-enter.',
        '请先勾选确认项': 'Please check the confirmation box first',
        '确认执行': 'Confirm and run',
        '合并引导已完成': 'Merge guide completed',
        '合并执行完成': 'Merge completed',
        '合并执行失败：': 'Merge failed:',
        '结构合并已完成': 'Schema merge completed',
        '数据合并已完成': 'Data merge completed',
        '结构脚本已保存': 'Schema script saved',
        '数据脚本已保存': 'Data script saved',
        '结构同步完成：': 'Schema sync complete:',
        '数据同步完成：': 'Data sync complete:',
        '同步任务已提交': 'Sync job submitted',
        '数据同步任务已提交': 'Data sync job submitted',
        '数据同步脚本': 'Data sync script',
        '表结构变更脚本': 'Schema change script',
        '最终合并脚本已生成': 'Final merge script generated',
        '任务列表已刷新。': 'Job list refreshed.',
        '审计文件列表已刷新。': 'Audit file list refreshed.',
        '刷新最近任务失败': 'Failed to refresh recent jobs',
        '刷新最近任务失败：': 'Failed to refresh recent jobs:',
        '刷新任务列表失败：': 'Failed to refresh the job list:',
        '已填入建议名称：': 'Suggested name filled in:',
        '展开列表查看原因': 'Expand the list to see the reason',
        '张表已经全部勾选': 'tables are all selected',
        '已按当前筛选结果勾选': 'selected according to the current filter results',
        '已取消当前列表': 'Current list cleared',
        '已删除合并记录': 'Merge record deleted',
        '已删除合并导出批次': 'Merge export batch deleted',
        '已生成合并导出批次': 'Merge export batch created',
        '结构比对完成': 'Schema comparison complete',
        '数据比对完成': 'Data comparison complete',
        '开始下载脚本': 'Downloading script',
        '准备完成，开始结构比对…': 'Ready, starting schema comparison…',
        '预检查通过': 'Precheck passed',
        '预检查未通过': 'Precheck failed',
        '预检查通过，可以开始备份还原。': 'Precheck passed. You can start the backup / restore.',
        '预检查未通过，请查看阻塞问题': 'Precheck failed. Please review the blocking issues.',
        '预检查未通过，请先处理阻塞问题': 'Precheck failed. Please resolve the blocking issues first.',
        '请选择新旧数据库连接': 'Select the old and new database connections',
        '请选择基准库连接': 'Select the baseline connection',
        '请选择基准库连接。': 'Select the baseline connection.',
        '请选择新数据库连接': 'Select the new database connection',
        '请选择源连接': 'Select a source connection',
        '请选择源连接与源数据库。': 'Select a source connection and source database.',
        '请选择可写连接': 'Select a writable connection',
        '请选择待升级库（旧库副本）。': 'Select the target database (old DB copy).',
        '请选择待升级库的连接。': 'Select the target database connection.',
        '请先选择基准库与待升级库。': 'Please select the baseline and target databases first.',
        '请先选择一种合并方式': 'Please choose a merge mode first',
        '请先勾选要合并的表。': 'Please select tables to merge first.',
        '请先勾选要忽略的对象。': 'Please select objects to ignore first.',
        '请先勾选要忽略的数据表': 'Please select data tables to ignore first',
        '请先勾选要合并的数据表。': 'Please select data tables to merge first.',
        '请先勾选要移出忽略的数据表': 'Please select data tables to remove from ignored',
        '请先勾选要合并导出的演练记录（只能选执行成功的记录）。': 'Select rehearsal records to merge and export (successful ones only).',
        '请先在左侧勾选要处理的表': 'Please select tables to process on the left first',
        '请先在左侧勾选需要同步的表': 'Please select tables to sync on the left first',
        '请先在差异表清单里勾选要忽略的表': 'Please select tables to ignore in the diff table list first',
        '请先在「已忽略」里勾选要恢复的表。': 'Select tables to restore in Ignored first.',
        '请先在「已忽略」里勾选要恢复的对象。': 'Select objects to restore in Ignored first.',
        '请先生成合并步骤。': 'Generate merge steps first.',
        '请先输入副本库名「': 'Enter the copy database name "',
        '请先输入目标库名「': 'Enter the target database name "',
        '请先完成一次备份还原': 'Complete a backup / restore first',
        '请先完成一次结构比对': 'Complete a schema comparison first',
        '请先完成一次数据比对': 'Complete a data comparison first',
        '请至少选择一个结构比对或数据比对结果。': 'Select at least one schema or data comparison result.',
        '请至少启用一种同步类型（新增 / 更新 / 删除）': 'Enable at least one sync type (insert / update / delete)',
        '请至少勾选一种同步类型（待插入 / 待更新 / 待删除）。': 'Select at least one sync type (to insert / to update / to delete).',
        '请选择副本创建位置（可写连接）。': 'Select where to create the copy (writable connection).',
        '请选择副本还原位置（目标服务器连接）': 'Select the restore destination (target server connection)',
        '请选择要备份的源数据库': 'Select the source database to back up',
        '请选择来源正式旧库连接': 'Select the source production old database connection',
        '请选择旧库副本连接': 'Select the old DB copy connection',
        '请选择基准库。': 'Select the baseline database.',
        /* ---- 补充：帮助页徽标、表头、动态渲染文案 ---- */
        '实验性': 'Experimental',
        '完整支持': 'Fully supported',
        '支持': 'Supported',
        '待升级库': 'Target database',
        '一致': 'Match',
        '新增': 'Added',
        '更新': 'Updated',
        '修改': 'Modified',
        '清空审计日志': 'Clear audit log',
        '已移出忽略': 'Removed from ignore list',
        '已移出忽略：': 'Removed from ignore list: ',
        '(无标题任务)': '(Untitled job)',
        '目标库当前定义': 'Current target definition',
        '基准定义（期望）': 'Baseline definition (expected)',
        '备份还原副本库': 'Backup / restore copy DB',
        '来源 → 目标': 'Source → Target',
        '(目标库不存在)': '(Target DB not found)',
        '一键清理可清理数据': 'Clean up all cleanable data',
        '移出忽略（恢复参与合并）': 'Remove from ignore list (include in merge again)',
        '仅保存脚本': 'Script only',
        '结构语句': 'Structural statements',
        '未选择任何表（= 全部表）': 'No tables selected (= all tables)',
        '未勾选任何表': 'No tables selected',
        '选择左侧的表': 'Select a table on the left',
        '(空)': '(empty)',
        '目标：': 'Target: ',
        '请至少选择结构合并或数据合并中的一项。': 'Select at least one of schema merge or data merge.',
        '未加载表清单：默认比对两边同名的全部表': 'Table list not loaded: compares all tables with the same name on both sides by default',
        '输入的数据库名与目标库不一致，请重新输入': 'The database name does not match the target database, please re-enter',
        '（正式旧库，由 DBA 执行；执行前请先备份）': ' (production old database, executed by the DBA; back up before running)',
        '还没有连接配置，请先到「连接管理」添加基准库与待升级库': 'No connection profiles yet. Add baseline and target databases under "Connections" first.',
        '· 自动刷新已暂停': ' · Auto-refresh paused',
        /* ---- JS API 占位符模板（供页面脚本动态拼装时调用 t 使用） ---- */
        '已选 {count} 张表': 'Selected {count} tables',
        '共 {count} 张表': '{count} tables in total',
        '共 {count} 行': '{count} rows in total',
        '共 {count} 条': '{count} records in total',
        '差异 {count} 处': '{count} differences',
        '{count} 个任务执行中': '{count} jobs running',
        '第 {page} / {pages} 页': 'Page {page} / {pages}',
        /* ---- 顶栏 / 侧栏动态属性（app.js 在运行时写入） ---- */
        '展开侧边栏': 'Expand sidebar',
        '切换语言': 'Switch language',
        'Switch language / 切换语言': 'Switch language',
        '切换到浅色主题': 'Switch to light theme',
        '切换到深色主题': 'Switch to dark theme',
        '切换到浅色主题（Switch to light）': 'Switch to light theme',
        '切换到深色主题（Switch to dark）': 'Switch to dark theme',
        '表格密度：紧凑（点击切换为舒适）': 'Table density: compact (click for comfortable)',
        '表格密度：舒适（点击切换为紧凑）': 'Table density: comfortable (click for compact)',
        '表格密度紧凑': 'Compact table density',
        '表格密度舒适': 'Comfortable table density',
        'Switch to 中文': 'Switch to Chinese',
        '切换主题': 'Toggle theme',
        '切换密度': 'Toggle density',
        '切换深色 / 浅色主题（Switch theme）': 'Toggle dark / light theme',
        '切换表格密度：舒适 / 紧凑（Toggle density）': 'Toggle table density: comfortable / compact',

        /* ---- 外壳 · 数据安全横幅（embed 模式，所有页面复用，被 <strong>/<span> 切成片段） ---- */
        '旧数据库连接已被强制包装为只读，DDL / DML 语句在发送到数据库之前即被拦截； 本工具自身的元数据只写入本地': 'Old database connections are force-wrapped as read-only; DDL / DML statements are blocked before they ever reach the database. The tool\'s own metadata is written only to the local',
        '目录，不会在任何业务库中建表。': ' directory and never creates tables in any business database.',
        /* ---- 审计与安全页 · 说明、图例、字段与空态 ---- */
        '审计日志只追加、不修改，记录每一次只读连接、写入放行、安全拦截与任务异常，是「源库从未被写入」的证据链。 日志按天存放在本地数据目录，不写入任何业务数据库。': 'Audit logs are append-only: every read-only connection, allowed write, security block and job failure is recorded, forming an evidence chain that the source database was never written. Logs are kept per day in the local data directory and are never written to any business database.',
        '如何阅读审计记录': 'How to read audit records',
        '表示被允许的操作（如只读连接、写入目标库）；': 'Allowed operations (e.g. read-only connections, writes to the target database);',
        '表示被安全策略拦截的写入或受保护库访问；': 'Writes or protected-database access blocked by the security policy;',
        '记录常规动作；': 'Routine actions;',
        '记录失败与异常。 审计目录：': 'Failures and errors. Audit directory:',
        '审计文件': 'Audit file',
        '显示条数': 'Rows to show',
        '点击任意一行可查看完整详情；审计文件为 JSONL 格式，可直接用文本编辑器打开。': 'Click any row for full details; audit files are JSONL and can be opened in any text editor.',
        '执行一次连接测试或比对操作后，审计日志会自动出现在': 'After you run a connection test or comparison, audit logs will appear in',
        /* ---- 数据清理页 · 说明、分类标签、统计与空态 ---- */
        '清理工具本地': 'The cleanup tool removes local',
        '目录下的比对结果、导出脚本、合并记录、引导会话与任务历史，释放磁盘空间。 只删除工具自己的文件，不会连接或修改任何数据库；连接配置、密码与密钥不在此页面，无法被删除。': ' comparison results, exported scripts, merge records, guide sessions and job history to free up disk space. Only the tool\'s own files are deleted; no database is connected to or modified. Connection configs, passwords and keys are not on this page and cannot be deleted.',
        '数据目录': 'Data directory',
        '审计日志': 'Audit log',
        '无': 'None',
        '删除后无法恢复：比对结果、行明细与脚本都需要重新生成。建议先确认这些数据已经不再需要（例如对应的升级已经完成、脚本已经交付 DBA）。': 'Deleted data cannot be recovered: comparison results, row details and scripts would all have to be regenerated. Confirm these files are no longer needed first (e.g. the upgrade is complete and the scripts were handed to the DBA).',
        '表结构差异快照与差异清单，删除后需要重新比对': 'Schema diff snapshots and difference lists; once deleted, the comparison must be re-run',
        '合并演练记录': 'Merge rehearsal records',
        '合并引导会话': 'Merge guide sessions',
        '任务历史': 'Job history',
        '结构快照': 'Schema snapshots',
        '项 · 占用': ' items · ',
        '· 已选': ' · selected',
        '项': ' items',
        '删除选中': 'Delete selected',
        '此类下暂无数据': 'No data in this category yet',
        '审计日志（建议保留）': 'Audit log (recommended to keep)',
        '工具对数据库的只读访问、拦截与写入审计，是「源库从未被修改」的追溯凭证': 'Read-only access, blocked writes and write audits form the traceable proof that the source database was never modified',
        '文件名': 'File name',
        '日期': 'Date',
        '共': 'Total',
        /* ---- 连接管理页 · 页面说明、安全规则、角色徽标与表单提示 ---- */
        '维护旧数据库（源库，只读）与新数据库（目标库）的连接配置。密码使用本地密钥加密后保存在': 'Manage connection profiles for the old database (source, read-only) and the new database (target). Passwords are encrypted with a local key and stored in',
        '中，页面上只显示打码密码，明文永不回显。': '; only masked passwords are shown, and plaintext is never displayed.',
        '安全规则': 'Security rules',
        '类型为「正式旧库」的连接在 JDBC 层被强制包装为只读代理，任何 DDL / DML 在发出前即被拦截； 正式旧库会强制打开只读开关且不可关闭；只有「旧库副本」连接允许在界面执行合并演练。受保护数据库（如 scc）同样拒绝一切写入。': 'Connections of type "Production old DB" are force-wrapped as read-only proxies at the JDBC layer; any DDL / DML is blocked before it is issued. Production old DB connections always have read-only enforced and cannot be turned off; only "Old DB copy" connections can run merge rehearsals in the UI. Protected databases (such as scc) likewise reject all writes.',
        '正式旧库（升级目标）': 'Production old DB (to be upgraded)',
        '正式旧库': 'Production old DB',
        '升级后新库（增量基准）': 'New DB after upgrade (incremental baseline)',
        '升级后新库': 'New DB after upgrade',
        '旧库副本（验证用）': 'Old DB copy (for validation)',
        '旧库副本': 'Old DB copy',
        '列出该连接可见的数据库（只读查询）': 'List databases visible through this connection (read-only query)',
        '至少需要一个「旧」库和一个「新」库连接才能开始比对。点击右上角的「新建连接」添加。': 'You need at least one old DB and one new DB connection to start a comparison. Click New connection in the top right to add one.',
        '用于在列表与比对页面中识别该连接。': 'Used to identify this connection in lists and comparison pages.',
        '在本次作业中的类型': 'Role in this job',
        '其他连接': 'Other connection',
        '新建连接必填；编辑时留空表示不修改。密码只会加密保存，不会回显。': 'Required for new connections; leave blank when editing to keep it unchanged. Passwords are stored encrypted and never displayed.',
        '填写后将忽略上方主机与数据库名的自动拼接，可直接指定 instanceName 等参数。': 'When filled in, the host and database name above are not auto-concatenated, so you can specify parameters such as instanceName directly.',
        '只读连接禁止一切写入；正式旧库角色由安全策略强制只读。': 'Read-only connections forbid all writes; the production old DB role is enforced read-only by the security policy.',
        '副本由「备份还原副本」产生，必须绑定它对应的正式旧库；导出正式脚本时，程序会据此自动带出正式执行目标，无需手工填写。': 'A copy is created by Backup / Restore Copy and must be bound to its production old DB; when exporting the production script, the tool uses this link to fill in the execution target automatically.',
        '一般与数据库名相同，留空也没关系。': 'Usually the same as the database name; leaving it blank is fine.',
        '用于留痕：脚本回滚或重新还原时可以直接找到该备份。': 'For traceability: scripts, rollbacks or re-restores can locate this backup directly.',
        '使用 Oracle SID 方式连接（仅 Oracle 有效）': 'Connect using Oracle SID (Oracle only)',
        /* ---- 备份 / 还原副本页 · 说明、安全提示、表单提示与状态 ---- */
        '用 SQL Server 原生备份，把': 'Use SQL Server native backup to copy',
        '任意一个库': 'any database',
        '还原成一个新命名的副本库（等同于 SSMS 的 「备份 → 还原成另一个库」）；后续升级验证都在副本上进行，源库保持原样不被触碰。': ' and restore it as a newly named copy database (equivalent to SSMS\'s "Backup → Restore as new database"); all subsequent upgrade validation runs on the copy while the source database stays untouched.',
        '本功能使用 SQL Server 原生': 'This feature uses SQL Server native',
        '读取源库， 再': 'to read the source database, then',
        '还原成新副本： COPY_ONLY 不修改源库数据、也不影响正式备份链，副本保留排序规则、文件组等库级设置。 建库、写文件、写数据全部发生在': 'to restore it as a new copy: COPY_ONLY does not modify source data or affect the production backup chain, and the copy keeps database-level settings such as collation and filegroups. Database creation, file writes and data writes all happen in',
        '上，副本库名必须通过命名校验； 受保护库（': ', and the copy database name must pass naming validation; protected databases (',
        '）永远不会被创建、删除或覆盖。': ') are never created, dropped or overwritten.',
        '备份源库 → 还原成目标服务器上的新副本库': 'Back up the source database → restore as a new copy database on the target server',
        '只读打开；可在下面选择该连接上的任意数据库。': 'Opened read-only; you can choose any database on this connection below.',
        '默认取连接配置里的库；切换源连接会重新加载列表。': 'Defaults to the database in the connection profile; switching the source connection reloads the list.',
        '副本会还原到这台服务器上；需要可写的连接（通常与源库在同一实例）。': 'The copy is restored on this server; a writable connection is required (usually the same instance as the source).',
        '建议名称': 'Suggest name',
        '由你自定义；仅允许字母、数字、下划线，且不能以数字开头、不能与受保护库同名。也可以点「建议名称」生成一个再改。': 'Custom name; only letters, digits and underscores, must not start with a digit and must not match a protected database. Click Suggest name to generate one and edit it.',
        '必须是目标服务器上可写的位置；还原完成后默认保留 .bak，便于回滚或再次还原。': 'Must be a writable location on the target server; the .bak file is kept by default after restore so you can roll back or restore again.',
        '已存在则删除并还原': 'Drop and restore if it already exists',
        '查看服务器上的数据库': 'View databases on the server',
        '预检查': 'Pre-check',
        '还原完成': 'Restore complete',
        '创建连接配置后，到「表结构比对 / 数据比对」把': 'After creating the connection profile, go to Schema Compare / Data Compare and use',
        '， 基准库选升级后的新库，即可逐项审阅差异；确认无误后到「合并向导」在副本上执行合并并导出正式脚本。': ' with the upgraded new database as the baseline to review differences item by item. When everything looks right, go to Merge Wizard, merge on the copy and export the production script.',
        '结果 / 说明': 'Result / Notes',
        /* ---- 仪表盘页 · 页面说明、统计卡提示与快捷操作 ---- */
        '旧数据库（scc）与新数据库（scc_2）的比对总览。本工具对旧库只读， 所有写入只会发生在你明确指定的新库或备份库中。': 'Overview comparing the old database (scc) with the new database (scc_2). The tool only reads the old database; all writes happen only in the new or backup database you explicitly assign.',
        '备份 / 复制库': 'Backup / Copy DB',
        '写操作一律先经安全校验': 'All writes go through security checks first',
        /* ---- 数据比对页 · 页面说明、方向提示、空态与同步选项 ---- */
        '以主键（或唯一键）逐行比对': 'Compare row by row using the primary key (or unique key)',
        '与': ' and ',
        '的数据差异，区分': ' data differences, distinguishing',
        '待插入行、待更新行、待删除行': 'rows to insert, rows to update and rows to delete',
        '。差异明细写入本地文件，界面按页查看； 可以导出为 SQL 脚本，也可以把差异同步到待升级库（演练时建议先同步到旧库副本）。': '. Diff details are written to local files and paged in the UI; you can export a SQL script or sync the differences to the target database (rehearsals should sync to the old DB copy first).',
        '数据方向：以基准库为准，把基准库的数据写入待升级库': 'Data direction: the baseline database is authoritative; its data is written to the target database',
        '通常选': 'Usually choose',
        '；数据被视为“期望值”，只读采集。': '; its data is treated as the expected value and collected read-only.',
        '；缺失或不同的行会被标记为差异。': '; missing or different rows are flagged as differences.',
        '单表最大行数': 'Max rows per table',
        '加载表清单': 'Load table list',
        '比对完成后，把「只有创建/修改时间等审计时间戳列不同、没有新增/删除行」的表自动标记为忽略；可在数据差异表「已忽略」里随时移出': 'After a comparison, automatically ignore tables where only audit timestamp columns (created/modified time) differ and no rows were added or deleted; remove them from Ignored on the data diff table at any time',
        '这类表只是审计时间戳不同、没有增删行，通常不需要合并；被忽略的表不参与脚本导出 / 同步 / 合并，可在「已忽略」标签页移出。': 'Such tables differ only in audit timestamps and have no inserted/deleted rows, so they usually need no merge; ignored tables are excluded from script export / sync / merge and can be removed on the Ignored tab.',
        '= 期望数据（通常是升级后的新库）。按主键（无主键时自动退化为全部非空唯一键） 逐行比对': '= expected data (usually the new database after upgrade). Rows are compared by primary key (falling back to all non-null unique keys when there is none)',
        '（旧库或其副本）：': ' (old database or its copy):',
        '= 基准库有该行、待升级库没有；': '= the row exists in the baseline database but not in the target database;',
        '= 主键相同但列值不同；': '= same primary key but different column values;',
        '= 待升级库多出来的行（默认不同步，需要在同步选项中显式开启）。 同步与脚本都只会写待升级库。': '= extra rows in the target database (not synced by default; enable explicitly in sync options). Sync and scripts only write to the target database.',
        '勾选当前列表里所有有差异且可参与同步的表（自动跳过无差异、无主键与已忽略的表；受搜索/筛选影响）': 'Select all tables in the current list that have differences and can be synced (tables without differences, without a primary key or ignored are skipped; affected by search/filter)',
        '仅有差异': 'Differences only',
        '无主键': 'No primary key',
        '同步只会写待升级库；删除行默认不同步，以免误删数据': 'Sync writes only to the target database; deleted rows are not synced by default to avoid accidental data loss',
        '同步待插入行': 'Sync inserted rows',
        '同步待更新行': 'Sync updated rows',
        '同步待删除行（高风险）': 'Sync deleted rows (high risk)',
        '开启后本次同步的所有表放进一个事务：任意表失败会回滚本次全部已同步数据。大库会长时间锁表、事务日志变大，建议只在演练或小数据量时使用。': 'When enabled, all tables in this sync run in a single transaction: if any table fails, all data synced in this run is rolled back. Large databases stay locked for a long time and the transaction log grows; use only in rehearsals or with small data sets.',
        /* ---- 合并引导页 · 模式说明、提示与历史卡片 ---- */
        '按步骤完成升级合并：': 'Complete the upgrade merge step by step:',
        '。 所有合并只在「旧库副本」上执行；正式旧库永远只读，最终脚本交 DBA 执行。': '. All merges run only on the old DB copy; the production old DB is always read-only and the final script is handed to the DBA to execute.',
        '不确定选哪个时，用第一种：先备份还原出一个副本，在副本上完整演练。': 'When unsure, choose the first option: back up, restore a copy, and rehearse fully on the copy.',
        '先把旧库（或任意库）备份还原成一个新副本，所有合并都在副本上演练；正式旧库永远只读。': 'Back up the old database (or any database) and restore it as a new copy; all merges are rehearsed on the copy, and the production old DB stays read-only.',
        '已经有一个可写的「旧库副本」连接时使用：直接选择它作为待升级库，再选择基准库。': 'Use this when you already have a writable "Old DB copy" connection: select it as the target database, then pick the baseline database.',
        '已选择：创建新的备份库进行合并': 'Selected: create a new backup database and merge into it',
        '请稍候，完成后会自动继续；处理期间请勿重复点击。': 'Please wait; this continues automatically when done. Do not click again while it is running.',
        '数据语句': 'Data statements',
        /* ---- 任务中心页 · 页面说明、统计提示与空态 ---- */
        '所有比对、导出、备份与复制操作都在后台线程中执行。本页每 2 秒自动刷新一次进度， 离开页面后轮询会自动停止；任务历史最多保留最近 200 条。': 'All comparison, export, backup and copy operations run on background threads. This page refreshes progress every 2 seconds; polling stops automatically when you leave the page. Job history keeps at most the latest 200 records.',
        '自动刷新': 'Auto-refresh',
        '最近保留 200 条': 'Keeps the latest 200',
        '排队中也会计入': 'Queued jobs are counted',
        '本次会话内完成': 'Completed in this session',
        '失败 / 取消': 'Failed / cancelled',
        '失败 / 用户取消': 'Failures / user cancellations',
        '在「表结构比对」「数据比对」「备份 / 复制库」页面发起操作后，任务会出现在这里。': 'Jobs appear here after you start an operation from Schema Compare, Data Compare or Backup / Copy DB.',
        '去做一次表结构比对': 'Run a schema comparison',
        '运行中的任务可在详情中取消': 'Running jobs can be cancelled from their details',
        /* ---- 使用帮助页 · 定位 / 安全模型 / 标准作业流程 / 支持矩阵 / 术语 / FAQ ---- */
        'DBMerge 是一个面向数据库升级场景的表结构与数据差异工具：只读访问旧库，把差异整理成可审阅的脚本， 再由你决定是否在新库上执行。任何写操作都不会自动发生在业务库上。': 'DBMerge is a schema and data diff tool for database upgrade scenarios: it reads the old database read-only, turns the differences into reviewable scripts, and lets you decide whether to execute them on the new database. No write ever happens automatically on a business database.',
        '比对旧库与新库：': 'Compare old and new databases:',
        '先抓取两侧的表结构快照，逐表对比表、列、索引、主键、默认值与注释，输出新增 / 删除 / 修改清单。': 'It first captures schema snapshots on both sides, then compares tables, columns, indexes, primary keys, defaults and comments table by table, producing added / removed / modified lists.',
        '生成可审阅脚本：': 'Generate reviewable scripts:',
        '结构差异会生成 DDL 脚本，数据差异会生成按主键匹配的同步语句；脚本保存在本地数据目录，执行前可逐条检查。': 'Schema differences produce DDL scripts and data differences produce sync statements matched by primary key; scripts are stored in the local data directory and can be reviewed statement by statement before execution.',
        '支持把新库备份为带时间戳的副本，写操作只发生在你明确指定的目标库，绝不使用 scc 作为写入目标。': 'It can back up the new database as a timestamped copy; writes happen only in the target database you explicitly assign, and scc is never used as a write target.',
        '全程可追溯：': 'Fully traceable:',
        '每一次只读连接、写入放行、安全拦截都写入本地审计日志（JSONL），可在「审计与安全」页面查看。': 'Every read-only connection, write approval and security block is written to the local audit log (JSONL) and can be viewed on the Audit & Security page.',
        '本工具自身不创建任何表；元数据与结果文件仅保存在本地数据目录。': 'The tool itself creates no tables; metadata and result files are stored only in the local data directory.',
        '第一重：只读连接代理（ReadOnlyConnectionProxy）': 'Layer 1: Read-only connection proxy (ReadOnlyConnectionProxy)',
        '打开旧库连接时，JDBC Connection 会被包装为只读代理，数据库层面禁止写入； 即使上层误发写语句，也只会在代理层被拒绝。「正式旧库」类型在配置上同时强制只读、不可关闭。': 'When an old database connection is opened, the JDBC Connection is wrapped in a read-only proxy, so writes are forbidden at the database level; even if upper layers send a write by mistake, it is rejected in the proxy. Connections of type "Production old DB" are also forced read-only in configuration and cannot be made writable.',
        '第二重：SQL 写检测（SqlWriteDetector）': 'Layer 2: SQL write detection (SqlWriteDetector)',
        '所有准备发送的 SQL 在发出前都会做词法检查，识别 INSERT / UPDATE / DELETE / DDL / 临时表 / 存储过程等高危语句， 对受保护数据库的任何写入直接拒绝并写入审计。': 'Every SQL statement is lexically checked before it is sent, detecting high-risk statements such as INSERT / UPDATE / DELETE / DDL / temporary tables / stored procedures; any write to a protected database is rejected immediately and written to the audit log.',
        '第三重：目标库守卫（DatabaseGuard）': 'Layer 3: Target database guard (DatabaseGuard)',
        '写操作只能通过': 'Write operations can only be sent through',
        '打开目标连接； 旧库、只读连接、受保护数据库（如': 'an opened target connection; old databases, read-only connections, protected databases (such as',
        '）以及未指定目标库的请求都会被拒绝。': ') and requests without a target database are rejected.',
        '审计记录': 'Audit records',
        'ALLOWED = 放行的操作；DENIED = 被拦截的写入或受保护库访问；INFO = 常规动作；ERROR = 失败与异常。 日志按天写入': 'ALLOWED = permitted operations; DENIED = blocked writes or protected database access; INFO = routine actions; ERROR = failures and exceptions. Logs are written daily to',
        '，只追加、不修改。': ' and are append-only, never modified.',
        '备份还原副本 → 建副本连接 → 结构比对 → 数据比对 → 合并演练 → 导出脚本 + 演练报告': 'Backup / restore copy → create copy connection → schema comparison → data comparison → merge rehearsal → export script + rehearsal report',
        '步骤': 'Step',
        '说明与注意事项': 'Description and notes',
        '在「备份还原副本」页面用 SQL Server 原生备份 + 还原，把正式旧库复制成一个新命名的副本库（等同 SSMS 的「备份 → 还原成另一个库」）；正式旧库全程只读，副本上可无限次演练。': 'On the Backup / Restore Copy page, use SQL Server native backup + restore to copy the production old database into a newly named copy database (equivalent to SSMS\'s "Backup → Restore as new database"); the production old database stays read-only throughout and the copy can be rehearsed on any number of times.',
        '副本还原成功后在完成卡片点「为副本创建连接配置」，自动生成类型为「旧库副本（验证用）」的连接并绑定来源正式旧库；导出脚本时据此自动带出「正式执行目标」，无需手工填写。': 'After the copy is restored, click Create connection profile for the copy on the completion card; a connection of type "Old DB copy (for validation)" is created automatically and bound to its source production old database. Script export then fills in the "Production execution target" automatically, with no manual entry.',
        '表结构比对 + 数据比对': 'Schema comparison + data comparison',
        '在「表结构比对」「数据比对」里以升级后的新库为基准、副本为待升级库各比一次；结构差异可导出 DDL 脚本，数据差异可分表勾选（只同步待插入 / 待更新，默认不删行）。': 'On Schema Compare and Data Compare, run one comparison each with the upgraded new database as baseline and the copy as target database; schema differences can be exported as a DDL script and data differences can be selected per table (only inserted / updated rows are synced by default, deleted rows are not).',
        '推荐用左侧菜单第一项「合并引导」：选「创建新的备份库合并 / 使用当前已有库合并 / 使用历史比对结果合并」→ 结构合并（勾选表，例如近 1 小时有变化的表）→ 数据合并（筛选表，只同步待插入 / 待更新）→ 在副本上用 WCS 等业务系统验证功能与数据完整。每一步的脚本都会自动保存，可随时退出再从历史继续。': 'We recommend the first item in the left menu, Merge Guide: choose "Merge into a new backup database / Merge with the current database / Merge from historical comparison results" → schema merge (select tables, e.g. those changed in the last hour) → data merge (filter tables, sync only inserted / updated rows) → verify functionality and data completeness on the copy with business systems such as WCS. The script for every step is saved automatically, so you can leave and resume from history at any time.',
        '演练通过后，在「合并引导」最后一步点「导出整体合并脚本」：工具会把结构合并 + 数据合并拼成一份完整脚本（两段之间带中文说明），可输入正式目标库名、并可选在脚本头生成': 'After the rehearsal passes, click Export full merge script in the last step of Merge Guide: the tool combines the schema merge and data merge into one complete script (with explanatory comments in Chinese between the two parts). You can enter the production target database name and optionally generate at the top of the script',
        'USE [库名];': 'USE [database name];',
        '；数据-only 时还可拼接一条历史结构脚本。旧「合并向导」也能导出正式脚本与演练报告（默认 Markdown，可选 HTML / Word）。': '; for data-only merges you can also prepend a historical schema script. The old Merge Wizard can also export the production script and rehearsal report (Markdown by default, optionally HTML / Word).',
        '由 DBA 在正式旧库执行脚本（执行前先 COPY_ONLY 备份），执行后再用工具复比确认差异为 0；最后在「审计与安全」页面确认没有异常记录并归档脚本与报告。': 'The DBA executes the script on the production old database (after a COPY_ONLY backup), then re-runs the comparison with the tool to confirm zero differences; finally check Audit & Security for abnormal records and archive the script and report.',
        '升级完成、脚本归档后，可在「数据清理」页面按分类删除不再需要的比对结果、导出脚本与合并记录，释放本地': 'After the upgrade is complete and scripts are archived, you can delete unneeded comparison results, exported scripts and merge records by category on the Cleanup page to free local',
        '目录空间。默认保留审计日志；连接配置、密码与密钥不在清理范围内，也无法从页面删除。': ' directory space. Audit logs are kept by default; connection profiles, passwords and keys are out of scope for cleanup and cannot be deleted from the page.',
        '工具只允许对「旧库副本」执行合并演练；正式旧库（升级目标）在工具内永远只读，正式合并只能由 DBA 用导出的脚本执行，且每次都会被审计记录。': 'The tool only allows merge rehearsals on an "Old DB copy"; the production old database (upgrade target) is always read-only inside the tool, and the production merge can only be executed by the DBA with the exported script, with every run recorded in the audit log.',
        '默认端口': 'Default port',
        '结构读取': 'Schema read',
        'DDL 生成': 'DDL generation',
        '备份 / 复制': 'Backup / copy',
        '当前环境已在 SQL Server 2022（scc / scc_2）上验证；其它数据库的差异能力取决于对应方言实现。': 'The current environment has been validated on SQL Server 2022 (scc / scc_2); diff support for other databases depends on the corresponding dialect implementation.',
        '术语': 'Term',
        '快照（Snapshot）': 'Snapshot',
        '比较两个快照的表、列、索引、主键、默认值等差异，输出新增 / 删除 / 修改清单与 DDL 脚本。': 'Compares two snapshots\' tables, columns, indexes, primary keys, defaults and more, producing added / removed / modified lists and a DDL script.',
        '配置在 protected-databases 中的库（如 scc），任何写入都会被直接拒绝。': 'Databases configured in protected-databases (such as scc) reject any write immediately.',
        '包装 JDBC 连接、在数据库驱动层阻止写入的安全组件。': 'A security component that wraps the JDBC connection and blocks writes at the database driver level.',
        '审计日志（JSONL）': 'Audit log (JSONL)',
        '按天追加的本地日志文件，每行一个 JSON 事件，记录放行 / 拦截 / 失败等安全相关动作。': 'A local append-only daily log file with one JSON event per line, recording security-related actions such as approvals / blocks / failures.',
        '后台线程执行的比对 / 导出 / 备份操作，可在任务中心查看进度与日志，运行中可取消。': 'Comparison / export / backup operations run on background threads; view progress and logs in Jobs, and cancel running jobs.',
        '为什么旧库连接不能改成可写？': 'Why can\'t an old database connection be made writable?',
        '正式旧库是唯一的升级依据，任何写入都可能破坏比对基准。类型为「正式旧库」时只读开关会被强制打开且禁用；即使绕过界面，数据库守卫也会拒绝写入。需要演练请在「备份还原副本」生成「旧库副本」连接。': 'The production old database is the sole basis for the upgrade, and any write could corrupt the comparison baseline. For connections of type "Production old DB" the read-only switch is forced on and disabled; even bypassing the UI, the database guard rejects writes. To rehearse, create an "Old DB copy" connection on the Backup / Restore Copy page.',
        '「允许删除对象」和「允许破坏性变更」有什么区别？': 'What is the difference between "Allow dropping objects" and "Allow destructive changes"?',
        '「允许删除对象」只控制': '"Allow dropping objects" only controls',
        '净删除': 'net removals',
        '：待升级库里多出来的表、列、视图、索引、约束。索引与约束的': ': tables, columns, views, indexes and constraints that exist only in the target database. Changes to the',
        '定义变更': 'definitions of indexes and constraints',
        '是「先删后建、随即重建」，净效果是修改对象，只受「允许破坏性变更」控制（默认开启）——所以检查约束（CHECK）表达式变了，默认配置下就能生成 DROP + ADD 两条语句。': ' are "drop then recreate, then rebuild", whose net effect is modifying the object, so they are governed only by "Allow destructive changes" (enabled by default) — thus a changed CHECK constraint expression produces DROP + ADD statements under the default configuration.',
        '左侧菜单打开的是标签页还是新页面？': 'Do left-menu items open tabs or new pages?',
        '是': 'Tabs',
        '：同一菜单只保留一个标签（重复点击会聚焦已有标签），可以关闭或「全部关闭」；刷新浏览器会恢复上次打开的标签，地址栏的': ': only one tab is kept per menu entry (clicking again focuses the existing tab), tabs can be closed individually or with "Close all"; refreshing the browser restores the last opened tabs, and the',
        '可复制给同事直接定位到某次比对结果。': ' in the address bar can be copied to colleagues to jump straight to a comparison result.',
        '「忽略」类操作会删除或修改数据吗？': 'Do ignore actions delete or modify data?',
        '不会。结构比对的「忽略待升级库多出部分」（默认开启）与数据比对的「忽略已选表」只是把对象标记为': 'No. "Ignore objects only in the target database" in schema comparison (enabled by default) and "Ignore selected tables" in data comparison merely mark objects as',
        '本次不参与清单 / 脚本 / 同步 / 合并': 'excluded from this run\'s list / script / sync / merge',
        '，不改任何数据库；结构页可在「已忽略」标签页恢复（恢复后仍需开启「允许删除对象」才会生成 DROP），数据页忽略状态会保存在该次比对结果里，可随时「移出忽略」；合并引导的数据合并步骤复用同一份忽略状态（支持搜索 / 忽略 / 移出忽略 / 查看差异样例）。': ', without touching any database. On the schema page they can be restored on the Ignored tab (after restoring, "Allow dropping objects" must still be enabled to generate DROP); on the data page the ignore state is saved with that comparison result and can be removed at any time; the data merge step of Merge Guide reuses the same ignore state (with search / ignore / remove from ignore / view diff samples).',
        '合并引导的结构步骤里，为什么有些表一开始就在「已忽略」里？': 'In the schema step of Merge Guide, why are some tables ignored from the start?',
        '因为它们是「待升级库多出、基准库没有」的对象（通常是旧库里已经废弃、或新版本删掉的表 / 视图）。这类对象的净操作是': 'Because they are objects that exist only in the target database and not in the baseline (usually tables / views already deprecated in the old database or removed in the new version). Their net operation is',
        '，不属于本次升级要合并的内容，所以默认放进「已忽略」并显示数量提示；需要处理时可切到「已忽略」标签页，点「查看差异」确认后「移出忽略」，再按需开启「允许删除对象」生成 DROP。': ', which is not part of this upgrade\'s merge, so they are ignored by default with a count hint. If you need to handle them, switch to the Ignored tab, click View diff to confirm, then Remove from ignore list, and enable "Allow dropping objects" as needed to generate DROP.',
        '「待升级库」和「目标库」是一个意思吗？': 'Do "target database" and "destination database" mean the same thing?',
        '是同一个对象：': 'They are the same object:',
        '。演练时它是「旧库副本」，正式执行时是「正式旧库」；旁边另一个下拉是': '. During rehearsals it is the "Old DB copy", and for production execution it is the "Production old DB"; the other dropdown next to it is the',
        '，也就是升级后的新库（期望状态，只读）。结构 / 数据比对都是「把基准库的结构与数据，合并到待升级库」。': ', i.e. the upgraded new database (expected state, read-only). Both schema / data comparison "merge the baseline\'s schema and data into the target database".',
        '同步时为什么提示「唯一键冲突」？预检是怎么判断的？': 'Why does sync report a "unique key conflict"? How does the pre-check decide?',
        '数据比对按主键匹配，所以主键相同的行会被判为更新；但表上还可能有独立的唯一索引（例如业务编码 + 区域）。 当待插入行的主键是新的、唯一键组合却与待升级库已有行重复时，INSERT 会撞唯一约束。 工具在点「同步到待升级库」前会自动做一次只读预检：读取目标库这些唯一索引的现有值，再扫描本次待插入行，列出会冲突的表、索引与样例键值。 预检有表数/行数/时间上限（结果会提示「仅覆盖部分表」），不能 100% 保证无冲突；遇到冲突可先排除该表、清理副本冲突行，或继续同步让工具按表回滚。': 'Data comparison matches rows by primary key, so rows with the same primary key are treated as updates; a table may also have separate unique indexes (for example business code + region). When an inserted row has a new primary key but its unique key combination duplicates an existing row in the target database, the INSERT hits the unique constraint. Before you click Sync to target database, the tool automatically runs a read-only pre-check: it reads the current values of those unique indexes in the target database, scans the rows to be inserted and lists the tables, indexes and sample keys that would conflict. The pre-check has table/row/time limits (results note "partial tables only") and cannot guarantee zero conflicts; when conflicts occur, exclude that table, clean up the conflicting rows in the copy, or continue syncing and let the tool roll back per table.',
        '「整库单事务（失败全部回滚）」是什么？什么时候用？': 'What is "Single transaction for the whole database (roll back all on failure)"? When should I use it?',
        '默认情况下数据同步按表提交：某张表失败只回滚该表，之前成功的表已经提交。 勾选「整库单事务」后，本次全部表都放在一个事务里，任意表失败会回滚本次已同步的全部数据，适合演练 / 小数据量场景； 大库会长时间锁表、事务日志变大，生产环境请谨慎。导出 SQL 脚本时也会在数据语句外面包一层 BEGIN TRANSACTION / COMMIT。': 'By default data sync commits per table: if one table fails, only that table is rolled back while previously successful tables stay committed. With "Single transaction for the whole database" checked, all tables in this run share one transaction, and any failure rolls back everything synced in this run; suitable for rehearsals / small data sets. Large databases stay locked for a long time and the transaction log grows, so be careful in production. Exported SQL scripts also wrap data statements in BEGIN TRANSACTION / COMMIT.',
        '「默认忽略仅创建/修改时间不同的表」是什么意思？': 'What does "Ignore tables that differ only in created/modified time by default" mean?',
        '比对完成后，如果某张表': 'After a comparison, if a table',
        '，且变化的列全部是创建时间 / 修改时间这类审计时间戳列（如': ' and all changed columns are audit timestamp columns such as created time / modified time (e.g.',
        '等），工具会自动把它标记为已忽略，避免这类「只差时间戳」的表混进待合并清单。策略默认开启、可在「比对设置」里关闭；被忽略的表在「已忽略」标签页可见，并显示「仅时间戳」徽标（悬停可看具体列名），可随时移出。': '), the tool automatically marks it as ignored so that such "timestamp-only" tables do not mix into the merge list. The policy is on by default and can be disabled in Comparison settings; ignored tables appear on the Ignored tab with an "Only timestamps" badge (hover to see the column names) and can be removed at any time.',
        '比对结果和脚本保存在哪里？': 'Where are comparison results and scripts stored?',
        '的 snapshots / diffs / datadiffs / scripts / audit 子目录中，不会写入业务数据库。': '\'s snapshots / diffs / datadiffs / scripts / audit subdirectories and are never written to a business database.',
        '连接密码安全吗？': 'Are connection passwords secure?',
        '密码使用本地密钥加密后保存，接口与页面从不返回明文；编辑连接时密码框留空表示保留原密码。请妥善保管数据目录与配置文件。': 'Passwords are encrypted with a local key before storage; APIs and pages never return plaintext. When editing a connection, leaving the password field blank keeps the existing password. Keep the data directory and configuration files safe.',
        '长任务可以取消吗？': 'Can long-running jobs be cancelled?',
        '可以。在任务中心点开运行中的任务，点击「取消任务」即可；任务会在下一个安全检查点退出，已完成的进度不会回滚。': 'Yes. Open a running job in Jobs and click Cancel job; the job exits at the next safety checkpoint and completed progress is not rolled back.',
        '审计日志会被自动清理吗？': 'Are audit logs cleaned up automatically?',
        '工具不会自动清理审计日志；如需释放空间，可在「数据清理」页面手动清空（会二次输入确认，且会写入一条清理审计）。审计日志是「源库从未被修改」的追溯凭证，建议先归档再删除。': 'The tool never cleans up audit logs automatically; to free space, clear them manually on the Cleanup page (double confirmation required, and a cleanup audit record is written). Audit logs are the evidence that the source database was never modified, so archive them before deleting.',
        '数据清理会删除数据库里的数据吗？': 'Does cleanup delete data from databases?',
        '不会。它只删除工具本地': 'No. It only deletes the tool\'s local',
        '目录里的比对结果、导出脚本、合并记录、引导会话与任务历史，完全不连接数据库；连接配置、密码与密钥不在清理范围内。': ' directory contents: comparison results, exported scripts, merge records, guide sessions and job history; it never connects to a database. Connection profiles, passwords and keys are out of scope.',
        '「一键清理可清理数据」和按分类删除有什么区别？': 'What is the difference between "Clean up all cleanable data" and deleting by category?',
        '「一键清理」会清空全部可清理分类（默认保留审计日志），适合升级完成后统一收尾；按分类删除可以只清掉占用最大的「数据比对结果」（行明细通常最大），同时保留脚本与合并记录。两种方式都会提示预计释放的空间，删除后不可恢复。': '"Clean up all" empties every cleanable category (audit logs are kept by default) and suits a final wrap-up after the upgrade; deleting by category lets you remove only the largest item, "Data comparison results" (row details are usually the biggest), while keeping scripts and merge records. Both methods show the estimated space to be freed, and deletion cannot be undone.',
        '「合并引导」三种合并方式有什么区别？': 'What is the difference between the three merge methods in Merge Guide?',
        '① 创建新的备份库进行合并：先用备份还原出一个全新副本，再在这个副本上做结构与数据合并（最安全，推荐第一次使用）；② 使用当前已有库进行合并：直接选一个已存在的「旧库副本」和基准库，跳过备份还原；③ 使用历史比对结果进行合并：复用之前做过的结构 / 数据比对，不再重新比对，可只做其中一步。三种方式最终都会把每一步的脚本保存下来，最后整体导出。': '① Merge into a new backup database: first back up and restore a brand-new copy, then run schema and data merges on this copy (safest, recommended for first use); ② Merge with the current database: pick an existing "Old DB copy" and baseline directly, skipping backup / restore; ③ Merge from historical comparison results: reuse earlier schema / data comparisons without comparing again, and optionally do only one of the steps. All three methods save the script for each step and export the whole thing at the end.',
        '合并引导最后导出的脚本是怎么拼出来的？': 'How is the final script exported by Merge Guide assembled?',
        '工具把结构合并脚本（第 1 段）与数据合并脚本（第 2 段）按执行顺序拼接，中间带中文说明与执行顺序提示；若本次只做了数据合并，可在导出时选择一条历史结构脚本拼在最前面。脚本头会写入基准库、演练目标库与「正式执行目标」；填写目标库名后还可选择生成': 'The tool concatenates the schema merge script (part 1) and the data merge script (part 2) in execution order, with explanatory comments in Chinese and execution-order hints in between; if this run only did a data merge, you can prepend a historical schema script at export time. The script header records the baseline database, rehearsal target database and "Production execution target"; after entering the target database name you can optionally generate',
        '，方便 DBA 直接连到正式库执行。': ', making it convenient for the DBA to connect to the production database and execute.',
        '左侧菜单怎么收起？收起后还能用吗？': 'How do I collapse the left menu? Can I still use it after collapsing?',
        '侧边栏底部有「收起侧边栏」按钮，收起后只保留图标（悬停可看名称），主内容区会变宽；再次点击即可展开，状态会记住，刷新后保持。展开/收起不影响正在运行的任务与标签页。': 'There is a "Collapse sidebar" button at the bottom of the sidebar; when collapsed only icons remain (hover to see names) and the main content area widens. Click again to expand; the state is remembered across refreshes. Expanding / collapsing does not affect running jobs or tabs.',
        '版本、数据目录等信息显示在每个页面右上角；遇到页面报错请把任务中心的任务日志与审计记录一并保留。': 'Version, data directory and similar information appear at the top-right of every page; if a page errors, keep the job logs from Jobs and the audit records together.',
        /* ---- 合并向导页 · 页面说明、比对来源提示、告警与历史卡片 ---- */
        '把「基准库（升级后的新库）」的结构与数据差异，作为有序步骤合并到「待升级库」（通常是旧库的副本）。 先在副本上完整演练：合并成功 → 用 WCS 等业务系统验证功能完整 → 验证通过后再导出带操作步骤的正式脚本，交由 DBA 在正式旧库执行。': 'Merge the schema and data differences of the baseline (the upgraded new database) into the target database (usually a copy of the old database) as ordered steps. First rehearse fully on the copy: merge succeeds → verify functionality with business systems such as WCS → after validation, export the production script with operation steps for the DBA to execute on the production old database.',
        '会写入待升级库': 'Writes to the target database',
        '在「表结构比对」里以': 'The result of a schema comparison using',
        '比对的结果。': ' as the comparison result.',
        '在「数据比对」里用同样的两个库比对的结果；只同步待插入 / 待更新行，删除行默认不同步。': 'The result of a data comparison using the same two databases; only inserted / updated rows are synced, deleted rows are not by default.',
        '只能选择「旧库副本」类型的连接（备份还原产生）；正式旧库（升级目标） 不允许直接合并，只能导出脚本交 DBA 执行。': 'Only connections of type "Old DB copy" (created by backup / restore) can be selected; the production old database (upgrade target) cannot be merged into directly — export the script for the DBA instead.',
        '同一个连接里想合并到别的库时填写；默认取连接配置的数据库。': 'Fill in when merging into another database on the same connection; defaults to the database in the connection profile.',
        '开启后数据合并的所有表放进一个事务：任意表失败会回滚本次全部已合并数据。大库会长时间锁表，建议只在演练时使用。': 'When enabled, all tables in the data merge share one transaction: any failure rolls back all data merged in this run. Large databases stay locked for a long time; use only in rehearsals.',
        '结构合并会整体回滚；数据合并按表独立提交（或勾选「整库单事务」后整体提交）；默认只同步待插入 / 待更新行。': 'A schema merge rolls back as a whole; a data merge commits per table (or as a whole with "Single transaction for the whole database"); only inserted / updated rows are synced by default.',
        '先在副本上执行，验证通过后再导出正式脚本': 'Execute on the copy first, then export the production script after validation',
        '在「待升级库」上执行 = 工具会按顺序执行比对产生的 SQL。执行成功后用 WCS 等业务系统验证功能完整；': 'Execute on the target database = the tool runs the SQL produced by the comparison in order. After it succeeds, verify functionality with business systems such as WCS;',
        '，在下方「合并结果」里点「导出正式合并脚本」或「下载演练报告」，交由 DBA 在正式旧库按同样步骤执行。 若升级分多次演练（例如先结构、后数据），可以在下方「历史合并记录」里勾选多次成功的演练，一次性合并导出成一份带中文段落说明的完整脚本。': ', then click Export production merge script or Download rehearsal report under Merge results and hand it to the DBA to execute on the production old database following the same steps. If the upgrade is rehearsed in several runs (e.g. schema first, data later), select multiple successful rehearsals under Merge history and export them together as one complete script with explanatory comments in Chinese.',
        '在待升级库执行合并': 'Execute merge on target database',
        '回到结构比对复核': 'Back to schema comparison',
        '回到数据比对复核': 'Back to data comparison',
        '记录保存在本地 data/merge-runs，不写入任何数据库；勾选多次演练可合并导出成一份完整脚本': 'Records are stored locally in data/merge-runs and never written to any database; select multiple rehearsals to export them as one complete script',
        '还没有合并记录': 'No merge records yet',
        '选择比对结果并生成合并步骤后，这里会记录每一次演练。': 'After you select a comparison result and generate merge steps, every rehearsal is recorded here.',
        '把多次成功的演练串成一份脚本后，这里会留下可追溯的批次记录（保存在本地 data/merge-batches），可随时再次下载': 'After combining multiple successful rehearsals into one script, a traceable batch record is kept here (in local data/merge-batches) and can be downloaded again at any time',
        '还没有合并导出批次': 'No merge export batches yet',
        '在上方历史记录里勾选多次成功的演练，点「合并导出脚本」后会在这里留下批次记录，可再次下载。': 'Select multiple successful rehearsals in the history above and click Merge and export scripts; a batch record appears here and can be downloaded again.',
        /* ---- 表结构比对页 · 页面说明、期望态说明、三步徽标、防护告警、图例与开关 ---- */
        '以': 'Using',
        '（通常是升级后的新库）为期望状态，逐表比对待升级库（通常是旧库或其副本）的 字段、索引、约束与视图定义差异。确认差异后，可以': ' (usually the upgraded new database) as the expected state, compare field, index, constraint and view definition differences in the target database (usually the old database or its copy) table by table. After confirming the differences, you can',
        '由 DBA 审核执行， 也可以在界面上': 'have the DBA review and execute them, or run them in the UI',
        '把差异同步到待升级库': 'sync the differences to the target database',
        '（演练时建议先同步到副本）。': ' (in rehearsals, sync to the copy first).',
        '结构比对只读取数据库元数据，不写入任何业务库': 'Schema comparison only reads database metadata and writes to no business database',
        '（包含新增的表/列）；只读采集，永不被写。': '(including added tables / columns); collected read-only and never written.',
        '；界面执行只会写这个库（正式旧库请用脚本交给 DBA）。': '; UI execution writes only to this database (for the production old database, hand the script to the DBA).',
        '选择基准库与待升级库': 'Select baseline and target databases',
        '审核差异': 'Review differences',
        '导出或执行': 'Export or execute',
        '导出脚本交 DBA 执行；或经二次确认后把差异同步到待升级库（建议先同步副本演练）。': 'Export the script for the DBA to execute, or sync the differences to the target database after double confirmation (we recommend syncing to the copy for rehearsals first).',
        '连接层：基准库（以及任何「旧库」角色）JDBC 连接被包装为只读代理，写语句在发出前被拒绝； 语句层：SQL 静态分析仅放行 SELECT / WITH 等只读语句； 操作层：目标库若属于受保护库，任何同步都会被强制拦截。': 'Connection layer: JDBC connections to the baseline (and any "old DB" role) are wrapped in a read-only proxy and write statements are rejected before they are sent; statement layer: static SQL analysis only allows read-only statements such as SELECT / WITH; operation layer: if the target database is a protected database, any sync is forcibly blocked.',
        '= 期望状态（通常是升级后的新库）。脚本与界面同步会把': '= expected state (usually the upgraded new database). Script and UI sync turn',
        '（旧库或其副本） 改造成基准库的结构：': ' (the old database or its copy) into the baseline\'s schema:',
        '→ 生成建表/补列/补索引/补约束；': '→ generate CREATE TABLE / add column / add index / add constraint;',
        '→ 仅在允许删除时生成 DROP；': '→ generate DROP only when dropping is allowed;',
        '→ 生成 ALTER。基准库本身永远只读，不会被写入。': '→ generate ALTER. The baseline itself is always read-only and is never written.',
        '仅选变更表': 'Changed tables only',
        '仅差异': 'Differences only',
        '请在上方选择新旧连接后开始比对。': 'Select the old and new connections above to start the comparison.',
        '默认开启：待升级库多出来的对象（视图/表等）不进入差异清单与脚本；可切换到「已忽略」标签页逐个恢复': 'Enabled by default: objects that exist only in the target database (views / tables etc.) are excluded from the diff list and script; switch to the Ignored tab to restore them one by one',
        '忽略待升级库多出部分': 'Ignore objects only in the target database',
        '允许删除待升级库里多出来的对象（表/列/视图等净删除）；索引与约束的定义变更属于「先删后建」，只受右侧「允许破坏性变更」控制': 'Allow dropping objects that exist only in the target database (net removals of tables / columns / views etc.); changes to index and constraint definitions are "drop then recreate" and are controlled only by "Allow destructive changes" on the right',
        /* ---- 覆盖率收敛补充（11 页渲染 DOM 复扫后的最后遗漏） ---- */
        '留空 = 实例默认备份目录\\dbmerge_<源库名>_<时间戳>.bak': 'Leave blank = instance default backup directory \\dbmerge_<source DB>_<timestamp>.bak',
        '记录保存在本地 data/guides，不写入任何数据库；可继续未完成的引导，或重新下载已导出的脚本。': 'Records are saved locally in data/guides and never written to any database; you can continue an unfinished guide or re-download an exported script.',
        /* ---- 帮助页新增 FAQ：主题 / 密度 / 语言 / 图标 ---- */
        '怎么切换暗色主题、紧凑模式或语言？': 'How do I switch dark theme, compact density, or language?',
        '顶栏右侧有三枚开关：': 'There are three toggles at the right of the top bar: ',
        '切换浅色与暗色主题，': ' switches between light and dark theme, ',
        '切换舒适与紧凑密度（行高、内边距整体收紧，适合审阅大表），': ' switches between comfortable and compact density (row height and padding tighten overall, handy for reviewing large tables), and ',
        '切换中文与英文。选择会保存在浏览器本地（localStorage），刷新、关闭浏览器后仍保留；已打开的标签页也会立即同步，无需刷新页面。数据值（连接名、库名、表名、行内容）不做翻译。': ' switches between Chinese and English. Choices are saved in the browser (localStorage) and survive refresh and restart; open tabs sync immediately with no page reload. Data values (connection names, database names, table names, row contents) are not translated.',
        '月亮/太阳': 'moon / sun',
        '滑杆': 'slider',
        '中 / EN': 'Chinese / English',
        '数据值': 'data values',
        '切到 English 后还有个别中文，是漏翻吗？': 'I still see a few Chinese words in English mode. Are they missing translations?',
        '界面文案已全量中英对照（含侧栏、顶栏、表头、按钮、空态、错误提示与浏览器标题）。仍显示中文的通常是': 'All UI copy is translated between Chinese and English (including the sidebar, top bar, table headers, buttons, empty states, error hints and the browser title). Text that remains in Chinese is usually ',
        '（连接名称、库名、表名、字段名、行内容、后端异常原文、审计详情）——这些刻意保持原样，便于排查与对照；如果是本版本之后新增的界面文案，补一条字典即可（见': ' (connection names, database names, table names, column names, row contents, raw backend error messages, audit details) — these are intentionally kept as-is for troubleshooting and cross-checking; if it is UI copy added after this version, add one dictionary entry (see ',
        '）。其它语言可按同一机制后续扩展。': '). Other languages can be added later with the same mechanism.',
        '图标为什么不用 CDN？离线能用吗？': 'Why are icons not loaded from a CDN? Do they work offline?',
        '界面图标使用内置的 16px 线性 SVG 图标 sprite（自绘）并随 jar 一起打包，不依赖外网 CDN；少量未覆盖的图标回退到同样随包提供的 Bootstrap Icons。因此断网、内网环境打开界面样式与图标都完整。': 'UI icons use a built-in 16px line-style SVG sprite (drawn in-house) packaged with the jar and do not rely on any external CDN; a few unmapped icons fall back to the also-bundled Bootstrap Icons. So styles and icons render fully even offline or on an intranet.',
        /* ---- 合并引导：紧凑表头 / 分页 / 步骤帮助（本轮新增） ---- */
        '本步骤帮助': 'Step help',
        '合并引导 · 使用帮助': 'Merge Guide · Help',
        '角色与方向': 'Roles and direction',
        '「已忽略」是什么': 'What does "ignored" mean?',
        '筛选、分页与批量操作': 'Filter, paging and bulk actions',
        '执行 vs 仅保存脚本': 'Execute vs save-script-only',
        '正式交付': 'Formal handover',
        '按步骤在「旧库副本」上演练结构/数据合并，验证通过后导出正式脚本交 DBA 执行。': 'Rehearse schema and data merging on the old-DB copy step by step, then export the formal script for the DBA after validation.',
        '基准库（升级后的新库）：期望状态的来源，只读采集，用来定义「应该改成什么样」。': 'Baseline (new DB after upgrade): source of the expected state, read-only, defines what the target should look like.',
        '待升级库（旧库或副本）：本次要写入的目标库；演练时选副本，正式执行时才指向正式旧库。': 'Target DB (old DB or its copy): the database to write into; pick a copy for rehearsal and the production old DB only for the final run.',
        '差异方向：待升级库缺失 → 需创建；待升级库多出 → 需删除；定义不同 → 生成 ALTER。': 'Difference direction: missing in target → create; extra in target → drop; definition differs → ALTER.',
        '默认忽略「待升级库多出」的对象（净操作是删除，通常不属于本次升级要合并的内容）。可在「已忽略」页签里移出恢复；移出后若要真正 DROP，还需开启「允许删除对象」。': 'Objects that exist only in the target are ignored by default (their net effect is a drop, usually not part of this upgrade). Move them back from the Ignored tab to restore; to actually DROP them you must also enable "Allow dropping objects".',
        '搜索只过滤当前页签；「全选 / 全不选」作用于当前搜索结果；右下角可选每页条数或「全部」。勾选后点「忽略已选 / 移出忽略」批量处理。': 'Search filters the current tab only; Select all / Deselect all apply to the filtered result; the bottom-right control chooses page size or "All". Tick rows then use Ignore selected / Move out of ignored for bulk actions.',
        '「仅生成并保存脚本」只生成、不执行，停留在本步骤；「在执行合并」＝ 先保存脚本，再在待升级库整体事务执行，任一条失败会全部回滚。': 'Save script only generates the script without executing and stays on this step; Execute merge saves the script first, then runs it in a single transaction on the target DB — any failure rolls everything back.',
        '演练验证通过后，在「导出脚本」步骤生成带操作步骤的正式脚本，交 DBA 在正式旧库执行。': 'After the rehearsal is validated, generate the formal script with operation steps on the Export script step and hand it to the DBA to run on the production old DB.',
        '完整说明见侧栏「使用说明」页。': 'See the Help page in the sidebar for the full documentation.',
        '忽略已选': 'Ignore selected',
        '每页': 'Rows',
        /* ---- 合并引导：步骤标签 / KPI / 执行按钮 / 帮助弹窗分片 ---- */
        '合并引导 · 创建新的备份库进行合并': 'Merge Guide · Merge via a new backup copy',
        '合并引导 · 使用当前已有库进行合并': 'Merge Guide · Merge with an existing database',
        '合并引导 · 使用历史比对结果进行合并': 'Merge Guide · Merge from historical comparison results',
        '选择历史结果': 'Select historical results',
        '选择要合并的表': 'Tables to merge',
        '上次脚本': 'Last script',
        '允许删除对象（待升级库多出的对象会生成 DROP）': 'Allow dropping objects (extra objects in the target DB produce DROP)',
        '允许破坏性变更（索引/约束先删后建）': 'Allow breaking changes (indexes/constraints are dropped then recreated)',
        '仅生成并保存脚本': 'Generate and save script only',
        '在待升级库执行结构合并': 'Execute schema merge on the target DB',
        '在待升级库执行数据合并': 'Execute data merge on the target DB',
        '执行 = 先保存脚本，再在副本上整体事务执行（失败全部回滚）。': 'Execute = save the script first, then run it in a single transaction on the copy (any failure rolls everything back).',
        '执行 = 先保存脚本，再在待升级库整体事务执行（失败全部回滚）。': 'Execute = save the script first, then run it in a single transaction on the target DB (any failure rolls everything back).',
        '下一步：数据合并': 'Next: data merge',
        '下一步：导出脚本': 'Next: export script',
        '也可以先只保存结构脚本，稍后再执行。': 'You can also save the schema script only and execute it later.',
        '也可以先只保存数据脚本，稍后再执行。': 'You can also save the data script only and execute it later.',
        '默认忽略「待升级库多出」的对象，可在此查看并移出': 'Objects that exist only in the target DB are ignored by default; review and move them back here',
        '每页显示数量': 'Rows per page',
        '（升级后的新库）：期望状态的来源，只读采集，用来定义「应该改成什么样」。': ' (new DB after upgrade): source of the expected state, read-only, defines what the target should look like.',
        '（旧库或副本）：本次要写入的目标；演练时选副本，正式执行时才指向正式旧库。': ' (old DB or copy): the write target; pick a copy for rehearsal and the production old DB only for the final run.',
        '差异方向': 'Difference direction',
        '：待升级库缺失 → 需创建；待升级库多出 → 需删除；定义不同 → 生成 ALTER。': ': missing in the target → create; extra in the target → drop; definition differs → ALTER.',
        '「仅生成并保存脚本」只生成、不执行，停留在本步骤；「在执行合并」= 先保存脚本，再在待升级库整体事务执行，任一条失败会全部回滚。': '"Generate and save script only" builds the script without executing and stays on this step; "Execute merge" saves the script first, then runs it in a single transaction on the target DB — any failure rolls everything back.',
        '表名': 'Table',
        '表': 'Table',
        '开始数据比对': 'Start data comparison',
        '跳过数据合并（只导出结构）': 'Skip data merge (export schema only)',
        '跳过数据合并': 'Skip data merge',
        /* ---- 审计/清理/耗时等既有页面残留 ---- */
        '查看': 'View',
        '名称 / 说明': 'Name / Description',
        '还原目标服务器（master 维护连接，当前库=scc_2）': 'Restore target server (master maintenance connection, current DB=scc_2)',
        '还原目标服务器（master 维护连接，当前库=scc）': 'Restore target server (master maintenance connection, current DB=scc)',
        '备份源服务器（BACKUP DATABASE ... WITH COPY_ONLY，只读语义）': 'Backup source server (BACKUP DATABASE ... WITH COPY_ONLY, read-only semantics)',
        '连接配置已从本地元数据中删除，业务数据库未发生任何变化': 'Connection profile removed from local metadata; no business database was changed',
        '仅删除 · 不同步': 'deletes only · not synced',
        '未开启删除同步 · 仅显示': 'delete sync off · display only',
        '仅显示': 'display only',
        '不同步': 'not synced',
        '（仅展示 · 未开启同步）': ' (display only · sync off)',
        '仅删除未开启同步': 'deletes-only (sync off)',
        '待删除行（仅展示 · 未开启同步）': 'Rows to delete (display only · sync off)',
        '以下表的待插入行，其唯一键值在待升级库中已存在（数据比对按主键匹配，无法在比对阶段发现）：': 'Rows to insert in these tables hit existing unique-key values in the target database (the diff matches by primary key, so this cannot be detected during comparison):',
        '继续执行会在运行期报唯一键错误并回滚；建议先排除这些表，或清理副本库中的冲突行。仍然继续吗？': 'Continuing fails at runtime with a unique-key error and rolls back. Exclude these tables or clean the conflicting rows in the copy first. Continue anyway?',
        '仍然继续执行': 'Continue anyway',
        /* ---- issue #12 结果视图 / 冲突裁决补全 ---- */
        '定义不同 · 破坏性': 'Definition differs · destructive',
        '目标库缺失 · 破坏性': 'Missing in target · destructive',
        '约束表达式：': 'Constraint expression:',
        '仅时间戳': 'timestamps only',
        '去合并引导处理': 'Open merge guide',
        '唯一键冲突：': 'Unique-key conflicts: ',
        '每页条数': 'Rows per page',
        '点击查看该行完整字段（回车键亦可）': 'Click to see the full row (Enter also works)',
        '已裁决': 'Decided',
        '撤销整组': 'Undo group',
        '整组·更新': 'Whole group · update',
        '整组·重映射': 'Whole group · remap',
        '逐行裁决': 'Decide per row',
        '整组 · 主键重映射': 'Whole group · remap PK',
        '全部冲突已裁决；脚本会把对应 INSERT 改写为更新或重映射。': 'All conflicts decided; the script rewrites those INSERTs into updates or remaps.',
        '冲突行': 'Conflicting rows',
        '样例键值': 'Sample key values',
        '行数': 'Rows',
        '待删除行': 'Rows to delete',
        '待插入行': 'Rows to insert',
        '待更新行': 'Rows to update',
        '准备数据库': 'Prepare database',
        '唯一键冲突裁决': 'Unique-key conflict decisions',
        '选择要合并的数据表': 'Tables to merge (data)',
        '整库单事务': 'Single transaction for whole DB',
        '有差异': 'has differences',
        '当前未开启「待删除行」同步，该表只显示删除差异，不会同步任何内容': 'Delete sync is off; this table only shows delete differences and nothing will be synced',
        '仅生成并保存数据脚本，不执行；可先只保存，稍后再执行。': 'Only generate and save the data script without executing; you can save now and execute later.',
        '先保存脚本，再在副本上执行；默认整库单事务，任一表失败会回滚本次全部数据。': 'Save the script first, then run it on the copy; whole-DB single transaction by default, any failure rolls back everything.',
        '回退到「结构合并」': 'Back to schema merge',
        '忽略状态保存在该次数据比对结果里，可在此查看并移出': 'Ignored state is stored in this comparison result; review and restore it here',
        '高风险：会删除待升级库中多出的行': 'High risk: deletes rows that only exist in the target DB',
        '默认开启：任一张表失败会回滚本次全部数据': 'On by default: any failing table rolls back all data in this run',
        /* ---- issue #12 补充：帮助页 FAQ / 审计动态 / 合并页历史 ---- */
        'tables=全部': 'tables=all',
        '检测到唯一键冲突后怎么处理？': 'What should I do with detected unique-key conflicts?',
        '裁决后提示「除主键/唯一键外没有可更新列」？': 'Why does it say "no updatable columns besides the primary/unique keys" after a decision?',
        '或': 'or',
        '整组': 'whole group',
        '逐行': 'per row',
        '每次数据比对后工具会自动做一次只读检测（也可手动「重新检测」），把每条唯一索引的冲突行数、样例键值与全部冲突键值写进该次比对结果。 到「合并引导 → 数据合并」的「唯一键冲突裁决」面板：可以': 'After each data comparison the tool runs a read-only detection automatically (you can also click "Re-detect"), recording per unique index the conflicting row count, sample key values and all conflicting keys into that comparison result. Then open "Merge Guide → Data merge" → "Unique-key conflict decisions": you can',
        '裁决为「按唯一键更新」（保留目标库已有行的主键，只更新其余列）或「主键重映射」（删除目标旧行、按基准主键重新插入，仅无子表外键的表开放）。 未裁决的冲突会阻止执行合并；裁决状态保存在引导里，重新比对后自动套用，并且同时作用于「导出 SQL 脚本」和界面执行。': 'decide "update by unique key" (keep the target row\'s primary key and only update other columns) or "remap primary key" (delete the old target row and re-insert with the baseline primary key; only offered for tables without child foreign keys). Undecided conflicts block execution; decisions are stored in the guide, applied automatically after a re-comparison, and affect both "Export SQL script" and in-app execution.',
        '该开关默认开启：本次全部表放在一个事务里，任意表失败会回滚本次已同步的全部数据，适合演练 / 小数据量场景；大库会长时间锁表、事务日志变大，生产环境可手动关闭。 关闭后数据同步按表提交：某张表失败只回滚该表，之前成功的表已经提交。导出 SQL 脚本时也会在数据语句外面包一层 BEGIN TRANSACTION / COMMIT。': 'This switch is on by default: all tables of this run share one transaction, and any failure rolls back everything synced in this run — good for rehearsals / small data volumes. Large databases hold locks longer and grow the transaction log, so turn it off in production. When off, data is committed per table: a failing table only rolls back itself, previously successful tables stay committed. Exported SQL scripts also wrap the data statements in BEGIN TRANSACTION / COMMIT.',
        '说明这张表是纯键映射表（只有主键和唯一键列），「按唯一键更新」没有可写的列，工具按 warning 跳过该行——等效于消费掉这条 INSERT、目标行保持原样，属于预期行为。': 'This table is a pure key-mapping table (only primary/unique key columns), so "update by unique key" has no columns to write and the tool skips the row with a warning — effectively consuming the INSERT and leaving the target row untouched, which is expected.',
        '结构合并会整体回滚；数据合并默认整库单事务（可关闭，改为按表提交）；默认只同步待插入 / 待更新行。': 'Schema merge rolls back as a whole; data merge uses a single whole-DB transaction by default (can be turned off to commit per table); only rows to insert / update are synced by default.',
        '主键值': 'Primary key value',
        '主键列': 'Primary key columns',
        '行类型': 'Row type',
        '主键重映射': 'Remap primary key',
        '按唯一键更新': 'Update by unique key',
        '未裁决': 'Undecided',
        '唯一键值': 'Unique key values',
    };
    /* @DICT-END */

    var TRANSLATIONS = { en: ZH_EN }; // 扩展其它语言：{ en: ZH_EN, ja: ZH_JA }
    var LANGS = ['zh'];
    var code;
    for (code in TRANSLATIONS) {
        if (hasOwn(TRANSLATIONS, code)) {
            LANGS.push(code);
            if (!HTML_LANG[code]) {
                HTML_LANG[code] = code;
            }
        }
    }

    /* =======================================================================
     * 动态文本回退规则（精确匹配失败后才使用）
     *   只覆盖「数字 + 单位 / 时间 / 后端角色标签」这类无法穷举的拼接文本；
     *   规则按数组顺序依次 replace，任一规则命中即返回翻译结果。
     *   译文与字典译文一样会记录原文，切回中文时精确还原。
     *   扩展时直接追加 { re: /.../, to: '...' } 即可（to 可为函数）。
     * ===================================================================== */
    var DYNAMIC_RULES = [
        /* 审计页统计行：文件：audit-20261104.jsonl · 总行数 15 · 匹配 15 · 显示最新 15 条 */
        { re: /^文件：audit-(\d{8})\.jsonl · 总行数 (\d+) · 匹配 (\d+) · 显示最新 (\d+) 条$/, to: 'File: audit-$1.jsonl · total $2 · matched $3 · latest $4 shown' },
        /* 任务中心 / 审计页更新时间行 */
        { re: /^更新于 (.+) · 共 (\d[\d,]*) 个任务 · 每 (\d+) 秒自动刷新$/, to: 'Updated $1 · $2 jobs · auto-refresh every $3s' },
        { re: /^更新于 (.+) · 共 (\d[\d,]*) 条任务 · 每 (\d+) 秒自动刷新$/, to: 'Updated $1 · $2 jobs · auto-refresh every $3s' },
        { re: /^更新于 (.+)$/, to: 'Updated $1' },
        /* 分页 / 计数 */
        { re: /^显示 (\d[\d,]*) \/ (\d[\d,]*) 条$/, to: 'Showing $1 / $2' },
        { re: /^已选 (\d[\d,]*) 张$/, to: '$1 selected' },
        { re: /^(\d[\d,]*) 份历史快照$/, to: '$1 historical snapshots' },
        { re: /^共 (\d[\d,]*) 个任务记录$/, to: '$1 job records' },
        /* 审计动作描述 */
        { re: /^方式=(.+) 阶段=(.+)$/, to: 'Method=$1 Stage=$2' },
        { re: /^方式=(.+)$/, to: 'Method=$1' },
        { re: /^删除 (\d[\d,]*) 项，释放 (\d[\d,]*) 字节$/, to: 'Deleted $1 items, freed $2 bytes' },
        { re: /^审计日志 (\d{4}-\d{2}-\d{2})$/, to: 'Audit log $1' },
        { re: /^job=(\S+) 表=(.+)$/, to: 'job=$1 tables=$2' },
        /* 连接角色标注（后端 displayName / app.js profileLabel 拼接） */
        { re: /^\[正式旧库\] /, to: '[Production old DB] ' },
        { re: /^\[升级后新库\] /, to: '[New DB after upgrade] ' },
        { re: /^\[旧库副本\] /, to: '[Old DB copy] ' },
        { re: /^\[旧\] /, to: '[Old] ' },
        { re: /^\[新\] /, to: '[New] ' },
        { re: /^\[副本\] /, to: '[Copy] ' },
        { re: /^(OLD|NEW|REPLICA|OTHER)\//, to: function (match, code) { return code.charAt(0) + code.slice(1).toLowerCase() + '/'; } },
        { re: /（旧库 · 待升级）/g, to: ' (old DB · to upgrade)' },
        { re: /（新库 · 基准\/升级后）/g, to: ' (new DB · baseline/upgraded)' },
        { re: /（旧库副本）/g, to: ' (old DB copy)' },
        { re: /^(.+)（受保护：只能作为备份来源）$/, to: '$1 (protected: backup source only)' },
        { re: /^· 副本创建于 (.+)$/, to: '· copy created at $1' },
        { re: /^(.+) · 可写$/, to: '$1 · Writable' },
        { re: /^(.+) · 只读$/, to: '$1 · Read-only' }
        , /* 合并引导：分页 / 选中统计 / 上次脚本 */
        { re: /^已选 (\d[\d,]*) 张 \/ 共 (\d[\d,]*) 张（已忽略 (\d[\d,]*) 张）$/, to: '$1 selected / $2 total ($3 ignored)' },
        { re: /^已选 (\d[\d,]*) 张 \/ 共 (\d[\d,]*) 张$/, to: '$1 selected / $2 total' },
    { re: /^已选 (\d[\d,]*) 张（已忽略队列共 (\d[\d,]*) 张）$/, to: '$1 selected (ignored queue: $2)' },
        { re: /^已选 (\d[\d,]*) 张 \/ 可同步 (\d[\d,]*) 张（已忽略 (\d[\d,]*) 张 · 删除同步未开启 (\d[\d,]*) 张）$/, to: '$1 selected / $2 synchronizable ($3 ignored · $4 delete sync off)' },
        { re: /^已选 (\d[\d,]*) 张 \/ 可同步 (\d[\d,]*) 张（已忽略 (\d[\d,]*) 张）$/, to: '$1 selected / $2 synchronizable ($3 ignored)' },
        { re: /^每页 (\d+)$/, to: 'Rows: $1' },
        { re: /^上次脚本 (\d[\d,]*) 条$/, to: 'Last script: $1 statements' }
        , { re: /^(\d[\d,]*) 处$/, to: '$1' }
        , { re: /^(\d[\d,]*) 条$/, to: '$1' }
        , { re: /^(\d+) 毫秒$/, to: '$1 ms' }
        , { re: /^(\d+(?:\.\d+)?) 秒$/, to: '$1 s' }
        , { re: /^比对对象 (\d[\d,]*) · 差异 (\d[\d,]*) 处$/, to: 'Objects $1 · $2 differences' }
        , { re: /· 差异 (\d[\d,]*) 处$/, to: '· $1 differences' }
        , { re: /^profile=(\S+) 名称=(.+) 来源正式旧库=(.+)$/, to: 'profile=$1 name=$2 source old DB=$3' }
        , { re: /^还原目标服务器（master 维护连接，当前库=(.+)）$/, to: 'Restore target server (master maintenance connection, current DB=$1)' }
        , { re: /^备份源服务器（BACKUP DATABASE \.\.\. WITH COPY_ONLY，只读语义）$/, to: 'Backup source server (BACKUP DATABASE ... WITH COPY_ONLY, read-only semantics)' }
        , { re: /^job=(\S+) 源=(\S+) 目标=(\S+)$/, to: 'job=$1 source=$2 target=$3' }
        , { re: /^源=(\S+) 目标服务器=(\S+) 表=(\d+)$/, to: 'source=$1 target server=$2 tables=$3' }
        , { re: /^连接成功，耗时 (\d+) ms，数据库=(.+)$/, to: 'Connected in $1 ms, database=$2' }
        , { re: /^以「(.+)」为基准（期望数据），比对「(.+)」的数据差异。默认只同步待插入 \/ 待更新行；仅创建\/修改时间不同的表会自动忽略。$/, to: 'Baseline "$1" (expected data) vs "$2". Only insert/update rows are synced by default; tables whose only change is create/modify timestamps are ignored automatically.' }
        , { re: /^约 ([\d,]+) 行$/, to: '~ $1 rows' }
        , { re: /^样例 (.+)$/, to: 'Sample $1' }
        , { re: /^索引 (.+)$/, to: 'Index $1' }
        , { re: /^…共 ([\d,]+) 处冲突$/, to: '… $1 conflicts in total' }
        , { re: /^预检只覆盖了部分表（(\d+)\/(\d+) 张），仍可能有其它冲突。$/, to: 'Precheck covered only part of the tables ($1/$2); other conflicts may remain.' }
        , { re: /^唯一键预检未完成：(.+?)；继续执行仍可能遇到唯一键冲突。$/, to: 'Unique-key precheck failed: $1; continuing may still hit unique-key conflicts.' }
        /* ---- issue #12 结果视图 / 冲突裁决动态规则 ---- */
        , { re: /^(\d[\d,]*) 组 · ([\d,]*) 行$/, to: '$1 groups · $2 rows' }
        , { re: /^\+(\d[\d,]*) 键$/, to: '+$1 keys' }
        , { re: /^整组 · 按唯一键更新$/, to: 'Whole group · update by unique key' }
        , { re: /^已忽略 (\d[\d,]*) 张$/, to: '$1 ignored' }
        , { re: /^含 (\d[\d,]*) 张有差异$/, to: '$1 with differences' }
        , { re: /^共 ([\d,]*) 张 · 有差异 (\d[\d,]*) 张（已忽略 (\d[\d,]*) 张，含仅时间戳 (\d[\d,]*) 张）$/, to: '$1 tables · $2 with differences ($3 ignored, $4 timestamps-only)' }
        , { re: /^已选 (\d[\d,]*) 张表 · 同步类型：(.+)$/, to: '$1 tables selected · sync: $2' }
        , { re: /^(\d[\d,]*) tables selected · sync: 新增 \/ 更新 \/ 删除$/, to: '$1 tables selected · sync: insert / update / delete' }
        , { re: /^(\d[\d,]*) tables selected · sync: 新增 \/ 更新$/, to: '$1 tables selected · sync: insert / update' }
        , { re: /^已选 (\d[\d,]*) 张表参与脚本生成 \/ 同步$/, to: '$1 tables involved in script generation / sync' }
        , { re: /^已选 (\d[\d,]*) \/ (\d[\d,]*) 张$/, to: '$1 / $2 selected' }
        , { re: /^共 ([\d,]*) 个对象 · 差异 (\d[\d,]*) 个（已忽略 (\d[\d,]*) 个待升级库多出对象）$/, to: '$1 objects · $2 differences ($3 extra objects in target ignored)' }
        , { re: /^缺 (\d[\d,]*) · 多 (\d[\d,]*) · 改 (\d[\d,]*)$/, to: 'missing $1 · extra $2 · changed $3' }
        , { re: /^字段 缺 (\d+)$/, to: 'Fields missing $1' }
        , { re: /^字段 多 (\d+)$/, to: 'Fields extra $1' }
        , { re: /^字段 改 (\d+)$/, to: 'Fields changed $1' }
        , { re: /^索引 缺 (\d+)$/, to: 'Indexes missing $1' }
        , { re: /^索引 多 (\d+)$/, to: 'Indexes extra $1' }
        , { re: /^索引 改 (\d+)$/, to: 'Indexes changed $1' }
        , { re: /^约束 缺 (\d+)$/, to: 'Constraints missing $1' }
        , { re: /^约束 多 (\d+)$/, to: 'Constraints extra $1' }
        , { re: /^约束 改 (\d+)$/, to: 'Constraints changed $1' }
        , { re: /^整表缺失 · 字段 缺 (\d+) · 索引 缺 (\d+) · 约束 缺 (\d+)$/, to: 'Whole table missing · fields $1 · indexes $2 · constraints $3' }
        , { re: /^整表新增 · 字段 多 (\d+) · 索引 多 (\d+) · 约束 多 (\d+)$/, to: 'Whole table added · fields $1 · indexes $2 · constraints $3' }
        , { re: /^字段 改 (\d+) · 约束 改 (\d+)$/, to: 'Fields changed $1 · constraints changed $2' }
        , { re: /^字段 缺 (\d+) · 约束 缺 (\d+)$/, to: 'Fields missing $1 · constraints missing $2' }
        , { re: /^列: ([A-Za-z0-9_]+) 表达式: (.+)$/, to: 'Column: $1 Expression: $2' }
        , { re: /^正在查看历史比对结果 · (.+) · 差异 (\d[\d,]*) 处（(\d[\d,]*) 张对象）$/, to: 'Viewing comparison history · $1 · $2 differences ($3 objects)' }
        , { re: /^正在查看历史比对结果 · (.+) · 新增 ([\d,]*) · 更新 ([\d,]*) · 删除 ([\d,]*) · 差异表 (\d[\d,]*) 张$/, to: 'Viewing comparison history · $1 · inserts $2 · updates $3 · deletes $4 · $5 tables differ' }
        , { re: /^(\d+) 张表 \/ ([\d,]*) 行待插入数据的唯一键在待升级库中已存在。本页只读、不会自动改写；请到「合并引导 → 数据合并」里裁决（按唯一键更新或主键重映射），否则执行合并会被阻止。$/, to: '$1 tables / $2 rows to insert hit existing unique keys in the target. This page is read-only; decide them in "Merge Guide → Data merge" (update by unique key or remap PK), otherwise the merge is blocked.' }
        , { re: /^已按默认策略忽略 (\d[\d,]*) 张「仅创建\/修改时间不同」的表（可在「已忽略」里移出）$/, to: '$1 tables whose only difference is create/modify timestamps were ignored by default (restore them in "Ignored").' }
        , { re: /^(\d+)-(\d+) \/ 共 (\d[\d,]*) 行$/, to: '$1–$2 / $3 rows' }
        , { re: /^只有创建\/修改时间列不同：(.+)$/, to: 'Only create/modify timestamp columns differ: $1' }
        /* ---- issue #12 补充：审计动态 / 合并页历史 ---- */
        , { re: /^job=(\w+) tables=全部$/, to: 'job=$1 tables=all' }
        , { re: /^回退到=([A-Z]+) 原阶段=([A-Z]+)$/, to: 'Reverted to=$1 from=$2' }
        , { re: /^(.+) · (\d[\d,]*) 张表 \/ ([\d,]*) 行$/, to: '$1 · $2 tables / $3 rows' }
        /* ---- issue #12 补充：数据行明细 / 逐行裁决弹窗 ---- */
        , { re: /^(.+) · 行明细$/, to: '$1 · row details' }
        , { re: /^待(插入|更新|删除)行完整字段（(\d+)）$/, to: function (all, kind, count) { var k = { '插入': 'insert', '更新': 'update', '删除': 'delete' }[kind] || kind; return 'All fields of ' + k + ' rows (' + count + ')'; } }
        , { re: /^(.+) · 冲突 (\d[\d,]*) 行；单键裁决优先于整组裁决。$/, to: '$1 · $2 conflicting rows; per-key decisions take precedence over group decisions.' }
        , { re: /^逐行裁决 · (.+)$/, to: 'Decide per row · $1' }
    ];

    function translateDynamic(key) {
        if (!key) {
            return null;
        }
        var output = key;
        var i;
        for (i = 0; i < DYNAMIC_RULES.length; i++) {
            output = output.replace(DYNAMIC_RULES[i].re, DYNAMIC_RULES[i].to);
        }
        return output !== key ? output : null;
    }

    /* =======================================================================
     * 语言状态
     * ===================================================================== */

    function normalizeLang(lang) {
        if (lang === null || lang === undefined || lang === '') {
            return DEFAULT_LANG;
        }
        var value = String(lang).toLowerCase().replace(/_/g, '-');
        if (value === 'zh' || value.indexOf('zh-') === 0) {
            return 'zh';
        }
        for (var i = 0; i < LANGS.length; i++) {
            var langCode = LANGS[i];
            if (langCode === 'zh') {
                continue;
            }
            if (value === langCode || value.indexOf(langCode + '-') === 0) {
                return langCode;
            }
        }
        return DEFAULT_LANG;
    }

    function readStoredLang() {
        try {
            if (window.localStorage) {
                var stored = window.localStorage.getItem(STORAGE_KEY);
                if (stored) {
                    return normalizeLang(stored);
                }
            }
        } catch (e) {
            /* localStorage 不可用时静默降级为内存状态 */
        }
        return null;
    }

    function persistLang(lang) {
        try {
            if (window.localStorage) {
                window.localStorage.setItem(STORAGE_KEY, lang);
            }
        } catch (e) {
            /* 隐私模式 / 沙箱环境：忽略写入失败 */
        }
    }

    var prefs = window.DBM_PREFS || null;
    var currentLang = normalizeLang(readStoredLang() || (prefs && prefs.lang) || DEFAULT_LANG);

    function dictOf(lang) {
        return TRANSLATIONS[lang] || null;
    }

    function activeDict() {
        return dictOf(currentLang);
    }

    /* =======================================================================
     * 原文记录（WeakMap，退化为节点 expando 属性）
     * ===================================================================== */

    function getTextRecord(node) {
        if (textRecords) {
            return textRecords.get(node) || null;
        }
        return node[TEXT_EXPANDO] || null;
    }

    function setTextRecord(node, record) {
        if (textRecords) {
            textRecords.set(node, record);
        } else {
            node[TEXT_EXPANDO] = record;
        }
    }

    function dropTextRecord(node) {
        if (textRecords) {
            textRecords['delete'](node);
        } else {
            try {
                delete node[TEXT_EXPANDO];
            } catch (e) {
                node[TEXT_EXPANDO] = null;
            }
        }
    }

    function getAttrRecordMap(el) {
        if (attrRecords) {
            return attrRecords.get(el) || null;
        }
        return el[ATTR_EXPANDO] || null;
    }

    function setAttrRecordMap(el, map) {
        if (attrRecords) {
            attrRecords.set(el, map);
        } else {
            el[ATTR_EXPANDO] = map;
        }
    }

    function resetRecords() {
        if (canWeakMap) {
            textRecords = new window.WeakMap();
            attrRecords = new window.WeakMap();
        }
    }

    /* =======================================================================
     * 文本 / 属性翻译
     * ===================================================================== */

    function normText(value) {
        if (value === null || value === undefined) {
            return '';
        }
        return String(value).replace(/\s+/g, ' ').replace(/^\s+|\s+$/g, '');
    }

    function keepSpaces(source, text) {
        var leadMatch = /^\s*/.exec(source);
        var tailMatch = /\s*$/.exec(source);
        var lead = leadMatch ? leadMatch[0] : '';
        var tail = tailMatch ? tailMatch[0] : '';
        if (lead.length + tail.length >= String(source).length) {
            return text;
        }
        return lead + text + tail;
    }

    function isSkippedElement(el) {
        if (!el || el.nodeType !== 1) {
            return false;
        }
        var tag = el.tagName ? String(el.tagName).toUpperCase() : '';
        if (SKIP_TAGS[tag]) {
            return true;
        }
        if (el.getAttribute) {
            if (el.getAttribute('data-no-i18n') !== null) {
                return true;
            }
            if (el.getAttribute('translate') === 'no') {
                return true;
            }
        }
        return false;
    }

    /**
     * 栈式 DFS：对元素调用 visitElement，对文本节点调用 visitText。
     * 命中跳过规则的元素不会被访问，也不会遍历其子树。
     */
    function walk(root, visitElement, visitText) {
        if (!root) {
            return;
        }
        var stack = [root];
        while (stack.length) {
            var node = stack.pop();
            if (node.nodeType === 1) {
                if (isSkippedElement(node)) {
                    continue;
                }
                if (visitElement) {
                    visitElement(node);
                }
                var children = node.childNodes;
                if (children) {
                    for (var i = children.length - 1; i >= 0; i--) {
                        stack.push(children[i]);
                    }
                }
            } else if (node.nodeType === 3) {
                if (visitText) {
                    visitText(node);
                }
            }
        }
    }

    function translateTextNode(node) {
        var dict = activeDict();
        if (!dict || !node || node.nodeType !== 3) {
            return;
        }
        var current = node.nodeValue;
        if (current === null || current === undefined || current === '') {
            return;
        }
        var record = getTextRecord(node);
        if (record && current === record.value) {
            return; // 已是当前译文
        }
        var key = normText(current);
        var hit = key ? dict[key] : null;
        if (typeof hit !== 'string') {
            hit = translateDynamic(key);
        }
        if (typeof hit !== 'string') {
            if (record) {
                dropTextRecord(node);
            }
            return;
        }
        var origin = (record && current !== record.value) ? current : (record ? record.orig : current);
        var translated = keepSpaces(current, hit);
        if (record) {
            record.orig = origin;
            record.value = translated;
        } else {
            setTextRecord(node, { orig: origin, value: translated });
        }
        if (current !== translated) {
            node.nodeValue = translated;
        }
    }

    function restoreTextNode(node) {
        var record = getTextRecord(node);
        if (!record) {
            return;
        }
        if (node.nodeValue === record.value) {
            node.nodeValue = record.orig;
        }
        dropTextRecord(node);
    }

    function translateAttr(el, name, dict) {
        dict = dict || activeDict();
        if (!dict || !el || !el.getAttribute) {
            return;
        }
        var current = el.getAttribute(name);
        if (current === null || current === undefined || current === '') {
            return;
        }
        var map = getAttrRecordMap(el);
        var record = map ? map[name] : null;
        if (record && current === record.value) {
            return;
        }
        var key = normText(current);
        var hit = dict[key];
        if (typeof hit !== 'string') {
            /* 属性同样支持动态回退（如「[旧库副本] xxx · SQL Server」） */
            hit = translateDynamic(key);
        }
        if (typeof hit !== 'string') {
            if (record) {
                delete map[name];
            }
            return;
        }
        var origin = (record && current !== record.value) ? current : (record ? record.orig : current);
        var translated = keepSpaces(current, hit);
        if (!map) {
            map = {};
            setAttrRecordMap(el, map);
        }
        map[name] = { orig: origin, value: translated };
        if (current !== translated) {
            el.setAttribute(name, translated);
        }
    }

    function translateElementAttrs(el) {
        var dict = activeDict();
        if (!dict || !el) {
            return;
        }
        for (var i = 0; i < ATTRS.length; i++) {
            translateAttr(el, ATTRS[i], dict);
        }
    }

    function restoreElementAttrs(el) {
        var map = getAttrRecordMap(el);
        if (!map) {
            return;
        }
        for (var name in map) {
            if (!hasOwn(map, name)) {
                continue;
            }
            var record = map[name];
            var current = el.getAttribute ? el.getAttribute(name) : null;
            if (current === record.value) {
                try {
                    el.setAttribute(name, record.orig);
                } catch (e) {
                    /* 属性名被动态移除时忽略 */
                }
            }
            delete map[name];
        }
    }

    function applyTree(root) {
        if (!root || !activeDict()) {
            return;
        }
        walk(root, translateElementAttrs, translateTextNode);
    }

    function restoreTree(root) {
        if (!root) {
            return;
        }
        walk(root, restoreElementAttrs, restoreTextNode);
    }

    /* =======================================================================
     * document.title
     * ===================================================================== */

    var titleState = null;

    function translateTitleText(text, dict) {
        if (dict[text]) {
            return dict[text];
        }
        for (var i = 0; i < TITLE_SEPARATORS.length; i++) {
            var separator = TITLE_SEPARATORS[i];
            var index = text.indexOf(separator);
            if (index > 0) {
                var prefix = text.substring(0, index);
                var suffix = text.substring(index);
                if (dict[prefix]) {
                    return dict[prefix] + suffix;
                }
            }
        }
        return text;
    }

    function translateTitle() {
        var dict = activeDict();
        if (!dict) {
            return;
        }
        var current = document.title;
        if (current === null || current === undefined || current === '') {
            return;
        }
        if (titleState && current === titleState.value) {
            return;
        }
        var origin = current;
        var translated = translateTitleText(origin, dict);
        if (translated === origin && !titleState) {
            return;
        }
        titleState = { orig: origin, value: translated };
        if (current !== translated) {
            document.title = translated;
        }
    }

    function restoreTitle() {
        if (!titleState) {
            return;
        }
        if (document.title === titleState.value) {
            document.title = titleState.orig;
        }
        titleState = null;
    }

    /* =======================================================================
     * MutationObserver
     * ===================================================================== */

    var observer = null;
    var applying = false;
    var ObserverCtor = window.MutationObserver || window.WebKitMutationObserver || null;

    function ensureObserver() {
        if (observer || !ObserverCtor) {
            return;
        }
        var target = document.documentElement;
        if (!target) {
            return;
        }
        observer = new ObserverCtor(onMutations);
        try {
            observer.observe(target, OBSERVE_OPTIONS);
        } catch (e) {
            observer = null;
        }
    }

    function pauseObserver() {
        if (!observer) {
            return;
        }
        try {
            observer.disconnect();
        } catch (e) {
            /* 忽略 */
        }
    }

    function resumeObserver() {
        if (!observer || !document.documentElement) {
            return;
        }
        try {
            observer.observe(document.documentElement, OBSERVE_OPTIONS);
        } catch (e) {
            /* 忽略 */
        }
    }

    function withObserverPaused(fn) {
        if (applying) {
            fn();
            return;
        }
        applying = true;
        pauseObserver();
        try {
            fn();
        } finally {
            resumeObserver();
            applying = false;
        }
    }

    function isTitleNode(node) {
        if (!node) {
            return false;
        }
        if (node.nodeType === 1) {
            return String(node.tagName).toUpperCase() === 'TITLE';
        }
        if (node.nodeType === 3 && node.parentNode) {
            return isTitleNode(node.parentNode);
        }
        return false;
    }

    function applyNode(node) {
        if (!node) {
            return;
        }
        if (node.nodeType === 3) {
            translateTextNode(node);
            return;
        }
        if (node.nodeType !== 1) {
            return;
        }
        if (isSkippedElement(node)) {
            return;
        }
        translateElementAttrs(node);
        applyTree(node);
    }

    function onMutations(records) {
        if (applying || !activeDict()) {
            return; // 中文模式：observer 仍工作，但只记录不替换
        }
        for (var i = 0; i < records.length; i++) {
            var record = records[i];
            if (record.type === 'characterData') {
                if (isTitleNode(record.target)) {
                    translateTitle();
                } else {
                    translateTextNode(record.target);
                }
            } else if (record.type === 'childList') {
                var added = record.addedNodes;
                for (var j = 0; j < added.length; j++) {
                    var node = added[j];
                    if (isTitleNode(node)) {
                        translateTitle();
                    } else {
                        applyNode(node);
                    }
                }
            } else if (record.type === 'attributes') {
                translateAttr(record.target, record.attributeName);
            }
        }
    }

    /* =======================================================================
     * 全量应用 / 还原
     * ===================================================================== */

    function applyToDocument() {
        if (!document.body) {
            return;
        }
        withObserverPaused(function () {
            if (activeDict()) {
                applyTree(document.body);
                translateTitle();
            } else {
                restoreTree(document.body);
                restoreTitle();
                resetRecords();
            }
        });
    }

    /* =======================================================================
     * 公共 API
     * ===================================================================== */

    var changeListeners = [];

    function notifyChange(lang) {
        for (var i = 0; i < changeListeners.length; i++) {
            try {
                changeListeners[i](lang);
            } catch (e) {
                /* 单个回调异常不影响其它回调 */
            }
        }
    }

    function interpolate(text, params) {
        if (!params || text === null || text === undefined) {
            return text;
        }
        return String(text).replace(/\{(\w+)\}/g, function (match, name) {
            var value = params[name];
            if (value === undefined || value === null) {
                return match;
            }
            return String(value);
        });
    }

    function t(text, params) {
        if (text === null || text === undefined) {
            return text;
        }
        var source = String(text);
        var dict = activeDict();
        var key = normText(source);
        var output = null;
        if (dict) {
            if (typeof dict[source] === 'string') {
                output = dict[source];
            } else if (key && typeof dict[key] === 'string') {
                output = dict[key];
            }
        }
        if (output === null) {
            /* 字典未命中时尝试动态模式（数字 + 单位 / 时间 / 角色标签） */
            output = translateDynamic(key);
        }
        if (output === null) {
            output = source;
        }
        return interpolate(output, params);
    }

    function has(text) {
        if (text === null || text === undefined) {
            return false;
        }
        var dict = activeDict();
        if (!dict) {
            return false;
        }
        return typeof dict[String(text)] === 'string' || typeof dict[normText(text)] === 'string';
    }

    function setLang(lang) {
        var next = normalizeLang(lang);
        var changed = next !== currentLang;
        currentLang = next;
        persistLang(next);
        if (document.documentElement && document.documentElement.setAttribute) {
            try {
                document.documentElement.setAttribute('lang', HTML_LANG[next] || next);
            } catch (e) {
                /* 忽略 */
            }
        }
        if (document.body) {
            ensureObserver();
            applyToDocument();
        }
        if (changed) {
            notifyChange(next);
        }
        return next;
    }

    function getLang() {
        return currentLang;
    }

    function onChange(handler) {
        if (typeof handler !== 'function') {
            return function () {};
        }
        changeListeners.push(handler);
        return function () {
            for (var i = changeListeners.length - 1; i >= 0; i--) {
                if (changeListeners[i] === handler) {
                    changeListeners.splice(i, 1);
                    break;
                }
            }
        };
    }

    var API = {
        version: VERSION,
        languages: LANGS,
        dict: ZH_EN,
        getLang: getLang,
        setLang: setLang,
        t: t,
        has: has,
        onChange: onChange,
        translate: function (root) {
            ensureObserver();
            applyTree(root || document.body);
            return API;
        },
        restore: function (root) {
            restoreTree(root || document.body);
            return API;
        },
        refresh: function () {
            applyToDocument();
            return API;
        }
    };

    function attachToDBM() {
        if (window.DBM) {
            try {
                window.DBM.i18n = API;
            } catch (e) {
                /* 忽略只读对象 */
            }
            return true;
        }
        return false;
    }

    window.DBM_I18N = API;
    attachToDBM();
    if (!window.DBM) {
        if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', attachToDBM, false);
        } else {
            window.setTimeout(attachToDBM, 0);
        }
    }

    var initialized = false;

    function init() {
        if (initialized) {
            return;
        }
        initialized = true;
        if (document.documentElement && document.documentElement.setAttribute) {
            try {
                document.documentElement.setAttribute('lang', HTML_LANG[currentLang] || currentLang);
            } catch (e) {
                /* 忽略 */
            }
        }
        ensureObserver();
        applyToDocument();
        attachToDBM();
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init, false);
    } else {
        init();
    }
})(window, document);
