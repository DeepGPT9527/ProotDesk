package dev.prootdesk

import androidx.annotation.StringRes

/** Local settings copy only. The MCP protocol describes tools independently in English. */
@StringRes
internal fun mcpToolDescriptionRes(name: String): Int = when (name) {
    "images_list" -> R.string.mcp_tool_desc_images_list
    "image_defaults" -> R.string.mcp_tool_desc_image_defaults
    "image_remove" -> R.string.mcp_tool_desc_image_remove
    "image_refresh_metadata" -> R.string.mcp_tool_desc_image_refresh_metadata
    "containers_list" -> R.string.mcp_tool_desc_containers_list
    "container_create" -> R.string.mcp_tool_desc_container_create
    "container_create_tasks" -> R.string.mcp_tool_desc_container_create_tasks
    "container_create_cancel" -> R.string.mcp_tool_desc_container_create_cancel
    "container_start" -> R.string.mcp_tool_desc_container_start
    "container_stop" -> R.string.mcp_tool_desc_container_stop
    "container_restart" -> R.string.mcp_tool_desc_container_restart
    "container_remove" -> R.string.mcp_tool_desc_container_remove
    "container_defaults" -> R.string.mcp_tool_desc_container_defaults
    "container_config_read" -> R.string.mcp_tool_desc_container_config_read
    "container_config_write" -> R.string.mcp_tool_desc_container_config_write
    "container_default_open_port" -> R.string.mcp_tool_desc_container_default_open_port
    "volumes_list" -> R.string.mcp_tool_desc_volumes_list
    "volume_remove" -> R.string.mcp_tool_desc_volume_remove
    "mounts_list" -> R.string.mcp_tool_desc_mounts_list
    "mapping_sources_list" -> R.string.mcp_tool_desc_mapping_sources_list
    "mapping_source_create" -> R.string.mcp_tool_desc_mapping_source_create
    "pull_tasks_list" -> R.string.mcp_tool_desc_pull_tasks_list
    "pull_enqueue" -> R.string.mcp_tool_desc_pull_enqueue
    "pull_pause" -> R.string.mcp_tool_desc_pull_pause
    "pull_resume" -> R.string.mcp_tool_desc_pull_resume
    "pull_remove" -> R.string.mcp_tool_desc_pull_remove
    "upgrade_tasks_list" -> R.string.mcp_tool_desc_upgrade_tasks_list
    "upgrade_enqueue" -> R.string.mcp_tool_desc_upgrade_enqueue
    "upgrade_rollback" -> R.string.mcp_tool_desc_upgrade_rollback
    "logs_journal" -> R.string.mcp_tool_desc_logs_journal
    "logs_container" -> R.string.mcp_tool_desc_logs_container
    "logs_task" -> R.string.mcp_tool_desc_logs_task
    "download_settings_read" -> R.string.mcp_tool_desc_download_settings_read
    "download_mirrors_write" -> R.string.mcp_tool_desc_download_mirrors_write
    "download_ip_families_write" -> R.string.mcp_tool_desc_download_ip_families_write
    "terminals_list" -> R.string.mcp_tool_desc_terminals_list
    "terminal_read" -> R.string.mcp_tool_desc_terminal_read
    "terminal_open" -> R.string.mcp_tool_desc_terminal_open
    "terminal_send" -> R.string.mcp_tool_desc_terminal_send
    "terminal_resize" -> R.string.mcp_tool_desc_terminal_resize
    "terminal_close" -> R.string.mcp_tool_desc_terminal_close
    "terminal_exec" -> R.string.mcp_tool_desc_terminal_exec
    "files_list" -> R.string.mcp_tool_desc_files_list
    "file_read" -> R.string.mcp_tool_desc_file_read
    "file_write" -> R.string.mcp_tool_desc_file_write
    "file_mkdir" -> R.string.mcp_tool_desc_file_mkdir
    "file_rename" -> R.string.mcp_tool_desc_file_rename
    "file_delete" -> R.string.mcp_tool_desc_file_delete
    "transfer_upload_begin" -> R.string.mcp_tool_desc_transfer_upload_begin
    "transfer_upload_append" -> R.string.mcp_tool_desc_transfer_upload_append
    "transfer_status" -> R.string.mcp_tool_desc_transfer_status
    "transfer_read" -> R.string.mcp_tool_desc_transfer_read
    "transfer_remove" -> R.string.mcp_tool_desc_transfer_remove
    "image_import" -> R.string.mcp_tool_desc_image_import
    "image_export" -> R.string.mcp_tool_desc_image_export
    "mapping_source_import" -> R.string.mcp_tool_desc_mapping_source_import
    else -> R.string.mcp_tool_desc_unknown
}

