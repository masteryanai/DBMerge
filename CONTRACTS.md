# DBMerge 并行开发契约（唯一事实来源）

> 本文件由 Lead 维护。所有并行工作的队友都必须先读本文件，再读你负责范围内的现有代码。
> 任何与本文件冲突的做法都以本文件为准；确实需要变更契约时，先消息 Lead，不要自行改接口。

---

## 0. 安全红线（最高优先级，违反即失败）

1. **业务数据库只读**。`scc`（旧库）与 `scc_2`（新库）在开发/自测过程中**只能 SELECT / 元数据查询**。
   - 绝不允许对它们执行任何 DDL/DML：不能 CREATE/ALTER/DROP/TRUNCATE/INSERT/UPDATE/DELETE/MERGE/EXEC。
   - 不要创建临时表、不要建 schema、不要建存储过程、不要 `SELECT INTO`、不要 `sp_*` 过程。
   - 只读保障链：`ConnectionFactory.openReadOnly(profile)` → `ReadOnlyConnectionProxy`（语句级拦截）+ `SqlWriteDetector`（SQL 分析）。你自己的测试程序也必须走这条链，或直接使用 `DriverManager` 只发 SELECT。
2. 任何写操作只能发生在 **新命名的库**（复制/同步目标）或用户明确选择的非 `scc` 目标库上，并且必须走
   `ConnectionFactory.openWritable(...)` / `openWritableAs(...)`（内部有 `DatabaseGuard`：角色 OLD、readOnly 或受保护库名一律拒绝）。
3. 自测允许创建“临时目标库”（例如 `dbm_test_<时间戳>`）用于验证复制/同步功能，但：
   - 名字必须以 `dbm_test_` 开头；
   - 结束后必须在 finally 中 `DROP DATABASE` 清理；
   - 永远不允许把 `scc` / `scc_2` 当作写入目标。
4. 不要修改 `pom.xml`、`application.yml`、`domain`/`safety`/`jdbc`/`store`（除你明确拥有的文件）——这些是 Lead 的写作用域。
5. 不要运行 `mvn`（Lead 会统一构建，多进程写 `target/` 会互相破坏）。用 §2 的 javac 命令自检。

---

## 1. 项目概况

- 项目根目录：`C:\Project\DBMerge`
- 形态：Spring Boot 3.5.16 + Thymeleaf 服务端渲染（**不做前后端分离**）+ 原生 JS/CSS 管理端界面。
- Java 17，Lombok 可用，Jackson 可用，**不允许新增第三方依赖**（离线仓库里没有新包），不许用 CDN。
- 功能：连接管理（旧/新两库，支持 Oracle/SQLServer/MySQL/PostgreSQL）、表结构比对（字段/索引/约束）、
  数据比对、差异同步（界面直接执行）、SQL 脚本导出（用户手工执行）、旧库备份复制到新命名库。
- 工具自身元数据只写本地 `<data-dir>`（默认 `./data`）下的 JSON/JSONL，**不在任何业务库建表**。

真实库（只读参考）：SQL Server 2022 `localhost:1433`，库 `scc`（旧，1166 表/385 视图）与 `scc_2`（新，1168 表/380 视图），
用户 `scc`，口令 `Director3`。结构差异样本：仅新库存在的表 `dbo.PICK_ROBOT_REEL_TYPE_MAP`、`dbo.SCC_BIDIRECTIONAL_PORT_CONTROL`；
列数不同的表 `dbo.PICK_ROBOT_STATION`(10→12)、`dbo.SCC_REEL_TASK_GROUP`(13→14)、`dbo.SCC_REEL_TASK_GROUP_ARC`(16→17)、`dbo.SCC_REEL_TASK_GROUP_AUD`(16→17)。
数据量很小（全部约 10 万行），可全量流式比对。

---

## 2. 构建与自检（务必照抄）

```powershell
$env:JAVA_HOME='C:\env\java\jdk17'
$env:Path="C:\env\java\jdk17\bin;" + $env:Path
$cp = (Get-Content C:\Project\DBMerge\cp.txt -Raw).Trim()          # 依赖 classpath，已生成
$files = Get-ChildItem -Recurse C:\Project\DBMerge\src\main\java -Filter *.java | ForEach-Object { $_.FullName }
New-Item -ItemType Directory -Force -Path C:\Project\DBMerge\.build\<你的名字> | Out-Null
& javac -encoding UTF-8 -nowarn -proc:full -cp $cp -d C:\Project\DBMerge\.build\<你的名字> $files
Write-Host "EXIT=$LASTEXITCODE"
```

- 只有 `EXIT=0` 才算编译通过。**注意**：如果失败原因在别人的文件里（并行开发期常见），不要改别人的文件，
  消息 Lead 说明哪个文件什么错，然后继续做自己范围内能推进的事。
