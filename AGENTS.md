# DBMerge 仓库说明

DBMerge 是一个面向数据库升级场景的表结构与数据比对工具（Spring Boot 3 + Thymeleaf 单体，离线可运行）。

- 构建：`.\build.ps1`（默认含测试）；快速构建：`.\build.ps1 -SkipTests`
- 运行：`dist\run.bat` 或 `dist\jre\bin\java.exe -jar dist\dbmerge.jar`（工作目录 `dist`）
- 端口：`http://127.0.0.1:8090`
- 关键约束：源库（`scc` / `scc_2`）永远只读，任何写操作只能发生在显式指定的目标库或副本库。
- 要求： 所有回到都使用中文
## Agent skills

### Issue tracker

Issues and specs are tracked in GitHub Issues (`masteryanai/DBMerge`) via the `gh` CLI. See `docs/agents/issue-tracker.md`.

### Triage labels

Default canonical triage vocabulary: `needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`. See `docs/agents/triage-labels.md`.

### Domain docs

Single-context: one `GLOSSARY.md` plus `docs/adr/` at the repo root. See `docs/agents/domain.md`.