@StringRes
internal fun mcpToolTitleRes(name: String): Int = when (name) {
    "images_list" -> R.string.tool_title_images_list
    "image_defaults" -> R.string.tool_title_image_defaults
    "image_remove" -> R.string.tool_title_image_remove
    "image_refresh_metadata" -> R.string.tool_title_image_refresh_metadata
    "containers_list" -> R.string.tool_title_containers_list
    "container_create" -> R.string.tool_title_container_create
    "container_create_tasks" -> R.string.tool_title_container_create_tasks
    "container_create_cancel" -> R.string.tool_title_container_create_cancel
    "container_start" -> R.string.tool_title_container_start
    "container_stop" -> R.string.tool_title_container_stop
    "container_restart" -> R.string.tool_title_container_restart
    "container_remove" -> R.string.tool_title_container_remove
    "container_defaults" -> R.string.tool_title_container_defaults
    "container_config_read" -> R.string.tool_title_container_config_read
    "container_config_write" -> R.string.tool_title_container_config_write
    "container_default_open_port" -> R.string.tool_title_container_default_open_port
    "volumes_list" -> R.string.tool_title_volumes_list
    "volume_remove" -> R.string.tool_title_volume_remove
    "mounts_list" -> R.string.tool_title_mounts_list
    "mapping_sources_list" -> R.string.tool_title_mapping_sources_list
    "mapping_source_create" -> R.string.tool_title_mapping_source_create
    "pull_tasks_list" -> R.string.tool_title_pull_tasks_list
    "pull_enqueue" -> R.string.tool_title_pull_enqueue
    "pull_pause" -> R.string.tool_title_pull_pause
    "pull_resume" -> R.string.tool_title_pull_resume
    "pull_remove" -> R.string.tool_title_pull_remove
    "upgrade_tasks_list" -> R.string.tool_title_upgrade_tasks_list
    "upgrade_enqueue" -> R.string.tool_title_upgrade_enqueue
    "upgrade_rollback" -> R.string.tool_title_upgrade_rollback
    "logs_journal" -> R.string.tool_title_logs_journal
    "logs_container" -> R.string.tool_title_logs_container
    "logs_task" -> R.string.tool_title_logs_task
    "download_settings_read" -> R.string.tool_title_download_settings_read
    "download_mirrors_write" -> R.string.tool_title_download_mirrors_write
    "download_ip_families_write" -> R.string.tool_title_download_ip_families_write
    "terminals_list" -> R.string.tool_title_terminals_list
    "terminal_read" -> R.string.tool_title_terminal_read
    "terminal_open" -> R.string.tool_title_terminal_open
    "terminal_send" -> R.string.tool_title_terminal_send
    "terminal_resize" -> R.string.tool_title_terminal_resize
    "terminal_close" -> R.string.tool_title_terminal_close
    "terminal_exec" -> R.string.tool_title_terminal_exec
    "files_list" -> R.string.tool_title_files_list
    "file_read" -> R.string.tool_title_file_read
    "file_write" -> R.string.tool_title_file_write
    "file_mkdir" -> R.string.tool_title_file_mkdir
    "file_rename" -> R.string.tool_title_file_rename
    "file_delete" -> R.string.tool_title_file_delete
    "transfer_upload_begin" -> R.string.tool_title_transfer_upload_begin
    "transfer_upload_append" -> R.string.tool_title_transfer_upload_append
    "transfer_status" -> R.string.tool_title_transfer_status
    "transfer_read" -> R.string.tool_title_transfer_read
    "transfer_remove" -> R.string.tool_title_transfer_remove
    "image_import" -> R.string.tool_title_image_import
    "image_export" -> R.string.tool_title_image_export
    "mapping_source_import" -> R.string.tool_title_mapping_source_import
    else -> R.string.mcp_tool_desc_unknown
}