- 运行自己的验证程序：`java -cp "C:\Project\DBMerge\.build\<你的名字>;$cp" 你的主类`。
- 临时验证程序放在 `C:\Project\DBMerge\.verify\<你的名字>\`（不进 `src`，不参与构建）。
- Maven 本地仓库是 `C:\env\maven\repository`（不是 `~/.m2`），且**无外网**（镜像是 401），所以一切都是离线的。
- 单元测试写到 `src/test/java/<你的包>/`，但**不要自己跑 mvn test**；用 `.verify` 下的 main() 程序验证逻辑。

---

## 3. 已有资产（可直接用，不要重写）

包 `com.dbm` 下已存在以下内容（`mvn -o compile` 通过，安全层有 48 个单测全绿）：

### domain（数据模型，已定稿）
- `DbType` 枚举：`SQLSERVER/ORACLE/MYSQL/POSTGRESQL`，`displayName`、`driverClass`、`defaultPort`、`getCode()`。
- `Role` 枚举：`OLD/NEW/OTHER`，`isSource()`。
- `Profile`：id/name/role/dbType/host/port/database/username/`@JsonIgnore passwordEnc`/readOnly/jdbcUrl/properties/oracleSid/remark/createdAt/updatedAt/lastCheckedAt/lastCheckMessage；
  `effectiveJdbcUrl()`、`safeUrl()`、`displayName()`、`withoutSecret()`。
- `ColumnDef`：name/dataType(规范大写基类型)/rawType(原始声明)/ordinal/nullable/defaultValue/identity/computed/generatedExpression/comment/length/precision/scale/collation/extra；`signature()`。
- `IndexColumn`：name/descending/prefixLength/included；`signature()`。
- `IndexDef`：name/unique/primary/clustered/method/columns(filter；`signature()`。
- `ConstraintDef` + `ConstraintType {PRIMARY_KEY,UNIQUE,FOREIGN_KEY,CHECK,DEFAULT}`：name/type/columns/refSchema/refTable/refColumns/onDelete/onUpdate/expression/deferrable/initiallyDeferred/comment；`signature()`、`columnsJoined()`。
- `TableDef`：schema/name/tableType/comment/rowCount/columns/indexes/constraints/definition(视图定义行)；`key()`（=schema.name）、`displayName()`、`isView()`、`column(String)`。
- `SchemaSnapshot`：id/profileId/profileName/dbType/databaseName/serverVersion/capturedAt/durationMs/tables/schemas/warnings；`table(key)`、`tableCount()`、`viewCount()`。
- `ChangeType {ADDED,REMOVED,MODIFIED,UNCHANGED}`（`isChange()`）；`FieldChange`(field/label/oldValue/newValue/breaking, `of(...)`）；`ColumnDiff`、`IndexDiff`、`ConstraintDiff`（name/change/old*/new*/fieldChanges/selected）。
- `TableDiff`：schema/name/tableType/change/oldRowCount/newRowCount/commentOld/commentNew/columns/indexes/constraints/tableChanges/selected；`key()`、`changeCount()`、`changed*()`、`hasBreakingChange()`。
- `SchemaDiff`：id/createdAt/durationMs/oldProfileId/oldProfileName/newProfileId/newProfileName/summary/tables/warnings；`table(key)`、`changedTables()`。
- `DiffSummary`：表/视图/新增/删除/修改/未变 计数 + `totalChanges()` + `hasChanges()`。
- 数据比对：`RowChangeType {INSERT,UPDATE,DELETE,UNCHANGED}`、`ColumnValueChange`(column/oldValue/newValue/truncated, `display()`)、`RowDiff`(change/keyColumns/keyValues/changes/`Map<String,String> oldRow`/`Map<String,String> newRow`/selected, `keyDisplay()`)。
- `TableDataDiff`：schema/name/tableType/keyColumns/keySource/hasKey/oldRowCount/newRowCount/inserted/updated/deleted/unchanged/durationMs/truncated/error/previewRows/selected；`key()`、`totalDiffs()`、`hasDiff()`。
- `DataDiff`：id/createdAt/durationMs/old*/new* profile 信息/tablesCompared/tablesWithDiff/totalInserted/Updated/Deleted/tables/warnings/storageDir；`table(key)`、`diffTables()`、`hasChanges()`。
- `SqlStatement`：Kind{CREATE,ALTER,DROP,INSERT,UPDATE,DELETE,OTHER}/Risk{LOW,MEDIUM,HIGH}/schema/table/kind/risk/description/sql/section/enabled；`targetDisplay()`。
- `SqlScript`：Kind{SCHEMA,DATA,CLONE}/Dialect 枚举/id/kind/dialect/title/createdAt/targetDatabase/sourceDatabase/generatedBy/statements/warnings；`renderScript()`（渲染带 section 注释头的脚本）。
- `Job`：Status{QUEUED,RUNNING,SUCCESS,FAILED,CANCELLED}/id/type/title/status/progress/total/message/createdAt/startedAt/finishedAt/durationMs/oldProfileId/newProfileId/resultId/attributes/log；`isFinished()`/`isRunning()`/`percent()`。

### 基础设施
- `com.dbm.safety.DatabaseGuard`：`String assertWritable(Profile target, String action)`（拒绝 OLD/readOnly/受保护库，返回解析出的库名）、
  `assertCreatableDatabaseName(String)`、`isProtected(String)`、`isHighRiskTable(String)`、`resolveDatabaseName(Profile)`、`protectedDatabases()`。
- `com.dbm.safety.AuditService`：`denied/allowed/info/error(action,target,detail)` → 追加 `<data-dir>/audit/audit-yyyyMMdd.jsonl`（字段 ts/level/action/target/detail/thread）。
- `com.dbm.safety.ConfirmationTokenService`：`issue(operation,subject,fingerprint)`、`consume(token,operation,subject,fingerprint)`、`ttlSeconds()`。
- `com.dbm.safety.SqlWriteDetector`：`classify(sql)`、`isReadOnly(sql)`、`assertReadOnly(sql)`。
- `com.dbm.safety.SecretCipher`：`encrypt/decrypt/isEncrypted`。
- `com.dbm.jdbc.ConnectionFactory`：
  - `Connection openReadOnly(Profile)`（已套只读代理）、`Connection openWritable(Profile, String action)`、`Connection openWritableAs(Profile, String database, String action)`；
  - `TestResult test(Profile)`（record: healthy/serverVersion/database/message/millis）、`String password(Profile)`、`String urlWithDatabase(Profile,String)`。
  - **只有它能调 DriverManager**。
- `com.dbm.jdbc.DbDialect`：`quote(DbType,String)`、`qualify(DbType,schema,table)`、`qualifyDb(...)`、`literal(DbType,String)`、`applyLimit(DbType,sql,n)`、`informationSchema(DbType)`、`normalizeName(String)`、`supportsIfNotExists(DbType)`。
- `com.dbm.jdbc.JdbcUtil`：`closeQuietly(...)`、`queryString/queryLong/queryStrings`、`bind(ps, Object...)`、`readValue(ResultSet,int)`（统一空值/二进制/时间/数值的字符串归一化）、`hex`、`currentDatabase(Connection)`、`execute(conn,sql)`。
- `com.dbm.store.JsonStore`：`mapper()`、`root()`、`path(rel)`、`read(path,Class/TypeReference,default)`、`write(path,obj)`（原子写）、`writeText`、`readText`、`appendLine(path,obj)`、`list(dir,suffix)`、`exists`、`delete`、`deleteRecursively`、`sizeBytes`。
- `com.dbm.store.ProfileRepository`：`findAll()`（OLD/NEW 优先排序）、`find(id)`、`findRequired(id)`、`findByRole(role)`、`save(Profile,String plainPassword)`、`delete(id)`、`markChecked(id,ok,msg)`。
- `com.dbm.service.JobManager`：`Job submit(type,title,JobTask)`（返回 queued job，后台 3 线程执行）、`Job get(id)`、`List<Job> list()`、`active()`、`cancel(id)`；
  `JobTask { void run(JobManager.JobContext ctx) throws Exception }`；`JobContext implements ProgressSink`，另有 `attribute(k,v)`、`result(id)`、`id()`、`job()`。
- `com.dbm.service.ProgressSink`：`progress(int current,int total,String message)`、`log(String)`、`isCancelled()`、`checkCancelled()`；`ProgressSink.NOOP`。
- `com.dbm.config.DbMergeProperties`：`dataDir`、`confirmTokenTtlSeconds`、`dataDiffMaxRowsPerTable`、`dataBatchSize`、`previewRowLimit`、`maxStatementsPerScript`、`jobTimeoutMinutes`、`highRiskTablePatterns`、`protectedDatabases`、`requireWritableTarget`、`seedProfiles`；`dataPath()`、`resolveData(rel)`。

### 已由 Lead 建好的跨模块接口（**你实现它们，不要改签名**）
- `com.dbm.metadata`：`TableName`(record)、`DialectReader`(接口)、`DialectReaderRegistry`、`RowCursor`、`KeyResolver`、`SchemaCaptureService`、`TableDataReader`。
- `com.dbm.diff`：`SchemaDiffer`、`DataDiffer`、`DataRowStore`（接口）。
- `com.dbm.store`：`SchemaDiffRepository`、`DataDiffRepository`（接口）。
- `com.dbm.ddl`：`SchemaSelection`（含内嵌 `TableSelection`）、`DataSelection`、`SchemaScriptService`、`DataScriptService`（接口）。
- `com.dbm.sync`：`SchemaSyncService`、`DataSyncService`（接口）。
- `com.dbm.copy`：`CopyRequest`、`CopyPlan`、`DatabaseCopyService`、`NativeBackupService`（接口 + DTO）。

---

## 4. 分工与写作用域（**严格只改自己的目录**）

| 队友 | 写作用域 | 交付 |
|---|---|---|
| `meta` | `src/main/java/com/dbm/metadata/`（新增文件）、`src/test/java/com/dbm/metadata/` | 4 个方言元数据读取器 |
| `diff` | `src/main/java/com/dbm/diff/`（新增实现）、`src/main/java/com/dbm/store/Json*Repository.java`、`src/main/java/com/dbm/diff/JsonlDataRowStore.java`、`src/test/java/com/dbm/diff/` | 结构比对 + 数据比对 + 差异持久化 |
| `sqlgen` | `src/main/java/com/dbm/ddl/`（新增实现）、`src/main/java/com/dbm/sync/`、`src/main/java/com/dbm/copy/`、`src/test/java/com/dbm/ddl/` | DDL/数据 SQL 生成、同步执行、复制库 |
| `webui` | `src/main/java/com/dbm/web/`、`templates/{dashboard,connections,jobs,audit,help}.html`、`static/js/pages/{dashboard,connections,jobs,audit}.js`、`static/favicon.svg` | 连接管理/任务中心/审计/仪表盘/帮助页 + 全局 Web 管道 |
| Lead | 其余全部（含 `web/controller/{Schema,Data,Copy}Controller.java`、`templates/{schema,data,copy}.html`、`static/js/pages/{schema,data,copy}.js`、`fragments/`、`pom.xml`、`application.yml`、domain/safety/jdbc/store/service/config） | 集成、页面、最终验收 |

新增 Java 类命名不要与已有类重名。不要删除/重命名任何现有文件。

---

## 5. 各模块实现要求

### 5.1 `meta`：四个方言 `DialectReader` 实现

**文件**：`SqlServerDialectReader`、`MySqlDialectReader`、`PostgreSqlDialectReader`、`OracleDialectReader`（都可加共享私有工具类 `MetaSupport`），每个 `@Component` 实现 `DialectReader`。
必须只用传入的 `Connection`（不要自己开连接、不要起事务、不要读 Profile）。

统一填充规则（**非常重要，`diff` 依赖它判定变化**）：
- `ColumnDef.dataType`：规范大写基类型（SQLServer: `INT/BIGINT/NVARCHAR/VARCHAR/DATETIME2/DECIMAL...`；MySQL: 去掉 `(len)` 后大写，保留 `UNSIGNED` 信息放 `extra`；PG: `format_type` 基础类型大写；Oracle: `VARCHAR2/NUMBER/DATE/CLOB...`）。
- `ColumnDef.rawType`：引擎原始声明（含长度/精度），例如 `nvarchar(50)`、`decimal(18,4)`、`varchar(50) character set utf8mb4`。**长度精度以 rawType 为准**，`signature()` 依赖它。
- `length/precision/scale`：SQLServer `max_length=-1` → `length=null`（表示 MAX）；`precision/scale` 取 numeric 列；MySQL/PG/Oracle 同理（Oracle NUMBER 无精度时 precision/scale 置 null）。
- `identity`：SQLServer `is_identity`、MySQL `EXTRA auto_increment`、PG `attidentity` 非空、Oracle `ALL_TAB_IDENTITY_COLS`。
- `computed` + `generatedExpression`：SQLServer computed column、MySQL `GENERATION_EXPRESSION`、PG `attgenerated` + `pg_get_expr`、Oracle `VIRTUAL_COLUMN`。
- `defaultValue`：保留引擎表达式原文并**去掉外层多余括号**（如 `((0))` → `0`），去掉 `DEFAULT ` 前缀；Oracle 的 `DEFAULT ON NULL` 信息放 `extra`。
- `comment`：表注释、列注释（SQLServer 用 `sys.extended_properties` 的 `MS_Description`）。
- `collation`：SQLServer/PG/MySQL/Oracle 有则填，无则 null。
- `IndexDef`：从主键/唯一约束对应的索引也要单独产出（SQLServer `sys.indexes` 已包含，MySQL `information_schema.STATISTICS`，PG `pg_index`，Oracle `ALL_INDEXES`+`ALL_IND_COLUMNS`）；
  `clustered` 只 SQLServer 有意义；`filter` 填部分索引谓词；`method` 填 BTREE/HASH/...；`extra` 放 `WITH (...)` 之类。
- `ConstraintDef`：PK/UNIQUE/FK/CHECK 全部产出（**DEFAULT 约束也产出**，type=DEFAULT，columns=[列名]，expression=默认值）。
  FK 必须填 refSchema/refTable/refColumns + onDelete/onUpdate（统一成 `CASCADE/SET NULL/SET DEFAULT/NO ACTION`；没有时填 null）。
- `TableDef.definition`：视图定义（SQLServer `sys.sql_modules.definition`、MySQL `information_schema.VIEWS.VIEW_DEFINITION`、PG `pg_get_viewdef`、Oracle `ALL_VIEWS.TEXT`），按行拆分；表则留空。
- `TableDef.tableType`：`TABLE` / `VIEW`（PG 物化视图 `MATERIALIZED VIEW`）。
- `listTables`：只用户对象，排除系统表/系统 schema（`sys`/`INFORMATION_SCHEMA`/`pg_catalog`/`information_schema`/Oracle 系统 schema 列表）；
  `schema` 对 MySQL 填当前库名、Oracle 填 owner（大写）、PG 填 `public` 等实际 schema；SQLServer 填 `dbo` 等。
- `estimateRowCount`：SQLServer `sys.dm_db_partition_stats`（index_id 0/1 求和）、MySQL `information_schema.TABLES.TABLE_ROWS`、PG `pg_class.reltuples`、Oracle `ALL_TABLES.NUM_ROWS`；失败时返回 -1。
- `listDatabases`：SQLServer/PG/MySQL/Oracle 各自可查列表（Oracle 用 `v$database`/`all_users` 能力有限，返回可访问 schema 列表即可）。
- 所有系统查询都必须用参数化或严格白名单拼接（schema/表名来自元数据，用 `DbDialect.quote` 转义）。

**自测（必须做）**：写 `.verify/meta/MetaProbe.java`：
1) 连 `scc` 与 `scc_2`（用 `ConnectionFactory.openReadOnly` + 临时 `Profile` 对象，或直接 `DriverManager` + SELECT 元数据查询），
2) 断言表数约 1166/1168、视图约 385/380（±5 容差即可，只打印实际值），
3) 打印 `dbo.PICK_ROBOT_STATION` 的列名/类型（旧 10 列、新 12 列）与新增列名，
4) 打印 `dbo.SCC_TASK` 的主键、索引数、FK 数、CHECK 数，
5) 打印 `dbo.PICK_ROBOT_REEL_TYPE_MAP`（仅新库存在）的列数，
6) 用 PG/MySQL/Oracle 分支做“无库可连”防御性检查即可（打印 supported=false 不报错）。
把输出贴进最终汇报。**严禁任何写语句。**

### 5.2 `diff`：结构比对 + 数据比对 + 持久化

**文件**：
- `com/dbm/diff/SchemaDiffService.java`（`@Service implements SchemaDiffer`）
- `com/dbm/diff/DataDiffService.java`（`@Service implements DataDiffer`）
- `com/dbm/diff/JsonlDataRowStore.java`（`@Service implements DataRowStore`）
- `com/dbm/store/JsonSchemaDiffRepository.java`、`com/dbm/store/JsonDataDiffRepository.java`（`@Service implements SchemaDiffRepository / DataDiffRepository`）

**结构比对规则**（匹配键：`schema + "." + name`，**大小写不敏感**；排序稳定）：
- 表集合：只在旧库 → `REMOVED`；只在新库 → `ADDED`；两边都有 → 逐项比对，任何差异则 `MODIFIED`，否则 `UNCHANGED`。
- 列：按列名大小写不敏感匹配。只在旧 → `REMOVED`（breaking=true）；只在新 → `ADDED`（breaking=false）；两边都有 → 逐字段比较
  `dataType/rawType/nullable/defaultValue/identity/computed/generatedExpression/length/precision/scale/collation/comment/extra`，
  用 `FieldChange.of(field, 中文label, old, new, breaking)` 记录。breaking 规则：`rawType` 变化、长度变小、`nullable true→false`、`identity`/`computed` 变化、类型族变化 → true。
- 索引：按索引名匹配（大小写不敏感），比较 `unique/primary/clustered/method/columns(signature 列表)/filter`；删除索引 breaking=false，但删除主键 breaking=true。
- 约束：按约束名匹配，比较 `type/columns/refSchema/refTable/refColumns/onDelete/onUpdate/expression`；删除 PK/FK 视为 breaking。
- 表级 `tableChanges`：注释变化、表类型（TABLE↔VIEW）变化、视图 `definition` 变化（field=`definition`）。
- 填充 `SchemaDiff.summary`（DiffSummary 各计数：tableCount/viewCount/added/removed/modified/unchanged 与 totalChanges）；
  `id` 形如 `sd<16位hex>`，`createdAt=Instant.now()`，`durationMs`。
- 视图也参与比对（view 用 `definition`），但列比对对视图放宽（只比列名集合，不比类型？**要比列名+rawType**，缺失列算差异即可）。

**数据比对规则**（`DataDiffer.compare(oldProfile,newProfile,tableKeys,sink)`）：
- 两库各开一个 `ConnectionFactory.openReadOnly`；先各自 `SchemaCaptureService` 里已有的 `DialectReader` 读表清单（可直接注入 `DialectReaderRegistry` 读，或注入 `SchemaCaptureService.listTables`）。
  为了效率：**只读需要的表定义**（对每张待比对表 `readTable` 一次），不要整库 capture。
- 只比对双方都存在、且 `tableType` 不是 VIEW 的表；只在一侧的给 warning。
- 关键列：`KeyResolver.keyColumns(oldTable)`；为空则 `keySource="HASH"`（无键表：把整行所有列的规范化值拼 key，用 `LinkedHashMap` 或排序后比较；对上视为相同，不产生行差异统计时用 UNCHANGED 计）。
- 比对列列表：两表**共有列**（大小写不敏感），顺序按旧表 ordinal；不要比对仅存在于一侧的列（结构差异由结构比对负责）。
- 用 `TableDataReader.open(...)`（两库同列顺序、同 `ORDER BY` 关键列）做 merge-join 流式比对；**不要一次读进内存**。
- 行差异：新库缺 → `INSERT`（oldRow 有值）；旧库缺 → `DELETE`（newRow 有值）；都有但值不同 → `UPDATE`（changes 里逐列 `ColumnValueChange`）。值比较用 `RowCursor` 的规范化字符串。
- 写库：每张表 `DataRowStore.begin/append`，仅 append 差异行（含 `RowDiff` 全字段）；`previewRows` 只保留前 `previewRowLimit` 条（默认 200）。
- 行数上限：超过 `dataDiffMaxRowsPerTable` 时停止该表并 `truncated=true` + warning；单表读取异常 → 该表 `error=消息` 并继续其它表。
- 计数：`oldRowCount/newRowCount` 用实际读到的行数；`inserted/updated/deleted/unchanged` 计数；汇总到 `DataDiff.total*`。
- `id` 形如 `dd<16位hex>`，`storageDir=DataRowStore.begin(id)`，`durationMs`；每张表完成 `sink.progress(...)` 并 `checkCancelled()`（取消时抛 `InterruptedException`）。
- 大字段（text/blob 字符串）截断到 1000 字符并 `ColumnValueChange.truncated=true`；`RowDiff.oldRow/newRow` 值同样截断到 2000。

**持久化**：
- `JsonSchemaDiffRepository`：`<data-dir>/diffs/<id>.json`，`list()` 按 createdAt 倒序，`findRequired` 找不到抛 `IllegalArgumentException("比对结果不存在: "+id)`。
- `JsonDataDiffRepository`：`<data-dir>/datadiffs/<id>/diff.json`。
- `JsonlDataRowStore`：`<data-dir>/datadiffs/<id>/rows-<safeTableKey>-<TYPE>.jsonl`（JSONL，一行一个 RowDiff；tableKey 转小写、非字母数字替换为 `_`），`read` 用行偏移索引（首次读扫描建立 offset 列表或顺序跳过），`count` 用缓存计数（append 时累加）；`finish` 刷盘释放。

**自测（必须做）**：
1) 写 `.verify/diff/SchemaDiffProbe.java`：用假数据（手工构造两个小 `SchemaSnapshot`）验证 ADDED/REMOVED/MODIFIED/UNCHANGED、字段级 FieldChange、breaking 标记、summary 计数；
2) 写 `.verify/diff/DataDiffProbe.java`：真库只读比对 `scc` vs `scc_2` 的两张表：
   `dbo.SCC_TASK`（有 PK，约 2010 行）与 `dbo.PICK_ROBOT_STATION`（结构不同，验证共有列逻辑），
   打印 inserted/updated/deleted/unchanged、前 3 条差异行、`DataRowStore.read` 分页读回条数是否与 count 一致；
3) 断言全过程没有对 scc/scc_2 发出写语句（用 `ReadOnlyConnectionProxy` 自动保障；若你的程序里出现非 SELECT 会抛异常）。

### 5.3 `sqlgen`：DDL 生成 + 脚本 + 同步执行 + 复制库

**文件**（都在你的写作用域内，类名自定但需 `@Service`）：
- `com/dbm/ddl/DdlGenerator.java`（你自己的方言接口）+ 4 个方言实现 + 一个 registry（例如 `DdlGenerators` `@Service`，`forType(DbType)`）。
- `com/dbm/ddl/SchemaScriptServiceImpl.java`（implements `SchemaScriptService`）
- `com/dbm/ddl/DataScriptServiceImpl.java`（implements `DataScriptService`）
- `com/dbm/sync/SchemaSyncServiceImpl.java`（implements `SchemaSyncService`）
- `com/dbm/sync/DataSyncServiceImpl.java`（implements `DataSyncService`）
- `com/dbm/copy/DefaultDatabaseCopyService.java`（implements `DatabaseCopyService`）
- `com/dbm/copy/SqlServerNativeBackupService.java`（implements `NativeBackupService`，仅 SQLSERVER 支持）

**DDL 生成要求（4 方言都要能跑起来，SQLServer 必须精确）**：
- `CREATE TABLE`：列定义含 `rawType`、`NULL/NOT NULL`、`IDENTITY`（SQLServer `IDENTITY(1,1)`、MySQL `AUTO_INCREMENT`、PG `GENERATED BY DEFAULT AS IDENTITY`、Oracle `GENERATED BY DEFAULT AS IDENTITY`）、
  `DEFAULT`（注意 MySQL 需要表达式括号处理，SQLServer/PG/Oracle 直接原文）、`COLLATE`（有则加）、计算列（SQLServer `AS (expr)`、MySQL `GENERATED ALWAYS AS (...) STORED`、PG `GENERATED ALWAYS AS (...) STORED`、Oracle `GENERATED ALWAYS AS (...)`）；
  表注释：SQLServer 用 `EXEC sp_addextendedproperty`（单独语句，section=注释），MySQL 用 `COMMENT='...'`，PG/`ORACLE` 用 `COMMENT ON TABLE/COLUMN`（单独语句）。
- `CREATE INDEX`：含 `UNIQUE/CLUSTERED`（仅 SQLServer）、`method`（PG `USING btree`、MySQL `USING BTREE`）、列 `ASC/DESC`、`INCLUDE`（SQLServer/PG 方言差异）、`WHERE`（PG/SQLServer 部分索引）。
- `ALTER`：`ADD COLUMN`（含默认值/可空性）、`DROP COLUMN`（带 `allowDrops` 门槛）、修改列（SQLServer `ALTER COLUMN`、MySQL `MODIFY COLUMN`、PG `ALTER COLUMN TYPE ... / SET NOT NULL / SET DEFAULT` 多条、Oracle `MODIFY`）。
- 约束：`ADD CONSTRAINT`（PK/UNIQUE/FK/CHECK）、`DROP CONSTRAINT`（MySQL 的 FK 要 `DROP FOREIGN KEY`、索引要 `DROP INDEX`，注意方言差异；MySQL PK 用 `DROP PRIMARY KEY`）。
- `CREATE DATABASE` / `DROP DATABASE` / `TRUNCATE` / `CREATE VIEW`（视图创建必须在数据复制之后）。
- 所有标识符用 `DbDialect.quote`，字符串用 `DbDialect.literal`。每条语句都构造 `SqlStatement`（kind/risk/description/section/enabled）。
- 语句顺序（`planStatements`）：① 约束/索引删除（先 FK 后索引）② 列修改/新增 ③ 新增索引/约束 ④ CREATE TABLE（ADDED 表，含列+PK+默认值，索引单独语句）⑤ DROP TABLE（`allowDrops` 才产生）⑥ 视图变更。
  `Risk`：DROP/列类型变化/NOT NULL 加约束 → HIGH；其他 → LOW/MEDIUM。`section` 用中文分组名（如 `删除约束`、`新增列`）。
- `SchemaSelection` 语义见接口注释：`null` 集合=全部改动，空集合=不处理该类别；`allowDrops=false` 时不产生任何 DROP 语句（包括索引/约束/列/表）。

**数据脚本/同步要求**：
- `DataScriptService.buildScript`：从 `DataRowStore` 分页读取选中表差异行，生成 INSERT（新库有、旧库无 → 用 `newRow`？注意方向：
  目标库是“新库”，我们同步的是“结构/数据以旧库为准？”。**约定**：数据同步的方向是 **把旧库的数据同步到新库**（新库是升级目标，旧库为准）；
  因此 `INSERT` = 旧库有、新库没有的行（用 `RowDiff.oldRow`）；`DELETE` = 新库多出来的行（`newRow`，默认不选）；`UPDATE` = 值不同（`SET` 用 `ColumnValueChange.newValue`？）。
  **再明确**：`diff` 里 INSERT 表示“新库缺失的行”，它的 `oldRow` 是源数据；`UPDATE` 的 `changes` 里 `oldValue`=新库现值、`newValue`=旧库目标值？
  为避免歧义，**统一规定**：本工具把**旧库视为期望状态（source of truth）**，同步到新库。
  `RowDiff.change=INSERT` → 源行在 `oldRow`；`UPDATE` → `changes[i].oldValue` = 新库当前值，`newValue` = 旧库期望值（`diff` 必须按此约定填）；
  `DELETE` → 新库多出的行在 `newRow`。`sqlgen` 严格按此约定生成：INSERT 用 `oldRow`，UPDATE 的 SET 用 `newValue`、WHERE 用 key，DELETE WHERE 用 key。
  **`diff` 与 `sqlgen` 都必须遵守这条约定。**
- 语句按表分组、`section="数据同步: schema.table"`；UPDATE 的多列用 `ColumnValueChange` 里的差异列生成 SET；WHERE 用全部关键列（`keyColumns/keyValues`）；
  无键表（HASH）不生成 UPDATE/DELETE（只能 INSERT，若无法定位则 skip + warning）。
- 限制：`DataSelection.maxRowsPerTable`、`DbMergeProperties.maxStatementsPerScript` 生效；超限截断并加 warning。
- `DataSyncService.apply`：`ConnectionFactory.openWritable(target,"DATA_SYNC")`，按表事务 + PreparedStatement 批处理（`dbmerge.data-batch-size`），
  每表 `sink.progress`，失败回滚该表并抛出（带表名与 SQL）；返回总行数。
- `SchemaSyncService.apply`：`openWritable(target,"SCHEMA_SYNC")`，按语句顺序执行（`Statement.execute`），**每条语句前用 `AuditService.info` 记录**，
  失败即停并抛出带语句文本的异常；返回成功条数。

**复制库要求（`DefaultDatabaseCopyService`）**：
- `preflight`：校验 source 存在且不是 writable 目标、target `DatabaseGuard.assertWritable` 通过、`newDatabaseName` 合法、库是否已存在、统计表数/视图数/估算行数、
  列出 blocking（名字非法/已存在且未允许 drop/目标是旧库/源是目标库）+ warnings。
- `execute`：① 在 target 服务器上 `CREATE DATABASE [name]`（`dropIfExists` 时先 DROP，需 `DatabaseGuard.assertCreatableDatabaseName` 再检查不是受保护库）；
  ② `openWritableAs(target, newDatabaseName, "DB_COPY")` 连到新库；
  ③ 逐表 `CREATE TABLE`（列+PK+UNIQUE+DEFAULT+CHECK，**先不建 FK**）；
  ④ 若有 identity 列，SQLServer 需要 `SET IDENTITY_INSERT [t] ON/OFF` 包住插入；逐表流式 `SELECT`（只读源连接）+ 批量 `INSERT`；
  ⑤ 建索引；⑥ 建 FK；⑦ 视图（`includeViews`）；⑧ 完成。全程 `sink.progress`/`sink.log`，失败时若 `continueOnError=true` 记录并继续。
- 源连接**必须** `ConnectionFactory.openReadOnly`；写连接**必须** `openWritableAs`。
- `preflight` 与 `execute` 都要 `AuditService` 记录。
- `NativeBackupService`（SQLServer）：`BACKUP DATABASE [db] TO DISK = N'<path>' WITH COPY_ONLY, COMPRESSION, INIT, STATS = 10`；
  校验 `path` 以 `.bak` 结尾且不含单引号；只允许 SQLServer；执行走 **源的只读连接会拦截非 SELECT**，所以备份必须用 `ConnectionFactory.openWritable(source,...)`——
  但 `openWritable` 会拒绝 OLD 角色。**解决**：备份不是写业务数据，是数据库级操作，允许使用 `openWritable` 仅当 profile 不是 OLD 且未被保护；
  旧库 scc 受保护 → 备份功能默认不可用于 `scc`（受保护库），UI 上说明“受保护库不支持在线备份，请使用复制库功能”。**不要绕过 DatabaseGuard**。

**自测（必须做）**：
1) `.verify/sqlgen/DdlProbe.java`：用真库只读读到的 `TableDef`（`dbo.SCC_TASK`、`dbo.PICK_ROBOT_STATION`）为 4 种方言各生成 CREATE TABLE + 索引 + 约束 + 修改列语句并打印，人工看语法（这是主要验收）；
2) 结构脚本冒烟：对 `scc` vs `scc_2` 做真实结构比对（可直接用 `meta`/`diff` 的类，如果它们已就绪；没就绪就用手工构造的 `SchemaDiff`），生成脚本并打印前 60 行；
3) 复制冒烟（**可选但强烈建议**）：把 `scc_2`（当源，只读）的 2 张存在且很小的表复制到新库 `dbm_test_<ts>`，校验行数一致后 DROP 该库。禁止写入 scc/scc_2。

### 5.4 `webui`：Web 管道 + 5 个页面

**已存在**：`static/css/app.css`（设计系统，**不要改**）、`static/js/app.js`（`DBM.*` 工具库，**不要改**）、
`templates/fragments/layout.html`（页面骨架，fragment `page(pageTitle, activeNav, content)`，**不要改**）。

**页面写法**（照抄）：
```html
<!DOCTYPE html>
<html lang="zh-CN" xmlns:th="http://www.thymeleaf.org"
      th:replace="~{fragments/layout :: page('连接管理','connections',~{::main})}">
