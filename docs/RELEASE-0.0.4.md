# ProotDesk 0.0.4

Android 8.0 及以上 · ARM64 · `dev.prootdesk` · 版本码 22

## 本次更新

- **[容器克隆](CONTAINER-BACKUP.md)**　在已停止的容器上选择「更多 → 克隆容器」，即可复制根文件系统、配置、命名卷和映射数据。副本默认停止，数据独立。请先停止向共享数据写入的其他容器，预留临时归档和副本空间。启动副本前请核对端口。
- **[文件多选](FILES.md)**　同一目录一次可选最多 64 项，支持复制、同挂载点移动、打包为 tar.gz 和确认删除。文件被替换或挂载来源变化时会提示重新选择。批量操作可能部分完成，中断后请先检查结果。
- **[终端](TERMINAL.md)**　原生记录支持彩色文本，可切换到 xterm.js 交互模式运行全屏程序。原生输入框旁的锁按钮用于受保护的单行输入。发送前会检查终端已关闭回显并按行读取。请只在可信程序的密码提示下使用。全屏模式不提供此保护。
- **[容器自动化](AUTOMATION.md)**　按容器设置打开应用或开机解锁后启动、异常退出重试、保持 CPU 唤醒及每日启停任务。选中容器时按钮保持原有大小。通知栏的停止操作会暂停自动任务，可在设置中恢复。
- **[存储管理](RESOURCE-USAGE.md)**　按容器、镜像、卷、映射和缓存等分类查看用量。可清理符合条件的已完成镜像层，保留续传文件与未完成任务需要的层。

<img alt="克隆容器及其数据" src="screenshots/clone-zh.png" width="240"> <img alt="文件管理器多选" src="screenshots/file-selection-zh.png" width="240"> <img alt="每日任务中选中的容器" src="screenshots/daily-action-zh.png" width="240">

## 升级和权限

从 0.0.3 正式版升级前，保存工作、停止容器并将重要数据备份到应用外。核对包名和签名后覆盖安装。若签名冲突，请保留原应用，卸载或清空数据会删除私有文件。开发版 `dev.prootdesk.beta` 与正式版使用独立数据目录。

容器自动化默认关闭。新增 `RECEIVE_BOOT_COMPLETED` 和 `WAKE_LOCK`，用于接收启动事件和保持 CPU 唤醒。保持唤醒会增加耗电。每日任务使用非精确闹钟，系统后台限制可能推迟或阻止执行。[MCP](MCP.md) 沿用 58 个工具和 56 项权限。

[更新日志](../CHANGELOG.md) · [构建与测试](VALIDATION-0.0.4.md) · [设备验收](NATIVE-VALIDATION-0.0.4.md)

## English

Clone stopped containers with independent copies of their mounted data, manage up to 64 files at a time, run full-screen programs with xterm.js and review app storage. Protected single-line entry is available in the native terminal for trusted prompts with echo disabled. Container automation is opt-in. Boot events and CPU wake locks support automatic startup and background tasks. Android may delay daily actions. Back up important data outside the app before upgrading.
