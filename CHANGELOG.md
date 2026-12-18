# 更新日志 · Changelog

这里记录正式版、预发布版和早期开发版本。各版的构建、安装和真机验证结果应分别核对。

## 未发布

- 支持命名新卷、挂载独立系统卷，升级和换镜像时提醒系统卷重建。删除容器可选择一并清理独占挂载来源。

- 容器页支持从备份恢复为独立的已停止容器，保留根文件系统、启动配置和挂载数据。增加归档校验、分阶段进度、取消和失败清理。
- 缩减容器卡片高度，合并名称与状态行。镜像搜索移至筛选栏右侧，占可用宽度的三分之一。
- 首页操作、拉取、提交和 MCP 启动恢复统一处理可恢复异常。写日志失败时仍显示原错误。
- 新导入的 Docker 和 OCI 镜像离线刷新大小，保留摘要及启动配置。旧导入记录缺少来源标记，仍可能遇到 MANIFEST_UNKNOWN。
- 修复拉取 Alpine 后点击创建容器时的闪退。短任务结束时等待前台服务完成启动，再处理停止请求。用户已在真机确认修复。
- 新增带挂载数据的容器备份导出、MCP 服务地址复制。拉取完成后重新核对镜像，增加主线程异常摘要。
- 编辑器支持预览上次保存前的启动配置。日志页可导出脱敏诊断摘要。终端草稿支持方向键及 Home、End 移动光标。
- 计入待恢复容器的卷引用，防止误删。文件列表跨页出现重复路径或数量变化时提示刷新。
- 卷设置支持核对并恢复已完整写入的中断容器，或归档无残留的任务。文件管理器增加分类提示和处理建议。
- 文件浏览器和 MCP 文件列表跳过无法用 UTF-8 表示的文件名，显示跳过数量，并检查每页的重复路径。
- 修复 MCP 空闲时修改权限触发前台服务的问题。设置首页可提示 MCP 配置读取失败。
- 卷设置页面列出没有对应容器目录的中断创建任务，保留原始记录。

## 0.0.1 · 版本码 19

- 首个使用项目发布证书的 ARM64 正式版。保留 `v0.0.1-beta` 和该版本的无签名附件。
- 版本标签与通过检查的主分支匹配后自动签名。发布前核对 APK v2/v3 签名、证书指纹、原生库和许可材料。
- 更新中英文安装说明，区分文件校验值和发布证书指纹。旧版签名不一致时请先在应用外备份数据。
- [发行说明](docs/RELEASE-0.0.1.md) · [测试记录](docs/VALIDATION-0.0.1.md) · [真机验收](docs/NATIVE-VALIDATION-0.0.1.md)

First signed release. Back up data before switching from a debug or self-signed beta build. The original beta remains available.

## 0.0.1-beta · 版本码 18 · 2026-12-16

首次使用对外版本号。后文的 0.6 和 0.5 系列为内部开发记录。发布附件为未签名的 ARM64 APK、对应源码和 SHA-256 清单。安装前需要签名。

- 调整容器创建中断后的恢复流程和卷引用核对，处理积压的创建任务。
- 调整终端自然退出时的尾部输出处理，以及无提示符会话的输入状态。
- 将 MCP 文件分页与核心统一到每页最多 500 项。
- [测试结果](docs/VALIDATION-0.0.1-beta.md) · [设备验收](docs/NATIVE-VALIDATION-0.0.1-beta.md) · [发行说明](docs/RELEASE-0.0.1-beta.md)

This first beta uses a new version sequence. It includes container recovery, terminal and pagination fixes. The ARM64 APK requires signing before installation.

## 0.6.0-beta.1 · 版本码 17 · 历史内部候选

- 沿用现有 debug 签名，尚未正式发布。使用其他密钥构建的同包名 APK 可能无法直接覆盖安装。升级前先在应用外备份并验证重要数据。
- 新增[英文首页](README.en.md)和[贡献指南](CONTRIBUTING.md)。中英文首页补充首个容器示例、数据迁移边界、权限设置和构建步骤。
- 更新 [MCP 工具表](docs/MCP.md#tool-groups)、自动启动偏好、批量授权与 [PTY 输入确认说明](docs/TERMINAL.md)。NanoHTTPD 2.3.1 的许可标注更正为 BSD-3-Clause。
- MCP `tools/list` 接受对象形式的 `_meta`。传输失败后可以查询状态，空闲过期或槽位紧张时可能回收记录。
- 重启失败时保留已经公布的数据卷和映射。删除升级候选在移动目录前记录意图，重开应用后核对并恢复关联状态。
- 修复目录显示、文件传输占锁和跨容器命令输出混用。文件与配置草稿在旋转时保留，返回前提示未保存修改。
- 修正快速停止和只读目录复制，新增「设置 → 开源许可」。
- 移除独立 Agent 网页对话草案及其设置；文件页容器行改为左侧名称、右侧状态。

This is a local debug-signed candidate. The bilingual guides cover setup, backup, MCP permissions and terminal acknowledgements. Check upgrade and recovery behavior with disposable data before relying on this build.

## 0.5.10

- 将较长的帮助文字移到圈问号，保留必要的风险提示。
- MCP 将 56 个工具按 54 项权限分为 10 组，支持搜索、单项调整以及分组或全局批量预览与确认。

## 0.5.7–0.5.9

- 原生终端采用 Compose 文本显示和真实 PTY 会话。底部导航分为容器、镜像、文件和日志。
- 增加应用语言选项、双语设置与工具说明。部分页面仍在翻译中。

## 0.5.1–0.5.5

- 增加可保存的自定义访问令牌、可选免密模式、服务状态显示和异步容器创建任务。
- 自动启动偏好逐步与服务当前状态分离。现行规则见 [MCP 说明](docs/MCP.md#local-setup)。

## 0.3–0.5.0

- 增加持久拉取队列、Docker-save 和 OCI 镜像归档、私有映射来源、容器升级及回退。
- 引入 PTY、容器文件管理、MCP 本机服务和深浅色界面。旧版升级关系可能共享数据，回退前请核对[数据边界](docs/UPGRADES.md)。