<body>
<main>
  ...页面内容（用 app.css 里的 class）...
</main>
</body>
</html>
```
`activeNav` 取值：`dashboard/schema/data/copy/connections/jobs/audit/help`。
页面 JS 放在 `static/js/pages/xxx.js`，用 `<script th:src="@{/js/pages/xxx.js}"></script>`（放在 `<main>` 末尾或 layout 之外无法追加——
**在页面内容末尾用 `<script th:src=...></script>` 是允许的**，Thymeleaf 会原样渲染）。

**你必须交付的 Java（`com.dbm.web`）**：
- `GlobalModelAdvice`（`@ControllerAdvice`）：给所有视图注入 `activeJobCount`（`JobManager.active().size()`，`Integer`）、`appVersion`（`"1.0.0"`）、`dataDir`（`DbMergeProperties.dataDir`）、`showSafetyBanner`（仅首页/比对页 true，可用 `@ModelAttribute` 按请求路径判断）。
- `ApiExceptionHandler`（`@RestControllerAdvice`）：`SafetyException`/`ReadOnlyViolationException` → 403 `{ok:false,message}`；`IllegalArgumentException` → 400；`SQLException` → 502；其它 → 500 并记录日志。
- `ConnectionsController`：
  - 页面 `GET /connections`（model: `profiles`、`roles`、`dbTypes`）。
  - `GET /api/connections` → `List<Profile>`（用 `withoutSecret()`）；
  - `POST /api/connections`（body: Profile 字段 + `password` 明文）→ 保存后返回 Profile；`role=OLD` 强制 readOnly；
  - `POST /api/connections/{id}/test` → `TestResult`；`POST /api/connections/{id}/delete`；`GET /api/connections/{id}/databases` → `List<String>`（用 `SchemaCaptureService.listDatabases`，捕获异常返回 `{ok:false,message}` 或 502）。
- `JobsController`：`GET /jobs` 页面；`GET /api/jobs`、`GET /api/jobs/{id}`、`POST /api/jobs/{id}/cancel`。
- `AuditController`：`GET /audit` 页面；`GET /api/audit/files` → `List<String>`（`JsonStore.list("audit","")`）；`GET /api/audit?file=&level=&q=&limit=` → 解析 JSONL 行数组（用 `jackson` 读 `Map`），默认最近文件、limit 200。
- `DashboardController`：`GET /` 页面。model：`profiles`（旧/新连接卡）、`recentDiffs`（从 `JsonStore.list("diffs","")` 读最近 5 个 `Map`）、`recentDataDiffs`（`datadiffs` 目录同理）、`jobs`（最近 8 个）、`stats`（Map：库对象数/比对次数/脚本数/任务数，用 `JsonStore.list(...)` 计数）、`showSafetyBanner=true`。
- `HelpController`：`GET /help` 页面（纯静态说明 + 操作手册 + 安全模型 + 支持矩阵）。

**页面要求（中文、管理端风格、交互完善）**：
1. `connections.html`：连接卡片网格（`.conn-grid/.conn-card`）+ 新建/编辑弹窗（`DBM.modal`，表单：名称、角色、数据库类型、主机、端口、库名、用户名、密码（留空=不修改）、只读开关（OLD 强制只读禁用）、备注）；
   每个卡片：类型徽章、安全 URL（`safeUrl()` 掩码）、状态（lastCheckedAt/lastCheckMessage 用徽章）、按钮“测试连接”（异步，loading→结果 toast + 卡片状态更新）、“编辑”、“删除”（危险确认 `DBM.confirm` 带 requireTyping? 用 `acknowledged:true`）、“查看数据库”（列出库名小表）。
   顶部有安全说明 alert：旧库只读保护。密码明文永不回显。
2. `jobs.html`：任务中心。正在执行区（进度条 + 消息 + 取消按钮）、历史区（表格：类型/标题/状态/耗时/时间/结果链接，点开抽屉看 log）。每 2 秒 `DBM.get('/api/jobs')` 刷新（页面卸载清理定时器）。
3. `audit.html`：审计日志。左侧文件列表（日期），右侧表格（时间/级别/动作/对象/详情），级别过滤 + 关键字搜索（前端过滤），`denied` 红色高亮；顶部安全模型说明卡（三层防护）。
4. `dashboard.html`：仪表盘。安全横幅、4 个统计卡、旧/新连接卡（显示最近检查状态，不自动测）、最近结构/数据比对列表（可跳转 `/schema` `/data`）、最近任务、快捷操作（新建比对、备份库、连接管理）。
5. `help.html`：使用说明：工具定位、安全红线（3 层只读保护说明）、标准作业流程（连接→结构比对→生成脚本→评审→执行→数据比对→同步/导出→备份库）、四种数据库支持矩阵与已知限制、快捷键/术语表。
6. `favicon.svg`：简单数据库图标（蓝色圆角方块 + 白色柱体），`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 32 32">`。

