package dev.prootdesk

/** A terminal label alone is insufficient while the owning run is still finishing. */
internal object UpgradeTaskPolicy {
    fun canDelete(state: String, active: Boolean = false): Boolean =
        state in listOf("DONE", "FAILED") && !active

    fun requireDeletable(task: UpgradeTask, active: Boolean) {
        check(!active) { "升级任务仍在运行或收尾，请稍后再删除记录" }
        require(canDelete(task.state)) { "只能删除已完成或失败的升级记录" }
    }
}
