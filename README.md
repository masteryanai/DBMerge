# DBMerge · 数据库升级比对与同步工具

一个面向数据库升级场景的**管理端风格 Web 工具**：以基准库为「期望状态」，逐表比对**表结构**与**行数据**差异；先把旧库**备份还原成任意命名的副本**，在副本上完成「比对 → 合并演练 → 业务测试 → 差异归零」，最后由工具**一键导出带详细操作步骤的正式合并脚本**交 DBA 执行。工具自身从不修改旧库/受保护库。

> **核心承诺：本工具不会修改「旧库 / 源库」的任何数据。** 旧库连接在 JDBC 层被强制包装为只读代理，写语句在发出前被静态分析拦截，目标库守卫会拒绝写入受保护库。所有写操作只可能发生在你显式选择的目标库或新建的副本库上。

---

## 目录

- [1. 功能一览](#1-功能一览)
- [2. 安全模型（三层保护 + 二次确认 + 审计）](#2-安全模型三层保护--二次确认--审计)
- [3. 环境与启动](#3-环境与启动)
- [4. 典型工作流](#4-典型工作流)
- [5. 页面说明](#5-页面说明)
- [6. 配置项](#6-配置项)
- [7. 数据落盘与备份](#7-数据落盘与备份)
- [8. REST API](#8-rest-api)
- [9. 支持矩阵与已知限制](#9-支持矩阵与已知限制)
- [10. 自测与验证记录](#10-自测与验证记录)
- [11. 常见问题](#11-常见问题)

---

## 1. 功能一览

| 模块 | 能力 |
| --- | --- |
| 连接管理 | 图形化管理数据库连接（SQL Server / MySQL / PostgreSQL / Oracle），密码加密落盘、连接测试、库清单查看。连接分四种「在本次作业中的类型」：**正式旧库（升级目标）**（强制只读，禁止直接合并）、**基准库（增量基准）**（比对期望状态）、**旧库副本（验证用）**（备份还原产生，自动绑定来源正式旧库，可在界面执行合并演练）、**其他连接**（自由用途，不参与合并） |
| 表结构比对 | 全库采集两库结构（表/视图/列/索引/主键/唯一/外键/CHECK/DEFAULT/注释），逐对象给出「基准库缺失 / 基准库多出 / 定义不同 / 结构一致」四态，字段级展示差异 |
| 结构变更脚本 | 按勾选范围生成目标方言 DDL（CREATE/ALTER/DROP），带风险分级、分类统计、预警说明，可在线预览与下载 `.sql` |
| 结构同步 | 经确认令牌 + 输入目标库名二次确认后，在**基准库**执行结构变更；**单事务全有或全无**，失败整体回滚 |
| 数据比对 | 优先按业务唯一键、无可用唯一键时回退主键，流式逐行比对（IDENTITY 主键重排的副本不再误判），输出待插入 / 待更新 / 待删除三类差异；明细落盘为 JSONL，界面按页查看，行明细可逐字段查看；同步前可选「唯一键预检」与「整库单事务」 |
| 数据同步脚本 | 生成 INSERT / UPDATE（可选 DELETE）语句，含日期时间、二进制、字符串转义等按方言渲染，可下载 `.sql` |
| 数据同步 | 经二次确认后在**基准库**按表执行，失败回滚该表；默认不同步删除 |
| 备份还原副本 | 选择「源连接 + 源数据库」（可复制该服务器上的任意库）→ 目标服务器 + 自定义副本名 → 预检查（同实例校验、表/视图数、库大小、命名合法性、受保护库拦截、磁盘余量）→ 危险确认 → 执行。实现等同 SSMS「备份 → 还原成另一个库」：`BACKUP ... WITH COPY_ONLY` + `RESTORE ... WITH MOVE`，保留排序规则、文件组、多数据文件、可编程对象等**全部库级内容**，是最完整、最快的复制方式。完成后可一键为该副本创建连接配置 |
| **合并引导**（推荐） | 菜单首位进入 Step-by-Step 引导：① 创建新副本（内嵌备份还原）/ 使用已有旧库副本 / 使用历史比对结果 三种方式 → ② 结构合并（可搜索 / 忽略 / 移出忽略 / 查看差异详情，默认忽略「待升级库多出」的对象；勾选表后可只保存脚本或在副本执行，脚本自动保存）→ ③ 数据合并（可搜索 / 忽略 / 移出忽略 / 查看差异样例；忽略状态与数据比对页共用；可只保存脚本或执行，支持「整库单事务」）→ ④ 整体导出：自动拼出「结构 + 数据」两段带中文说明的完整脚本，可输入正式目标库名并可选在脚本头生成 `USE [库名];`（数据-only 时可拼接一条历史结构脚本）；步骤内差异表支持每页 10/20/50/100/全部切换与分页，标题行右侧的 `?` 可打开「本步骤帮助」，每步都能下载单步脚本、随时退出再从历史继续 |
| 合并向导（旧版，保留） | 选一次「结构比对 + 数据比对」结果 → 生成有序合并步骤（先结构后数据）→ 审阅后在**副本**上一次性执行（执行的就是比对产出的 SQL，结构整体回滚、数据按表提交）→ 确认差异归零后**导出带详细操作步骤的正式合并脚本**交 DBA 执行；脚本与工具执行的步骤、顺序、外键保护语句完全一致；可把多次演练合并导出成一份带中文段落说明的完整脚本，并落盘为「批次记录」 |
| 标签页工作区 | 左侧菜单打开的每个页面都是一个**内嵌标签页**（iframe），可在页面间来回切换而不丢状态：同一菜单只保留一个标签，可关闭、可「全部关闭」，刷新后恢复上次打开的标签，地址栏 `#/schema?diff=xxx` 可直接分享/收藏到具体标签 |
| 忽略差异 | 结构比对默认忽略「待升级库多出」的对象（可在「已忽略」标签页恢复，恢复后仍需开启「允许删除对象」才会生成 DROP）；数据比对支持勾选后批量「忽略该表」并持久化到该次比对结果，已忽略表在「已忽略」标签页可随时移出，全链路（导出脚本 / 同步 / 合并）都会跳过已忽略表；比对完成后可**默认忽略「仅创建/修改时间不同」的表**（无增删行、仅审计时间戳列变化，默认开启、比对设置里可关） |
| 任务中心 | 所有长任务（比对/导出/同步/复制/备份）后台执行：进度、日志、取消、历史（最近 200 条） |
| 审计与安全 | 只读连接、允许写入、安全拦截、任务取消、异常全部追加写入本地 JSONL 审计日志，可按级别过滤、关键字搜索 |
| **数据清理** | 统计本地 data 目录占用，按分类（比对结果 / 导出脚本 / 合并记录 / 引导会话 / 任务历史）勾选删除、清空本类或一键清理，释放磁盘空间；审计日志单独控制，连接配置与密码密钥不在清理范围内 |
| 使用说明 | 内置操作手册：工具定位、三层只读保护、标准作业流程、支持矩阵、术语表 |
| 外观与主题 | 顶栏三枚开关：**暗色/浅色主题**、**紧凑/舒适密度**、**中文/English**。偏好写入浏览器 localStorage，刷新、关闭标签后仍保留；已打开的标签页通过 postMessage 即时同步（无需刷新） |
| 中英双语 | 内置 i18n 运行时：中文/English 全界面切换（含侧栏、顶栏、表单、表格、弹窗、提示、空态与 `document.title`），字典 1051 条、覆盖 11 个页面；语言可在顶栏「中 / EN」切换，其它语言可后续追加字典扩展 |
| 自绘图标 | 内置 16px 线性 SVG 图标 sprite（109 个 symbol，按需映射常用图标），不依赖外网 CDN；缺失图标使用 Bootstrap Icons 回退 |

界面截图见 `.verify/ui/ui-r7/`（增强与中英双语）、`.verify/ui/ui-r1`~`ui-r5`（五轮整体重设计）、`.verify/ui/round21/`（合并引导结构步骤增强）、`.verify/ui/round20/`（数据清理）、`.verify/ui/round19/`（合并引导 + 侧栏收起）、`.verify/ui/round14/`（标签页/忽略差异）、`.verify/ui/round10/`（连接类型/副本关联/合并导出）、`.verify/ui/round8/`（合并向导）与 `.verify/ui/round5/`（各页面），迭代记录见 `.verify/ui/ROUNDS.md`，快捷键、空态、错误态、窄屏布局均已覆盖。

---

## 2. 安全模型（三层保护 + 二次确认 + 审计）

工具对「不破坏原始数据」做了纵深防御，而不是依赖操作纪律：

1. **连接层：只读连接代理**
   为旧库角色打开连接时，返回的是 `ReadOnlyConnectionProxy`（`java.lang.reflect.Proxy`）包装后的 `Connection`：`prepareCall`、`executeUpdate`、`addBatch`、`setAutoCommit(false)`、`setReadOnly(false)`、`unwrap` 等一律拒绝；PostgreSQL / MySQL 额外下发 `SET SESSION ... READ ONLY` 会话级只读。因此即使上层代码写错，也发不出写语句。

2. **语句层：SQL 静态白名单**
   `SqlWriteDetector` 在语句发送前做词法级分析（剥离注释/字面量/引号标识符后按深度扫描），仅放行 `SELECT` / `WITH`（主语句必须是查询）/ `SHOW` 等只读语句；`SELECT ... INTO`、`FOR UPDATE`、`WITH (UPDLOCK)`、多语句拼接、DDL/DML 一律判定为写并抛出异常。该模块有 48 个单元测试覆盖。

3. **操作层：目标库守卫 + 一次性确认令牌**
   `DatabaseGuard` 拒绝任何写入当目标连接角色是「旧库」、被标记只读、或库名命中受保护库（默认 `scc`）；新建库名必须通过 `^[A-Za-z_][A-Za-z0-9_]{0,63}$` 且不是受保护名。
   真正执行写操作（结构同步 / 数据同步 / 复制库）必须先在界面上「预检查 / 准备」，服务端签发**一次性、带过期时间、绑定操作+目标+变更指纹**的确认令牌；执行时必须回传该令牌，且在界面危险弹窗里输入目标库名确认。令牌被使用即失效，变更内容变化则指纹不匹配拒绝。

此外：**所有对比/读取只走只读连接**；工具自身的元数据（连接配置、比对结果、脚本、审计）只写入本地 `./data` 目录，**不会在任何业务库里建表**；密码用 AES-GCM 加密保存，密钥文件在 `./data/secret.key`（0600/ACL 保护），界面与 API 均不回传密文。

---

## 3. 环境与启动

**要求**：JDK 17+（`JAVA_HOME` 指向 JDK 17）；Maven 3.8+；本机可访问目标数据库。

```powershell
# 构建（本项目依赖已缓存在本地 Maven 仓库，离线构建即可）
$env:JAVA_HOME = 'C:\env\java\jdk17'
mvn -o clean package

# 运行（默认端口 15050，仅监听 127.0.0.1）
java -Dfile.encoding=UTF-8 -jar target\dbmerge.jar

# 浏览器访问
http://127.0.0.1:15050/
```

首次启动会自动创建 `./data` 目录、生成密码密钥，并按 `application.yml` 中的 `dbmerge.seed-profiles` 初始化两条连接（默认已带好现场的两套 SQL Server 连接，可在「连接管理」中修改）。

**常用运维命令**

```powershell
# 停止
Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.CommandLine -like '*dbmerge.jar*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }

# 查看运行日志（示例）
Get-Content .\.verify\run\app17.log -Tail 50
```

修改 `src/main/resources/templates`、`static` 后必须重新 `package` 并重启（前端资源打入 jar，刷新浏览器不会生效）。

### 3.1 一键构建 + 便携产出（dist 目录）

如果本机默认 `java` 是 Java 11（或其他项目占用了 `JAVA_HOME`），直接用 `java -jar target\dbmerge.jar` 会报 `UnsupportedClassVersionError: class file version 61.0`。为此项目提供了一个构建脚本，**每次编译完成后自动把可交付产物同步到 `dist\` 目录**：

```powershell
# 完整构建（含全部单元测试）+ 同步 dist + 生成精简 JRE
.\build.ps1

# 快速构建（跳过测试）
.\build.ps1 -SkipTests

# 强制重新生成 dist\jre
.\build.ps1 -RebuildJre
```

**其他终端 / 新机器（cmd）**：根目录另提供 `build.bat`，可直接双击或在任意 cmd / 终端执行；它会先定位 JDK 17+ 与 Maven（支持 `JAVA_HOME`、`DBMERGE_JAVA`、`MAVEN_HOME`/`M2_HOME` 与常见安装目录，找不到会给出明确提示），再把参数原样传给 `build.ps1`：

```bat
build.bat                  :: 完整构建（含单元测试）
build.bat -SkipTests       :: 跳过单元测试
build.bat -Online          :: 强制联网构建（新机器首次构建、本地 Maven 仓库缺依赖时使用）
build.bat -RebuildJre      :: 重新生成 dist\jre
build.bat -JavaHome D:\dev\jdk-17   :: 指定 JDK 17（根目录 / ...\bin / ...\bin\java.exe 均可；写入 build.conf）
build.bat -MavenHome D:\apache-maven   :: 指定 Maven 安装目录
build.bat -Reconfigure     :: 忽略 build.conf，重新探测并覆盖配置
```

构建失败时窗口会停留显示日志；自动化环境可设 `DBMERGE_NO_PAUSE=1` 关闭末尾暂停。若本机 `.m2` 没有依赖缓存，`build.ps1` 会先尝试离线构建，失败后自动联网重试。

**JDK 17 / Maven 路径配置（`build.conf`）**：机器上装了多个 JDK、当前 `JAVA_HOME` 指向别的版本时，不需要改系统环境变量。首次构建若自动探测不到 JDK 17，会提示输入 JDK 目录，确认后写入项目根目录 `build.conf`（已加入 `.gitignore`，只影响本机）；之后每次构建优先使用其中的 `JAVA_HOME` / `MAVEN_HOME`，路径失效时会给出警告并重新自动查找/提示。也可以直接编辑 `build.conf`：

```ini
# DBMerge local build configuration (machine-specific, git-ignored)
JAVA_HOME=D:\dev\jdk-17
MAVEN_HOME=D:\dev\apache-maven-3.8.6
```

相关参数：`-JavaHome <目录>` / `-MavenHome <目录>` 临时指定并写回配置；`-Reconfigure` 忽略现有配置重新探测；自动化环境可设 `DBMERGE_NO_PROMPT=1` 禁用交互提示（探测失败直接报错退出）。

手动输入的路径可填 JDK 根目录、`...\bin` 或 `...\bin\java.exe`（脚本会自动规范化），但版本必须 ≥ 17；路径不存在、缺少 `javac.exe`、或版本过低（如 11）时会直接提示具体原因，不再只给笼统的“无效目录”。

构建完成后 `dist\` 结构如下（约 80MB，可整体复制到任意 Windows 机器直接运行）：

```
dist\
  run.bat                     启动脚本：自动定位 Java 17+（优先用本目录 jre）
  dbmerge.jar                 可执行程序（Spring Boot fat jar）
  jre\                        随包附带的精简 Java 17 运行时（jlink 生成，无需另装 Java）
  README.md                   本说明文档
  启动说明.txt                 给使用者看的简短说明
  config\application.example.yml  外部配置模板（复制为 application.yml 生效）
  data\                       首次运行后自动生成（连接配置/比对结果/脚本/审计）
```

`run.bat` 的 Java 查找顺序：`DBMERGE_JAVA` 环境变量 → `dist\jre\bin\java.exe` → `JAVA_HOME` → 常见安装目录（`C:\Program Files\Java\jdk-*`、`C:\env\java\jdk17` 等）→ `PATH` 中的 `java`（逐一校验版本，Java 11/8 会被跳过）。因此即使系统默认 Java 是 11，双击 `run.bat` 也能正常启动（会使用随包的 `jre` 或本机已装的 JDK 17+）。

> 说明：`dist\` 由 `mvn package`（`maven-resources-plugin` 的 `copy-dist` 执行）和 `build.ps1` 共同维护 —— 即使只运行 `mvn -o package`，`dist\dbmerge.jar`、`dist\run.bat`、`dist\README.md` 也会自动刷新；`dist\jre` 只在 `build.ps1` 中按需生成（mvn 不会覆盖它）。

**把 `dist\` 交给别人前**：删除 `dist\data` 目录（避免带出本机连接配置与加密密钥）；若连预置连接也不要，可在 `dist\config\application.yml` 里写 `dbmerge.seed-profiles: []` 并删除 `data\profiles.json` 后再启动。

---

## 4. 典型工作流（备份副本 → 演练 → 合并 → 正式脚本）

推荐流程（工具内置的方向约定：**基准库 = 期望状态，待升级库 = 旧库或旧库副本**）：

1. **备份还原副本**：「备份还原副本」→ **源连接** + **源数据库**（任意一个库都可以，例如正式旧库 `scc`）→ 目标服务器（副本创建位置）+ 副本库名 → 预检查 → 输入副本名确认 → 执行。实现等同 SSMS 的「备份 → 还原成另一个库」（`BACKUP WITH COPY_ONLY` + `RESTORE WITH MOVE`），源库全程只读、`COPY_ONLY` 不影响其备份链；副本名由用户完全自定义，受保护库（`scc`）永远不会被创建、覆盖或删除。
2. **为副本建连接**：完成卡片上点「为副本创建连接配置」→ 自动生成一个可写连接（类型「旧库副本」，自动绑定来源正式旧库）→ 回「连接管理」点「测试连接」确认可用。
3. **升级演练（结构）**：「表结构比对」→ 基准库选**基准库**（如 `scc_2`）、待升级库选**副本** → 开始比对 → 按「目标库缺失 / 目标库多出 / 定义不同」分组浏览 → 先「导出 SQL 脚本」交 DBA 审阅，或「同步到待升级库」在副本上真实执行；失败整体回滚，可反复重试。
4. **升级演练（数据）**：「数据比对」→ 基准库、待升级库副本 → 按「待插入 / 待更新 / 待删除」查看行级差异（点「查看差异」看该表**全部字段**，差异列高亮、旧值灰字）→ 明细按服务端真分页浏览（每页 20 条，可翻到真实末页；标题显示「共 N 条」），每节右上角「导出全部」可下载该表该类差异的完整 CSV（`GET /api/data/diff/{id}/rows.csv?table=&change=`，UTF-8 BOM、流式输出，列为主键/字段/旧值/新值，不占浏览器内存）→ 导出脚本或在副本上同步（删除行默认不同步）。
5. **合并演练（推荐：合并引导）**：左侧菜单第一项「合并引导」→ 选择方式（创建新副本 / 使用已有旧库副本 / 使用历史比对结果）→ 结构合并（可搜索 / 忽略 / 查看差异，默认忽略「待升级库多出」对象；可只保存脚本或在副本上执行）→ 数据合并（可搜索 / 忽略 / 查看差异样例；可只保存脚本或执行；失败可整体回滚）→ 用新版本系统在副本上做业务测试 → 导出整体合并脚本（结构+数据两段，可写正式目标库名与 `USE`）。每一步的脚本都会自动保存，所有文件数据库只读、不会写入正式库。旧「合并向导」页面保留用于按既有比对结果一次性执行与导出，能力等价于引导的结构/数据合并步骤。
6. **导出正式合并脚本 + 演练报告**：副本演练通过、业务系统（WCS 等）验证功能完整后，点「导出正式合并脚本」——脚本含步骤顺序、每步操作说明、结构/数据语句、外键保护语句与执行后校验方式，**与工具在副本上执行的步骤完全一致**；脚本头自动写入「正式执行目标」（来自副本绑定的来源正式旧库）。同时可下载《演练报告》（默认 Markdown，也可选 HTML / Word）（基本信息、数据库拓扑、演练步骤、结构/数据差异摘要、合并后复验、风险与注意事项、正式执行清单、签字确认），与脚本一起归档。分多次演练（例如先结构后数据）时，可在历史记录里勾选多次成功的演练，**合并导出成一份带中文段落说明的完整脚本**。
7. **核对与留痕**：「任务中心」查看执行进度与结果，「审计与安全」确认没有 DENIED 记录，按需归档脚本。
8. **数据清理（可选）**：升级完成、脚本归档后，可在「数据清理」删除不再需要的比对结果与脚本释放磁盘空间（默认保留审计日志；连接配置不会被删除）。

约束：**基准库 = 期望状态**，脚本与同步统一作用于**待升级库** —— 「目标库缺失」→ 建表/补列/补索引/补约束，「目标库多出」→ 仅在允许删除时 DROP，「定义不同」→ ALTER 成基准库定义。基准库本身永远只读、不会被写入。

### 4.1 复制方式：只保留物理备份还原

按需求确认，复制库只保留「备份 → 还原成另一个库」这一条路径（原先的逐表逻辑复制与独立原生备份已移除）。副本还原成功后可一键创建「旧库副本」连接，并自动记录其来源正式旧库（导出正式脚本时据此自动带出正式执行目标）：

| 方式 | 实现 | 适用/限制 |
| --- | --- | --- |
| 物理备份还原（SQL Server） | `BACKUP DATABASE [源库] TO DISK=... WITH COPY_ONLY, INIT, CHECKSUM, COMPRESSION` → `RESTORE FILELISTONLY` → `RESTORE DATABASE [副本] ... WITH MOVE, REPLACE, RECOVERY`。SSMS「备份 → 还原成另一个库」的代码等价操作 | 源/副本必须**同一实例**；保留排序规则、文件组、多数据文件、统计信息、可编程对象等全部库级内容；只拷整库，不能选表；需要 `BACKUP DATABASE` 权限、`CREATE ANY DATABASE`（或 dbcreator/sysadmin）以及数据盘/备份盘空间；`COPY_ONLY` 不修改源库、不影响正式备份链；`.bak` 默认保留（可指定路径，留空则自动生成到实例默认备份目录） |

复制通过「危险确认」（列出目标服务器/副本名/备份文件路径/库大小，要求手输副本名）并写审计；副本名由用户完全自定义，工具不会自动加前缀。

---
## 5. 页面说明

| 路由 | 页面 | 说明 |
| --- | --- | --- |
| `/` | 仪表盘 | 统计卡（连接数、结构/数据比对次数、导出脚本数、运行中任务）、最近结构/数据比对、快捷操作、数据库连接卡 |
| `/schema` | 表结构比对 | 基准库 / 待升级库比对设置 + 结果清单（按目标库缺失/多出/定义不同分组）+ 差异详情（字段/索引/约束/表属性）+ 脚本导出/同步到待升级库（同步前自动做唯一键预检；可勾选「整库单事务」让失败时全部回滚）+ 历史比对 |
| `/data` | 数据比对 | 基准库 / 待升级库比对设置 + 可选表清单 + 差异表清单（支持「全选 / 全不选」，按当前筛选结果勾选所有可同步的表、自动跳过无主键/已忽略表；可批量「忽略该表」）+ 行级分页（待插入/待更新/待删除）+ 详情弹窗 + 脚本导出/同步到待升级库（同步前自动做唯一键预检；可勾选「整库单事务」让失败时全部回滚）+ 历史比对 |
| `/copy` | 备份还原副本 | 源连接 + **源数据库**（可复制任意库）+ 目标服务器 + 副本名 + 备份文件路径 → 预检查面板 + 危险确认 + 完成卡片（一键为副本建连接）+ 最近复制任务 |
| `/guide` | **合并引导** | Step-by-Step：三种方式（创建新副本 / 已有旧库副本 / 历史比对结果）→ 结构合并（可搜索 / 忽略 / 查看差异，默认忽略「待升级库多出」对象；保存或执行）→ 数据合并（搜索 / 忽略 / 查看差异样例、保存或执行、整库单事务）→ 整体导出（目标库名 + 可选 `USE`；数据-only 可拼接历史结构脚本）；每步脚本自动保存，历史引导可继续/下载/删除 |
| `/merge` | 合并向导（旧版） | 选择结构比对 + 数据比对结果 → 生成有序合并步骤（先结构后数据）→ 审阅（写入位置/注意事项/正式执行目标/语句与行数）→ 在待升级库执行（仅「旧库副本」可选，危险确认 + 一次性令牌）→ 结果/导出正式合并脚本/下载演练报告 → 历史合并记录（可勾选多次成功演练合并导出为批次记录）→ 合并导出批次列表（可再次下载/删除） |
| `/connections` | 连接管理 | 连接卡片（类型徽标、旧库副本显示来源正式旧库与备份文件）、新建/编辑/删除、连接测试、库清单；正式旧库强制只读 |
| `/jobs` | 任务中心 | 统计卡、运行中/历史列表、进度条、详情弹窗、取消、深链 `/jobs?job=<id>` |
| `/audit` | 审计与安全 | 审计文件选择、级别过滤、关键字搜索、级别徽标 |
| `/cleanup` | 数据清理 | 空间概览（数据目录 / 总占用 / 可清理 / 审计 / 运行中任务）、分类标签、逐条勾选删除、清空本类、一键清理；审计日志单独清空（需输入确认） |
| `/help` | 使用说明 | 工具定位、安全模型、标准作业流程、支持矩阵、术语表 |

支持深链：`/schema?diff=<id>`、`/data?diff=<id>&table=<key>&change=INSERT|UPDATE|DELETE`、`/jobs?job=<id>`。深链结果被清理时会显示页内错误卡并提供「重新发起比对 / 刷新历史列表」。

### 5.1 外观、密度与语言

顶栏右侧有三枚开关，任意页面可用：

| 开关 | 行为 | 保存位置 |
| --- | --- | --- |
| 主题（月亮 / 太阳） | 浅色 ⇄ 暗色，覆盖整套设计令牌与全部组件 | `localStorage['dbm.theme']` |
| 密度（滑杆） | 舒适 ⇄ 紧凑（行高、卡片间距、内边距整体收紧，适合大表审阅） | `localStorage['dbm.density']` |
| 语言（中 / EN） | 中文 ⇄ English 全量切换，含 `document.title`、按钮、表头、空态、错误提示、`placeholder`/`aria-label` | `localStorage['dbm.lang']` |

偏好会在首屏加载前由内联脚本应用到 `<html>`（避免闪白/闪中文），刷新与重开浏览器后仍保留；已打开的标签页通过 postMessage 即时同步，无需刷新。数据值（连接名、库名、表名、行内容）不做翻译，保持原样。

### 5.2 行匹配（业务唯一键优先）与唯一键冲突裁决

**行匹配策略**：数据比对不再强制按主键配对。若一张表有合格的业务唯一索引（unique、非主键、非 filtered、列非空且不含主键/IDENTITY 列），工具按该索引的列做 merge-join 配对，例如 `MFC_COR_CONNECTION_LU_TYPE` 按 `(MFC_COR_CONNECTION, LOAD_UNIT_TYPES)` 配对；没有合格唯一键时才回退主键。这样「备份还原后 IDENTITY 主键整体重排」的副本不会被误判成大量增删。

- 配对成功且非匹配键列完全一致 → 不产生任何 SQL；有差异才 `UPDATE ... WHERE 目标列当前主键`，SET 只写非匹配键列，绝不把基准主键写进目标。
- 真 INSERT：IDENTITY 主键省略（由目标库自增）；非 IDENTITY 沿用基准主键（冲突走下面的冲突裁决）。
- 匹配依据会写进界面表头徽标（`匹配：UC_xxx` / `匹配：主键`）与导出脚本的段落说明；无可用唯一键的表显示 amber 提示「IDENTITY 主键重排可能误判」。
- 旧版本生成的比对结果没有匹配信息：脚本导出、执行准备、预检、合并都会拒绝并提示「该比对结果由旧版按主键生成，请重新比对后再执行」。

**唯一键冲突检测与裁决**：即使按业务键配对，仍可能有「基准新增行的唯一键与目标库已有行相同」的情况——直接 INSERT 会撞唯一约束。若一张表还有独立的唯一索引（业务编码、编码+区域等），工具会自动检测这类待插入冲突。

- **自动检测**：每次数据比对保存后，工具对「有待插入行且未忽略、目标库存在唯一索引」的表做只读检测，把结果写入该次比对结果（表级：冲突行数；索引级：冲突行数、样例键值、全部冲突键值，单索引最多保留 1000 个键）。也可在页面手动重检测：`POST /api/data/diff/{id}/detect-conflicts`。
- **筛选唯一索引**：SQL Server 的 filtered unique index（如 `WHERE [FUNCTION_GROUP] IS NULL`）会带上 `filter_definition`，检测与脚本/执行都会追加同样的过滤谓词，避免把不同子集的行误判为冲突。
- **人工裁决**（合并引导 →「唯一键冲突裁决」）：
  - `按唯一键更新（UPDATE_BY_UK）`：保留目标库已有行及其主键，用基准行中「非主键、非唯一键」的列去 UPDATE 该行；本次比对里的这条 INSERT 被消费，不再插入。
  - `主键重映射（REMAP_PK）`：DELETE 目标库按唯一键命中的旧行，再 `SET IDENTITY_INSERT ON` 插入基准行（含基准主键），最后 `OFF`；仅对没有子表外键引用的表开放。
  - 支持整组批量裁决与单键逐行裁决；裁决按「表 + 索引 + 键值」持久化在合并引导里，重新比对后自动套用。
- **执行一致性**：未裁决的冲突会阻止「执行合并」；已裁决的改写同时用于**导出 SQL 脚本**与**界面执行**（两条路径生成同一语义的语句），因此脚本交 DBA 执行和在副本上执行结果一致。
- **已知边界**：v1 只检测/裁决待插入行；纯键映射表（除主键/唯一键外没有其他列）的「按唯一键更新」没有可更新列，会被记为 warning 并保持目标行不变（等效于消费掉这条 INSERT）；检测最多覆盖 120 张候选表、单表有超时保护，超出会提示「仅覆盖部分表」。

---

## 6. 配置项

`src/main/resources/application.yml`：

```yaml
server:
  port: 15050
  address: 127.0.0.1

dbmerge:
  data-dir: ./data                  # 本地数据目录（配置/结果/脚本/审计）
  confirm-token-ttl-seconds: 300    # 一次性确认令牌有效期
  data-diff-max-rows-per-table: 2000000  # 单表最大比对行数（超出则截断并提示）
  data-batch-size: 2000             # 数据同步批量提交大小
  preview-row-limit: 200            # 行差异预览条数
  max-statements-per-script: 200000 # 单脚本最大语句数
  job-timeout-minutes: 120
  high-risk-table-patterns: ['.*_AUD$', '.*_ARC$', '.*JOURNAL.*', '.*_HISTORY$']
  protected-databases: ['scc']      # 永不允许被写入/覆盖的库名
  require-writable-target: true
  seed-profiles: [...]              # 首次启动初始化的连接（可选）
```

生产部署时建议：把 `protected-databases` 设为你所有不可变库；把 `data-dir` 指向受控目录；不要让 15050 端口暴露到公网（当前仅监听 127.0.0.1）。

---

## 7. 数据落盘与备份

```
data/
├── profiles.json        # 连接配置（不含密码）
├── secrets.json         # 加密后的密码密文（AES-GCM）
├── secret.key           # 主密钥（32 字节，权限受限）
├── diffs/               # 结构比对结果（每个 <id>.json，含完整快照与差异）
├── datadiffs/<id>/      # 数据比对结果：diff.json + 每表每类差异的 JSONL（流式落盘）
├── scripts/<id>.json/.sql + index.jsonl   # 导出的 SQL 脚本与元数据
├── merge-runs/<id>.json + <id>.sql        # 合并向导记录与导出的正式合并脚本
├── merge-batches/<id>.json + <id>.sql     # 多次演练「合并导出」的批次记录与完整脚本
├── guides/<id>.json + <id>/structure.sql|data.sql|final.sql  # 合并引导会话与各步/整体脚本
├── snapshots/           # 预留
├── audit/audit-YYYYMMDD.jsonl             # 追加写审计日志
└── history.jsonl        # 任务历史（最近若干条由任务中心维护）
```

- 备份方式：停机后直接复制整个 `data` 目录即可；`secret.key` 丢失将无法解密已保存密码（需重新输入），因此请与 `secrets.json` 一起备份。
- 结果文件是可读 JSON/JSONL，可用 `jq`、脚本进一步分析；删除 `diffs/`、`datadiffs/` 下文件不会影响工具运行（深链访问会提示结果已清理）。

---

## 8. REST API

所有接口返回 JSON；业务异常统一 `{ok:false,message}`，HTTP 状态：安全拦截 403、参数错误 400、SQL 异常 502、其它 500。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/connections` | 连接列表（不含密文） |
| POST | `/api/connections` | 新建/更新连接（body 含明文 `password`，留空则保留原密码） |
| POST | `/api/connections/{id}/test` | 连接测试 |
| POST | `/api/connections/{id}/delete` | 删除连接 |
| GET | `/api/connections/{id}/databases` | 服务器上的数据库列表 |
| POST | `/api/schema/diff` | 发起结构比对（后台任务），返回 `jobId` |
| GET | `/api/schema/diffs` | 历史结构比对（轻量摘要） |
| GET | `/api/schema/diff/{id}` | 比对摘要 + 每表变更计数 |
| GET | `/api/schema/diff/{id}/table?key=schema.table` | 单表完整差异 |
| POST | `/api/schema/script` | 生成结构变更脚本并保存 |
| POST | `/api/schema/apply/prepare` | 预检查并签发确认令牌 |
| POST | `/api/schema/apply` | 带令牌执行结构同步（后台任务） |
| GET | `/api/scripts` / `/api/scripts/{id}` / `/api/scripts/{id}/download` | 脚本列表 / 详情 / 下载 |
| POST | `/api/data/tables` → GET `/api/data/tables?oldProfileId=&newProfileId=` | 两库同名表清单（过滤视图，统计仅旧库/仅基准库） |
| POST | `/api/data/diff` | 发起数据比对（后台任务） |
| GET | `/api/data/diffs` / `/api/data/diff/{id}` | 历史数据比对 / 摘要 |
| GET | `/api/data/diff/{id}/rows?table=&change=&offset=&limit=` | 行级差异分页 |
| POST | `/api/data/script` | 生成数据同步脚本 |
| POST | `/api/data/apply/prepare` / `/api/data/apply` | 数据同步准备 / 执行 |
| POST | `/api/copy/preflight` | 复制库预检查（返回 CopyPlan：复制方式/表/视图/库大小/阻塞问题/建议备份路径） |
| POST | `/api/copy/prepare` | 预检查 + 签发确认令牌 |
| POST | `/api/copy/execute` | 带令牌执行备份还原复制（后台任务；body 需含与 prepare 相同的请求字段 + `token`） |
| GET | `/api/databases?profileId=` | 数据库列表 |
| POST | `/api/copy/add-profile` | 为复制出的新库创建连接配置 |
| POST | `/api/guide/create` | 创建合并引导会话（body `{mode:COPY\|EXISTING\|HISTORY}`），返回初始化后的引导 |
| GET | `/api/guides` / `/api/guide/{id}` | 引导历史列表 / 详情（阶段、目标库、结构/数据语句数、导出信息、时间线与告警） |
| PATCH | `/api/guide/{id}` | 更新引导的目标库/基准库/比对结果/阶段等 |
| GET | `/api/databases?profileId=` | 源连接下的数据库清单（引导 COPY 方式选择备份源库用） |
| POST | `/api/guide/{id}/structure` | 结构合并：生成并保存结构脚本；`execute=true` 时同时在待升级库执行（后台同步执行） |
| POST | `/api/guide/{id}/data` | 数据合并：生成并保存数据脚本；`execute=true` 时执行（可选「整库单事务」） |
| POST | `/api/guide/{id}/precheck-data` | 唯一键预检：返回将插入行在待升级库中与唯一约束冲突的表/索引/样例（界面在执行数据合并前调用；`execute=true` 且未带 `ignoreUniqueConflicts=true` 时服务端也会兜底拦截） |
| POST | `/api/guide/{id}/finalize` | 整体导出：拼接结构+数据脚本、可写正式目标库名与 `USE`、数据-only 时可拼接历史结构脚本 |
| GET | `/api/guide/{id}/script/{kind}` / `/api/guide/{id}/final` | 下载单步脚本（structure/data）或最终整体脚本 |
| GET | `/api/guide/structure-sources` / `DELETE /api/guide/{id}` | 可拼接的结构脚本来源列表 / 删除引导（仅本地文件） |
| POST | `/api/merge/prepare` | 用 `schemaDiffId` + `dataDiffId` + `targetProfileId` + 两个 selection 生成合并步骤并签发令牌 |
| POST | `/api/merge/execute` | 带令牌执行合并（后台任务；结构整体回滚、数据按表提交，数据步骤前会按新结构重新比对） |
| GET | `/api/merge/runs` / `/api/merge/run/{id}` | 历史合并记录 / 详情（含步骤、语句数、影响行数） |
| POST | `/api/merge/run/{id}/export` | 生成正式合并脚本并落盘（返回行数/语句数/下载地址） |
| GET | `/api/merge/run/{id}/script` | 下载正式合并脚本 `.sql` |
| GET | `/api/merge/run/{id}/report?format=md\|html\|doc` | 下载本次演练报告：默认 `.md`，可选 `.html`（可打印/另存 PDF）或 `.doc`（Word）；内容含基本信息/数据库拓扑/步骤/结构差异/数据差异/复验/风险/执行清单/签字栏 |
| POST | `/api/merge/batches` | 把多次成功演练合并导出成一份带中文段落说明的完整脚本，并落盘为可追溯的「批次记录」（校验同基准库/同目标库，重复语句自动去重） |\n| GET | `/api/merge/batches` | 合并导出批次列表（段落数/语句数/大小/正式执行目标） |\n| GET | `/api/merge/batch/{id}/script` | 下载某个合并导出批次的完整脚本 |\n| POST | `/api/merge/batch/{id}/delete` | 删除合并导出批次（只删本地记录与脚本，不动数据库） |
| POST | `/api/merge/run/{id}/delete` | 删除合并记录与脚本（不影响数据库） |
| GET | `/api/jobs` / `/api/jobs/{id}` | 任务列表 / 详情 |
| POST | `/api/jobs/{id}/cancel` | 取消任务 |
| GET | `/api/audit/files` / `/api/audit?file=&level=&q=&limit=` | 审计文件 / 记录 |
| GET | `/api/cleanup/summary` | 本地数据占用与分类明细 |
| POST | `/api/cleanup/delete` | 删除指定分类的条目（body `{category, ids, all}`） |
| POST | `/api/cleanup/purge` | 一键清理可清理分类（body `{includeAudit}`） |

---

## 9. 支持矩阵与已知限制

| 数据库 | 结构读取 | 数据比对 | DDL 生成 | 结构/数据同步 | 备份还原副本 |
| --- | --- | --- | --- | --- | --- |
| SQL Server 2012+ | 完整（已在 SQL Server 2022 实测） | 完整 | 完整 | 完整（单事务回滚） | 完整（同实例，物理备份还原） |
| MySQL 5.7/8.x | 完整 | 完整 | 支持 | 支持（DDL 隐式提交，失败回滚不完整） | 不支持 |
| PostgreSQL 12+ | 完整 | 完整 | 支持 | 支持 | 不支持 |
| Oracle 12c+ | 完整 | 完整 | 支持 | 支持（DDL 隐式提交） | 不支持（需 DBA 用 RMAN 等自行复制） |

已知限制：

- 仅 SQL Server 做过真实数据库全链路验证；MySQL/PostgreSQL/Oracle 的读取/生成逻辑按方言实现并有单元测试，但未在真实实例上 E2E（无本地实例）。
- 数据比对要求表有主键；无主键时退化为「全非空唯一索引」，再没有则标记为「无键」并跳过逐行比对（界面会提示）。
- 无主键/大表、或超过 `data-diff-max-rows-per-table` 的表会被截断并提示。
- 二进制列在生成脚本时超过 64 字节会截断（提示 warnings）；计算列、IDENTITY 属性变更不支持自动迁移（会生成提示并跳过）。
- 表结构页两个开关的语义：「允许删除对象」只控制**净删除**（待升级库多出的表/列/视图/索引/约束）；索引与约束的**定义变更**属于「先删后建、随即重建」，净效果是修改对象，只受「允许破坏性变更」控制（默认开启）。因此 CHECK 约束表达式变化时，默认配置即可生成 `DROP CONSTRAINT` + `ADD CONSTRAINT` 两条语句。
- 视图按定义文本归一化后比对（换行/缩进/空白/大小写/结尾分号/`CREATE VIEW` 头部的架构前缀与方括号写法差异视为一致）。
- 数据比对采用「按键列有序的流式 merge-join」；为保证数据库排序与比较器顺序一致，SQL Server 键列排序强制 `COLLATE Latin1_General_BIN` 并按二进制比较（否则大小写不敏感排序会产生成对的假 INSERT/DELETE）；两侧连接方言不同时退化为全行哈希比对并在结果里给出 warning。
- 备份还原副本只支持 **同一 SQL Server 实例**内的备份+还原（跨实例的 .bak 传递需要共享存储或手工拷贝，工具会给出阻塞提示）；只拷整库，不能选表。
- 备份还原会按源库的实际文件布局生成 `MOVE` 目标（多数据文件自动编号为 `副本名.mdf` / `副本名_1.ndf` … / `副本名_log.ldf`），全部落在目标实例的默认数据/日志目录；`.bak` 默认保留在实例备份目录（可自定义路径），便于回滚。
- **合并引导**：COPY 方式复用「备份还原副本」能力（要求同实例）；引导执行合并时也只接受**「旧库副本」**的可写连接，正式旧库永远只读；HISTORY 方式直接复用已有比对结果、不重新比对；最终导出脚本的「正式目标库名」仅写入脚本头（或生成 `USE`），不会在导出时连接正式库。
- 合并向导只接受类型为**「旧库副本」**的可写连接（备份还原产生、并绑定来源正式旧库）；「正式旧库」「基准库」「其他连接」都会被拒绝。正式旧库的合并只能由 DBA 用导出的脚本执行（脚本头自动带出副本关联的正式执行目标）。
- 合并向导的数据步骤默认**只同步插入/更新**，不删除目标库多出的行（删除行需显式开启「同步待删除」）；结构步骤为单事务全有或全无，失败整体回滚。
- 合并向导在执行数据步骤前会按合并后的新结构**重新比对一次数据**（避免「结构合并前采集的数据差异」遗漏新增列导致 UPDATE 不含新列的问题）；重新比对失败时会回退到原差异并告警。
- 数据同步会按目标库 `sys.foreign_keys` 做外键拓扑排序，并对「父子表都在同步范围」的外键临时 `NOCHECK`、同步后 `WITH CHECK CHECK` 恢复（存在外键环时必需）；若父表不在范围，失败信息会提示把父表一并加入。
- 结构/数据同步为「单表/整体事务 + 失败回滚」，MySQL/Oracle 的 DDL 隐式提交无法整体回滚，执行前请务必先在副本上演练。
- **中英双语**为「界面文案翻译」：连接名、库名、表名、字段名、行内容、后端返回的异常原文与审计详情等**数据值不翻译**（保持原样便于排查）；因此英文界面里出现中文大概率是数据值。目前仅内置中文与 English，其它语言可通过在 `static/js/i18n.js` 追加字典（如 `ZH_JA`）扩展；新增/改动界面文案时需同步补字典，否则该条会回退显示中文。

---

## 10. 自测与验证记录

**单元/集成测试**：`mvn -o test` → `Tests run: 211, Failures: 0, Errors: 0`（安全白名单 48、备份还原语句白名单 16、结构差异 13、数据差异 11、DDL 生成 20、元数据读取 18、脚本库 10、Web 工具 13、进度缩放 5、引导/批次/清理/视图头归一化回归等）。

**真实库只读 E2E（SQL Server 2022，scc 1166 表/385 视图，scc_2 1168 表/380 视图）**：

- 结构比对：1,553 对象，约 43 秒；结果 `新增 2 张表 / 删除 5 张视图 / 定义不同 9 张 / 一致 1,537`，字段 +5 / 索引 0 / 约束 +2~4 / 破坏性 5 —— 与人工核对一致（PICK_ROBOT_STATION 新增 AREA/MODE、SCC_REEL_TASK_GROUP 系列各 +1 列、COR_STO_FACILITY 默认值变化等）；系统自动命名（PK__/DF__）噪音经三阶段语义匹配后归零。
- 数据比对：3 张表，约 1.5 秒；总差异 `待插入 5,716 / 待更新 19,987 / 待删除 13,097`，行级分页与脚本生成一致。
- 脚本导出：结构脚本 7 条（CREATE 5 · ALTER 2）含 `DECLARE/sp_executesql` 动态删默认约束；数据脚本 238 条 INSERT，日期时间/字符串转义正确。
- 写路径 E2E（全部在 `dbm_test_*` 临时库，验证后 `DROP`）：复制库创建 1,166 表 / 385 视图 / 145,020 行（43.9 秒）；结构同步成功路径（CREATE TABLE + CREATE INDEX）与失败回滚路径（外键指向未复制表 → 整体回滚）均验证；数据同步 238 行 INSERT 成功。
- 复制页 UI 全流程：预检查 → 危险确认（输入库名）→ 执行 43.9 秒 → 完成卡片 → 最近任务表刷新，全部通过。

### 10.1 升级演练 E2E（2026-10-30，`scc` → 副本 `dbm_test_r6`）

- 复制：源连接 `p1` / 源数据库 `scc` → 目标服务器 `p2` 所在实例，副本 `dbm_test_r6`，计划 1,166 表 / 385 视图 / 145,020 行；执行 45.6 秒成功，日志「1166 张表、视图 384 个、数据 145020 行（跳过 1 个依赖未复制对象的视图）」。
- 副本保真度：以 `scc` 为基准、副本为待写入做全库结构比对 → 1,551 对象中 **1,550 完全一致**，唯一差异是依赖表值函数 `WCR_INV_AGG_INV_PER_SKU_CHK_FN` 的视图（函数不在复制范围，日志已明确列出）。
- 演练比对（基准=`scc_2`，待写入=副本）：17 张差异对象 = 目标库缺失 3（`PICK_ROBOT_REEL_TYPE_MAP`、`SCC_BIDIRECTIONAL_PORT_CONTROL` 两张新表 + 上述跳过视图）、目标库多出 5（旧库的 `*_30DAYS_COUNT_V` 报表视图，仅在允许删除时 DROP）、定义不同 9（`PICK_ROBOT_STATION` 新增 AREA/MODE + CHECK、`SCC_REEL_TASK_GROUP` 系列各 +1 列、`COR_STO_FACILITY` 默认值、`ASRS_FAULT_TIME_V` 视图别名等），与人工核对一致。
- 数据演练（同方向，2 张示例表）：待插入 240 / 待更新 2 / 待删除 2,010（删除默认不同步）。
- 为副本自动建连接：`POST /api/copy/add-profile` → 新可写连接（角色「其它」）→ 连接测试 healthy。

### 10.2 物理备份还原 E2E（2026-10-30）

- `bayerArchive`（1,500 MB 分配大小）→ 副本 `dbm_test_phys1`：预检查 1,189→修正后 1,211 表 / 368 视图、备份文件 8.8 MB，执行 **1.5 秒**；还原后 ONLINE、排序规则一致、1,500 MB、1211 表/368 视图，文件 `dbm_test_phys1.mdf` + `_1.ndf` + `_log.ldf`（MOVE 生效）。
- `scc`（5,000 MB 分配大小、8 个数据文件）→ 副本 `dbm_test_phys2`：建议备份文件 32.6 MB，执行 **3.8 秒**；还原后 ONLINE、排序规则 `SQL_Latin1_General_CP1_CI_AS` 一致、5,000 MB、**1,166 表 / 385 视图**、`dbo.SCC_TASK` 行数 2010 = 源库 2010；8 个数据文件全部按 `副本名[_n].ndf` + `副本名_log.ldf` 重命名落位。
- UI 全流程（CDP 截图 `.verify/ui/round7/`）：复制页（复制方式下拉 + 备份文件路径 + 源数据库下拉）→ 预检查面板（复制方式/备份文件/整库内容/库大小）→ 危险确认弹窗（显示真实备份路径，输入副本名）→ 完成卡片（显示备份文件保留位置 + 「为副本创建连接配置」）→ 最近任务表 3.9 秒成功。
- 复验后清理：`DROP DATABASE dbm_test_phys1/dbm_test_phys2/dbm_test_ui_phys`，删除测试 `.bak`，服务器数据库恢复为原有集合。

### 10.3 升级合并 E2E（2026-10-31，`scc_2` 合并进 `scc` 的物理副本）

在 `scc` 的全新物理副本 `dbm_test_m2` 上完整跑通「备份还原副本 → 结构/数据比对 → 合并向导一步合并 → 差异归零 → 导出正式脚本」：

- 备份还原副本：源连接 `p1` / 源数据库 `scc` → 目标实例，副本 `dbm_test_m2`，计划 1,166 表 / 385 视图 / 5,242,880,000 字节（分配大小）。执行 **4,097ms** 成功（`BACKUP WITH COPY_ONLY` + `RESTORE WITH MOVE`）。
- 结构比对（基准=`scc_2`，待升级=副本）：1,553 对象，**40,122ms**；结果 `新增 5（5 个 *_30DAYS_COUNT_V 视图）/ 删除 2（两张新表）/ 定义不同 9 / 一致 1,537`，列 -5/-1 改、约束 -2/+4、破坏性 7。
- 数据比对（13 张外键闭包表）：**858ms**，9 张表有差异 → 待插入 395 / 待更新 48 / 待删除 2,056（删除默认不同步）。
- 合并向导：prepare 生成 `结构 27 条 + 数据 443 行`（结构允许删除/破坏性变更，数据只做插入+更新），危险确认后执行 → job **SUCCESS 1,822ms**；step1 SCHEMA 27 条整体提交，step2 DATA 443 行按表提交；执行过程中自动按新结构重算数据差异（dataDiffId 由 `ddffb12bae5cc14bac` 刷新为 `ddbaa9a88711a34b02`），因此新增列 `AREA`/`MODE` 等 UPDATE 被正确包含。
- 收敛复验：结构比对 **1,548 对象、added/removed/modified 全 0**（38,583ms）；数据比对 **待插入 0 / 待更新 0 / 待删除 2,056**（615ms，剩余删除是副本里旧库独有的历史数据，按「不删行」策略保留）。
- 正式脚本导出：**295,715 字符 / 639 行 / 498 条语句**（结构 27 + 数据 443 + 外键禁用/恢复各 11 条），头部含基准库/目标库/两个比对 ID/4 条执行说明，步骤与工具执行完全一致。
- UI 全流程（CDP 截图 `.verify/ui/round8/`）：准备（比对结果下拉 + 目标库 + 选项）→ 审阅（写入位置/注意事项/两步语句数与行数/确认令牌）→ 合并成功后结果卡（步骤状态、耗时、导出按钮）→ 历史合并记录。
- 演练结束清理：`DROP DATABASE dbm_test_m1/dbm_test_m2`、删除演练连接、删除 `.bak`、清空本地 `data/diffs|datadiffs|merge-runs|scripts`，服务器数据库恢复为原有集合。

### 10.4 连接类型 / 副本关联 / 演练报告 / 合并导出 E2E（2026-10-31）

在 `scc` 的全新物理副本 `dbm_test_m3` 上验证本轮新增能力（全部通过）：

- 备份还原副本：源连接 `p1` / 源数据库 `scc` → 副本 `dbm_test_m3`，计划 1,166 表 / 385 视图 / 5,242,880,000 字节；执行 **3,937ms** 成功。
- 副本连接自动关联：`POST /api/copy/add-profile` 带 `parentProfileId=p1` → 生成 `role=REPLICA`、`parentProfileId=p1`、`mergeTarget=true`、`writable=true` 的连接；「连接管理」卡片显示「旧库副本」徽标 + 来源正式旧库 `scc（旧库 · 待升级）` + 副本创建时间 + 备份文件。
- 合并目标限制：`/merge` 的「待升级库」下拉只列出 `mergeTarget=true` 的旧库副本；准备/执行/导出三条路径都会经过 `requireReplicaTarget`，正式旧库、基准库、其他连接一律拒绝（「合并演练只能对「旧库副本」执行」）。
- 结构比对（基准 `scc_2` → 副本）：1,553 对象、**38,344ms**，新增 5 / 删除 2 / 定义不同 9 / 一致 1,537（列 -5/+1 改、约束 -2/+4、破坏性 7）。
- 数据比对（13 张外键闭包表）：**669ms**，待插入 395 / 待更新 48 / 待删除 2,056。
- 合并演练 1（不勾选「允许删除对象」）：prepare 结构 16 条 + 数据 443 行 → 执行 **SUCCESS 1,115ms**（结构整体提交、数据按表提交）；执行中按新结构重算数据差异，`dataDiffId` 刷新为 `dd3be6a77650a84279`。
- 正式脚本导出：**287,760 字节 / 615 行 / 487 条语句**；脚本头自动写入 `-- 正式执行目标: scc（正式旧库，由 DBA 执行；执行前请先备份）`，并含 5 条执行说明。
- 演练报告：`GET /api/merge/run/{id}/report` → **Markdown 3,713 字符 / 132 行**，含 9 个章节（基本信息、数据库拓扑、演练步骤与结果、结构差异摘要、数据差异摘要、合并后复验、风险与注意事项、正式执行清单、签字确认）。
- 第二段演练（模拟分批）：在副本上删除一个视图制造小差异 → 结构比对 → prepare 结构 1 条 → 执行 **SUCCESS 127ms**；随后勾选 2 条成功演练「合并导出脚本」→ **287,738 字符 / 654 行**，头部含目录（第 1 段/第 2 段 + 执行时间 + 记录号）、中文段落标题、每段「步骤 1 结构合并 / 步骤 2 数据合并」，重复语句自动去重并注释；错误路径（记录不存在/非成功记录）返回 400 中文提示。
- 全量收敛：再允许删除对象合并一次（结构 11 条，`SUCCESS 236ms`）→ 结构比对 **1,548 对象 added/removed/modified 全 0**；数据比对 **待插入 0 / 待更新 0 / 待删除 2,056**（副本里旧库独有历史行按「不删行」策略保留）。
- UI 验证（CDP 截图 `.verify/ui/round10/`）：连接管理四类型卡片与副本编辑表单（来源正式旧库/源库名/备份文件）、合并页「待升级库」只列副本、历史记录复选框与「合并导出脚本（已选 N 条）」按钮。
- 演练结束清理：`DROP DATABASE dbm_test_m3`、删除副本连接、删除 `.bak`、清空本地 `data/diffs|datadiffs|merge-runs|scripts`，服务器数据库恢复为原有集合（无 `dbm_test_*`）。

### 10.5 外观增强与中英双语验证（2026-11-04）

- 全量构建（含测试）`build.ps1` → EXIT=0，`Tests run: 211 / Failures 0 / Errors 0`；dist（含内置 JRE）重新打包并启动，`/` 及 11 个页面均 200。
- 暗色 / 紧凑 / 英文三态：CDP 截图为 `.verify/ui/ui-r7/`（`light-dashboard.png`、`dark-dashboard.png`、`dark-compact-en-dashboard.png`、`reload-persist.png`、`en-connections.png`、`en-cleanup.png`、`en-help.png` 等）。
- 持久化与免刷新同步：切换后 `localStorage` 立即写入；刷新后主题/密度/语言保持（`reload-persist.png`）；已打开的标签页通过 postMessage 即时同步，外壳与嵌入页的 `data-theme`/`data-density`/`<html lang>` 一致。
- 英文覆盖：11 个页面（`/ /schema /data /guide /copy /merge /connections /jobs /audit /help /cleanup`）在 English 下扫描正文中文残留 **0**（`document.title` 均已本地化，如 `Dashboard · DBMerge`），中文模式下无英文残留；i18n 引擎自检 1051 条字典、fake-DOM 101/101 PASS、1553 行表格切换 6ms/3ms。
- 自绘图标：109 个 16px symbol + 121 条 data-URI mask 映射，Chrome 实测 121 个图标全部可见；仓库在用图标 101/125 走自绘、其余 24 个回退 Bootstrap Icons。

### 10.6 唯一键冲突检测与裁决 E2E（2026-11-06，issue #7–#11）

- 数据比对 `ddcb00156ee0364724`（基准 `scc_2` → 待升级库 `scc_merge_test`，1168 表 / 2,422,149 插入）自动检测 + 手动重检测结果一致：**3 张表 / 322 行**（`MFC_COR_CONNECTION_LU_TYPE` 236、`MFC_COR_CONNECTION_ONLY_DEST` 51、`MFC_COR_LOC_FUNCTION_GROUP` 35），检查 37/37 张候选表，单次约 5 秒。
- 筛选唯一索引：`IDX_U_MFC_COR_LOC_FUNCTION_GROUP_LOCATION_FUNCTION_GROUP` 的 `filter_definition=([FUNCTION_GROUP] IS NOT NULL)` 被正确纳入，检测行数由误报 357 → 322，脚本 WHERE 形如 `... AND [FUNCTION_GROUP] = 'INFO_TU' AND ([FUNCTION_GROUP] IS NOT NULL)`。
- 裁决：LU_TYPE / ONLY_DEST 整组 `UPDATE_BY_UK`，LOC_FG 整组 `REMAP_PK`；未裁决时 `POST /api/guide/{id}/data` 返回 400 并列出未裁决组，裁决后放行。
- 执行（副本 `scc_merge_test`，含冲突表外键父闭包共 21 张表）：`statements=534 affected=468 elapsed≈1.1s`，无唯一键/外键错误；行数 `LU_TYPE 915→960`、`ONLY_DEST 190→211`、`LOC_FG 150→159`，与「插入数 − 冲突行数」完全吻合；`LOC_FG` 目标 PK 25 被删除、基准 PK 44 按 REMAP 插入且列值来自基准；唯一键样本行数均为 1（无重复）。
- 纯键映射表（LU_TYPE / ONLY_DEST）无「非主键、非唯一键」列，UPDATE_BY_UK 记为 warning「除主键/唯一键外没有可更新列，唯一键裁决跳过该行」，目标行保持不变（等效消费该 INSERT）——脚本与界面执行行为一致。
- 单测：`ConflictAdjudicationServiceTest`（6）、`UniqueKeyConflictDetectionServiceTest`、`DataScriptServiceImplConflictTest`（含 filtered index 断言）；全量 `build.ps1` → `Tests run: 228 / Failures 0 / Errors 0`。
- 截图与记录：`.verify/ui/ui-r11/conflict-rows.png`、`conflict-row-modal.png`、`data-conflict-notice.png`。

### 10.7 业务唯一键行匹配 E2E（2026-11-09，issue #15）

- 背景：`scc` 物理备份还原出的 `scc_merge_test` 与 `scc_2` 之间 IDENTITY 主键整体重排。修复前 `dbo.MFC_COR_CONNECTION_LU_TYPE` 报 `Cannot insert duplicate key`（同一业务行在主键对齐下被误判为「新增 + 删除」）。
- 单表验证（diff `ddbf0b3140c454459e`，`matchMode=BUSINESS_KEY`、`UC_M_CONNECTION_LU_TYPE(MFC_COR_CONNECTION, LOAD_UNIT_TYPES)`）：1,154 基准行 vs 915 目标行 → **913 行按业务键配对成功（unchanged）、待插入 241、待更新 0、待删除 2**；样本中 929/930 ↔ 688/689 已配对，不再出现在增删集合；唯一键预检 `conflicts=0`。
- 脚本：243 条语句（241 INSERT + BEGIN/COMMIT），`INSERT` 省略 IDENTITY 列 `ROWID`，段落带「匹配依据：唯一键 UC_M_CONNECTION_LU_TYPE(...)」。
- 真实执行（副本 `scc_merge_test`，单表 `dbo.APP_UM_USER`，`matchMode=BUSINESS_KEY` / `UC_A_USER1(USER_NAME)`）：比对 → 准备（插入 0 / 更新 1 / 删除 0）→ 执行 job `j6839d5b02ad5` SUCCESS「数据同步完成，影响 1 行」（整库单事务已提交）→ 再次比对同表：**待更新 0**（待删除 2 因未启用删除同步保留，属预期）。
- 旧结果守卫：对无 `matchMode` 的历史 diff 调 `/api/data/apply/prepare` 返回 400「该比对结果由旧版按主键生成，请重新比对后再执行」。
- 单测与全量构建：263 tests / 0 failures / 0 errors；截图 `.verify/ui/ui-r14/match-data-page.png`（列表内「匹配：UC_A_USER1 / 匹配：主键」徽标与 amber 提示）。

**UI 迭代记录**：功能迭代 round0–22（详见 `.verify/ui/ROUNDS.md`，截图在 `.verify/ui/round*/`）；此后进行了一轮完整 UI 重设计（5 轮：基座/数据界面/流程浮层/交互响应式/全局审计，截图在 `.verify/ui/ui-r1/`、`ui-r2/`、`ui-r3/`、`ui-r5/`），随后交付 4 项增强（暗色主题 / 紧凑密度 / 骨架屏与空态插画 / 自绘图标）与中英双语（截图 `.verify/ui/ui-r7/`）。

---

## 11. 常见问题

**Q：为什么对旧库执行任何写操作都会失败？**
这是设计目标。旧库角色强制只读 + 只读连接代理 + SQL 白名单三层拦截；需要改数据请对副本库操作。

**Q：提示「无法解密已保存的密码」？**
`data/secret.key` 被替换或删除。到「连接管理」重新输入密码保存即可（旧密文无法恢复）。

**Q：复制库被拒绝？**
检查新库名是否命中 `protected-databases`、是否合法命名、目标服务器是否有建库权限、目标库是否已存在（需勾选「已存在则删除重建」并重新预检查）。

**Q：比对很慢/内存占用高？**
结构采集为逐表读取元数据，全库 1500 对象约 20~60 秒；数据比对为流式逐行比对+落盘，内存只保留预览。可在「任务中心」查看进度并取消。

**Q：15050 被占用？**
修改 `application.yml` 的 `server.port` 后重新打包，或启动时 `--server.port=15051`。

**Q：怎么切暗色主题 / 紧凑模式 / 英文？**
顶栏右侧三枚开关：月亮/太阳（主题）、滑杆（密度）、中/EN（语言）；选择会记住（localStorage），刷新和重开浏览器都保留，已打开的标签页也会即时同步。

**Q：提示「唯一键冲突」但主键明明不同？**
如果表有合格的业务唯一索引，数据比对现在会优先按它配对（例如 LU_TYPE 按 `MFC_COR_CONNECTION + LOAD_UNIT_TYPES`），主键不同但业务键相同的行会被判为同一行，不再进入增删。只有「基准新增行与目标库已有行共用同一业务键」时才算真冲突：每次数据比对后自动做一次只读检测，结果写在比对结果里；到「合并引导 → 数据合并」的「唯一键冲突裁决」面板可整组或逐行选择「按唯一键更新」或「主键重映射」。未裁决的冲突会阻止执行合并；裁决同时用于导出脚本与界面执行。

**Q：副本是备份还原出来的，主键和旧库不一致，比对结果还能用吗？**
可以。工具按业务唯一键配对，UPDATE/DELETE 使用目标库当前主键定位，INSERT 在 IDENTITY 表上省略主键。旧版本生成的比对结果不含匹配信息，脚本导出/执行/预检会提示「该比对结果由旧版按主键生成，请重新比对后再执行」，重新跑一次比对即可。若某张表没有可用业务唯一键，表名旁会显示 amber 提示「按主键匹配」，这种表在 IDENTITY 主键重排时仍可能误判，建议人工复核。

**Q：裁决后为什么提示「除主键/唯一键外没有可更新列」？**
某些表是纯键映射表（只有主键和唯一键列），「按唯一键更新」没有可写的列，工具按 warning 跳过该行（等效于消费掉这条 INSERT），目标行保持原样；这属于预期行为，不是失败。

**Q：切到 English 后个别地方还是中文？**
界面文案已全量翻译；仍显示中文的通常是**数据值**（连接名、库名、表名、字段名、行内容、审计详情/后端异常原文）或本版本之后新增、尚未补字典的文案。前者属预期（数据值保持原样），后者在 `static/js/i18n.js` 补一条即可；其它语言（日/韩等）可后续按同一机制追加字典。

---

*构建产物：`target/dbmerge.jar`。数据目录：`./data`（相对启动工作目录）。*