**自测**：`javac` 编译通过 + 用 `grep` 确认每个页面 fragment 调用参数正确 + 三个 JS 文件通过 `node --check`（Node 24 可用：`node --check app.js 路径`）。
运行起来看页面由 Lead 在集成阶段做；你负责“语义 + class 使用 + API 契约”正确。

---

## 6. 数据库连接与只读测试方法

```java
// 临时 Profile（不要持久化到 profiles.json）
Profile p = Profile.builder().name("probe").role(Role.OTHER).dbType(DbType.SQLSERVER)
        .host("localhost").port(1433).database("scc").username("scc").readOnly(true).build();
try (Connection c = connectionFactory.openReadOnly(p)) { /* 只读 */ }
// 密码：Profile 不存明文时用 driver 直连（仅 SELECT）：
try (Connection c = DriverManager.getConnection(
        "jdbc:sqlserver://localhost:1433;databaseName=scc;encrypt=false;trustServerCertificate=true", "scc", "Director3")) { ... }
```
**注意**：`SecretCipher` 需要 `<data-dir>/secret.key`，在 Spring 上下文外用手工 `new ConnectionFactory(...)` 不方便；
验证程序里优先直接 `DriverManager` + 只发 SELECT（元数据查询也是 SELECT），或 new 一个最小依赖对象（`SecretCipher`/`DatabaseGuard`/`AuditService` 都需要 `DbMergeProperties`，
可 `DbMergeProperties props = new DbMergeProperties(); props.setDataDir("C:/Project/DBMerge/.verify/<你>/data");` 然后手动 new，注意 `@PostConstruct` 不会自动调用 —— 需要手动调 `init()` 之类，若不可用就退回 DriverManager）。
**无论如何，验证程序里不允许出现任何写语句。**

---

## 7. 验收标准（每个人都要满足）

- `javac` 全量编译 `EXIT=0`（最后阶段 Lead 会跑 `mvn -o test`，你的 JUnit 测试必须能过；没把握的测试别提交）。
- 你的实现类都是 `@Service/@Component`（Spring 能扫描到 `com.dbm` 包）。
- 不新增依赖、不新增配置项（需要配置就从 `DbMergeProperties` 取；确实需要的属性先问 Lead）。
- 代码注释用中文，异常消息用中文（面向最终用户/运维）。
- 会话结束前消息 Lead：`DONE`/`BLOCKED` + 文件清单 + 验证输出摘要 + 已知限制/风险 + 需要 Lead 做的事。**只有 Lead 说收工才停。**

## 8. 协作规则

- 只改自己写作用域内的文件；需要别人的文件配合时，消息 Lead 或对应队友，不要直接改。
- 与契约冲突时先停下问 Lead（一次问清，不要反复）。
- 编译失败若源于别人未完成的文件，忽略并在最终汇报里写明，不要为了编译通过去写别人的类。
- 任务耗时较长时先提交“可编译的最小可用版本”再增强。
