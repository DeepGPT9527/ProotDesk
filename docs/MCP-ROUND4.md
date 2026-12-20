# 第四轮 MCP 真机检查

2026-12-18，通过已安装版本的本机 MCP 服务调用 tools/list 返回的全部 56 个工具。51 个正常调用成功，4 个仅验证未确认写入时返回错误，1 个镜像元数据刷新失败。本次没有安装新包。MCP 创建成功不能证明 Android 拉取后弹窗正常，应用日志也没有提供这次闪退的系统堆栈。

| 范围 | 工具 | 观测结果 |
|---|---|---|
| 镜像 | images_list、image_defaults、image_remove | 列表与默认配置可读，成功移除临时导入镜像 |
| 容器 | containers_list、container_create、container_create_tasks、container_create_cancel | 从 Alpine 创建带新数据卷的测试容器，另一次创建被取消并确认 CANCELLED |
| 生命周期 | container_start、container_stop、container_restart、container_remove | 测试容器成功启动、重启、停止并删除 |
| 配置 | container_defaults、container_config_read、container_config_write、container_default_open_port | 读取配置，写入环境变量、端口和挂载，设置默认打开端口 |
| 数据卷 | volumes_list、volume_remove、mounts_list、mapping_sources_list | 拒绝删除仍被引用的卷，删除临时容器后成功移除两个测试卷 |
| 拉取 | pull_tasks_list、pull_enqueue、pull_pause、pull_resume、pull_remove | BusyBox 任务入队、暂停、恢复、再暂停并移除，未等到拉取完成 |
| 升级 | upgrade_tasks_list、upgrade_enqueue、upgrade_rollback | 用临时导入的本地镜像升级，确认 DONE，回退至旧测试容器 |
| 诊断 | logs_journal、logs_container、logs_task、download_settings_read | 可读取日志及下载设置，未保存原始内容 |
| 终端 | terminals_list、terminal_read、terminal_open、terminal_send、terminal_resize、terminal_close、terminal_exec | 调整 PTY 窗口，发送 echo 并从 Base64 输出确认返回内容，独立命令退出码为 0 |
| 文件操作 | files_list、file_read、file_write、file_mkdir、file_rename、file_delete | 在临时卷里建目录、写入并读回、改名、分页查询及递归删除成功 |
| 归档传输 | transfer_upload_begin、transfer_upload_append、transfer_status、transfer_read、transfer_remove、image_import、image_export | 导出 4,575,232 字节 Docker 归档，分块读回并重新上传，核对 SHA-256，导入状态 DONE，移除传输记录 |
| 未确认写入 | mapping_source_create、mapping_source_import、download_mirrors_write、download_ip_families_write | acknowledged=false 均返回错误。未验证实际写入，当前接口无法清理映射源，且下载设置对整机应用生效 |
| 元数据 | image_refresh_metadata | 对重新导入的 Alpine 镜像刷新失败，日志显示仓库按摘要查询时返回 MANIFEST_UNKNOWN。待确认导出再导入时清单摘要是否变化 |

已复查测试容器、测试卷、临时导入镜像和拉取任务均不再出现在资源列表中。应用可能保留本次测试产生的任务历史和日志。

## 后续复测 · 2026-12-20

保留上表作为第四轮记录。第十二轮使用一次性资源通过了映射来源创建和导入。第十四轮两项下载设置写入都使用 `acknowledged:true` 真实提交并回读成功，提交值与原设置相同。为保留当前用户会话的配置，切换到不同值及还原仍需隔离设备验证。详见[第十四轮报告](ROUND14-REPORT.md)及[验收清单](TODO-ROUND4.md)。

2026-12-20，第十四轮终端修复包单独完成 58/58 个工具的真机调用。用测试镜像验证 OCI 导出、按原标签导入和元数据刷新成功。第四轮缺少来源标记的历史镜像仍需用已确认来源的旧记录单独验证。
