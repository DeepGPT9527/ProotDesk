# ProotDesk 0.0.3

Android 8.0 及以上 · ARM64 · `dev.prootdesk` · 版本码 21

## 本次更新

- **容器备份与恢复**　显示各阶段字节进度，已知总量时显示百分比。应用进程仍在运行时，旋转屏幕或切换应用后可回到原任务。修复部分 Android 设备恢复时停在解包 0 字节的问题。
- **挂载与数据保护**　停止容器后可重选失效的文件或目录映射，也可解除挂载。恢复意外中断后，可在「设置 → 数据卷」核对任务和清理残留。共享数据仍受保护。
- **终端和文件管理**　不同会话独立处理输入。修复正常关闭终端误报错误及末尾输出丢失。读取或保存文件失败后可重试，保留当前编辑草稿。
- **资源与诊断**　运行中的容器可在「更多」中查看 CPU、常驻内存和进程数。上次异常退出后可查看日志、核对任务，在导出前预览诊断摘要。
- **MCP**　新增 `container_backup` 和 `container_restore`，支持分块传输、摘要校验和进度查询。旧版升级后这两项权限默认关闭。备份可读取容器的全部挂载内容，启用「仅读取」预设也会授权备份。请只向可信客户端开放。

[更新日志](../CHANGELOG.md) · [备份与恢复](CONTAINER-BACKUP.md) · [MCP 使用说明](MCP.md) · [验证范围](VALIDATION-0.0.3.md)

<img alt="恢复容器时的解包进度" src="screenshots/restore-progress-zh.png" width="260"> <img alt="模拟异常退出后的任务核对提示" src="screenshots/recovery-zh.png" width="260">

## 从旧版升级

保存工作并安全停止运行中的服务，将重要容器和挂载数据备份到应用外。确认包名和签名一致后覆盖安装。签名冲突时请保留原安装，卸载或清空数据会删除应用私有文件。开发版 `dev.prootdesk.beta` 和正式版使用独立的数据目录。

## English

Version 0.0.3 adds container resource estimates, recoverable mapping edits, backup progress and two opt-in MCP tools for full container backup and restore. It fixes restore failures on Android paths with aliases and incorrect terminal errors during shutdown. Back up important data outside the app before updating. A full backup includes mounted data and is unencrypted. Review the new permissions before applying a read-only or full-access preset.
