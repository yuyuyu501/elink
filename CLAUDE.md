# Elink · Claude 工作规则

@AGENTS.md

以上 `AGENTS.md` 为通用项目规则。本文件只补充 Claude 的发布流程；两者冲突时以本文件为准。

## 工作流

```yaml
workflow:
  local_change: 1
  test: 1
  git_sync: 1
  server_update: 1
```

每完成一次代码更新，都依次执行：本地验证 → 升版本 → 提交并推送 → 推送标签触发云端打包 → 核对 Release。用户在其他电脑上直接从 GitHub Releases 下载测试，不需要搬运代码。

以下情况不触发发布：只回答问题、只写计划书（`docs/`，见 AGENTS.md）、只改 `CLAUDE.md` / `AGENTS.md`。这类改动随下一次发布一并提交。

## 1. 本地验证

- 按 AGENTS.md 执行 `python -m scripts.check`。Claude 的 Linux 沙箱缺少 Qt 运行库，无法执行时须在汇报中写明，不得声称已通过。
- 正式门槛是云端工作流：`scripts.package_windows` 会执行回归测试、PyInstaller 构建和 EXE 自检。

## 2. 版本号与发布说明

- 版本号取最新 `v*` 标签，补丁位加 1（如 `0.6.24` → `0.6.25`）。用户另行指定时按用户要求。
- 同步修改三处：`pyproject.toml` 的 `version`、`frontend/desktop/__init__.py` 的 `__version__`、新建 `releases/v<version>.md`。
- 发布说明沿用已有格式：标题 `# Elink <version>`，正文用中文短句列出本次面向用户的变化，不写内部过程。

## 3. 提交与推送（在沙箱中操作 Git 的注意事项）

- 工作区在 Windows 上，沙箱里的 git 会把大量文件显示为“已修改”，实际只是 CRLF 差异。所有 git 命令都加 `-c core.autocrlf=true`；提交前用 `git -c core.autocrlf=true status --porcelain` 确认真实改动。
- 只 `git add` 本次修改的具体文件，不用 `git add -A` / `git add .`，也不提交 `*.egg-info`、`out/`、`dist/`。
- `releases/` 被 `.gitignore` 忽略，发布说明须用 `git add -f releases/v<version>.md`。
- 提交作者沿用仓库最近一次提交的作者（`git log -1 --format='%an <%ae>'`），用 `-c user.name=... -c user.email=...` 传入，不修改全局配置。
- 提交信息沿用现有风格：`Release Elink <version> with <简要英文说明>`；再打附注或轻量标签 `v<version>`，指向这次提交。
- 推送：`git push origin main` 后再 `git push origin v<version>`。
- 沙箱没有 GitHub 推送凭据。推送因认证失败时，停在“已本地提交并打标签”这一步，把需要在 Windows 上执行的命令原样交给用户，不报告发布完成。
- 操作结束后确认 `.git/index.lock` 没有残留；有残留就删除，否则会挡住用户自己的 git 操作。

## 4. 云端打包与 Release 核对

- 标签推送后由 `.github/workflows/windows-release.yml` 构建并发布，不在本地手工制作正式安装包。
- 核对该标签对应的工作流运行成功，并确认 Release 含便携 ZIP、安装包、`SHA256SUMS.txt`、`verification.json` 四个资产。
- 工作流失败时：修复问题，用下一个补丁版本重新发布；不移动、不删除已推送的标签。
- 资产下载回本地 `dist/<version>/` 并核对 SHA-256，按 AGENTS.md 第 6 步执行。

## 5. 汇报

完成后告诉用户：版本号、提交哈希、Release 链接（`https://github.com/yuyuyu501/elink/releases/tag/v<version>`），以及哪些验证实际执行过、哪些没能执行。
