package dev.prootdesk

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CreateTaskStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun failedWriteDoesNotPublishTask() {
        val home = temp.newFolder("home")
        val store = CreateTaskStore(home) { _, _ -> throw java.io.IOException("injected write failure") }

        assertThrows(java.io.IOException::class.java) { store.enqueue("task-1", "container-1", "image-1") }

        assertTrue(store.tasks.value.isEmpty())
        assertFalse(File(home, "create-tasks/task-1.json").exists())
    }

    @Test fun reloadMarksPendingTasksInterruptedAndPersistsNoReplayNotice() {
        val home = temp.newFolder("home")
        val first = CreateTaskStore(home)
        first.enqueue("task-1", "container-1", "image-1")
        first.update("task-1", CreateTaskStore.RUNNING, CreateTaskStore.CLONE, "正在复制镜像")

        val reloaded = CreateTaskStore(home)
        val task = reloaded.get("task-1")
        assertEquals(CreateTaskStore.INTERRUPTED, task.state)
        assertEquals(CreateTaskStore.CLONE, task.stage)
        assertEquals(CreateTaskStore.INTERRUPTED_MESSAGE, task.message)
        val saved = JSONObject(File(home, "create-tasks/task-1.json").readText())
        assertEquals(CreateTaskStore.INTERRUPTED, saved.getString("state"))
        assertEquals(CreateTaskStore.INTERRUPTED, CreateTaskStore(home).get("task-1").state)
    }

    @Test fun reviewedTasksRemainQueryableAfterRestartAndLeaveRecovery() {
        val home = temp.newFolder("home")
        val first = CreateTaskStore(home)
        first.enqueue("queued", "c1", "img")
        first.enqueue("cleanup", "c2", "img")
        first.update("cleanup", CreateTaskStore.CLEANUP_PENDING, "cleanup-pending", "待清理")
        val store = CreateTaskStore(home)
        val reviewed = store.unresolvedTasks().map { task ->
            val archived = store.archive(task.id)
            assertEquals(CreateTaskStore.ARCHIVED, archived.state)
            assertEquals(task.stage, archived.stage)
            assertEquals(task.containerId, archived.containerId)
            archived
        }
        assertEquals(2, reviewed.size)
        val reopened = CreateTaskStore(home)
        assertTrue(reopened.unresolvedTasks().isEmpty())
        assertEquals(reviewed, reopened.tasks.value)
        reviewed.forEach { assertEquals(it, reopened.get(it.id)) }
    }

    @Test fun onlyUnresolvedTasksCanBeArchivedAndArchivedRecordsStayFinal() {
        val home = temp.newFolder("home")
        val first = CreateTaskStore(home)
        first.enqueue("task", "container", "image")
        assertThrows(IllegalStateException::class.java) { first.archive("task") }
        assertThrows(IllegalArgumentException::class.java) {
            first.update("task", CreateTaskStore.ARCHIVED, "failed", "")
        }
        val store = CreateTaskStore(home)
        val archived = store.archive("task")
        assertThrows(IllegalStateException::class.java) { store.archive("task") }
        assertThrows(IllegalStateException::class.java) {
            store.update("task", CreateTaskStore.FAILED, "failed", "")
        }
        assertEquals(archived, CreateTaskStore(home).get("task"))
    }

    @Test fun resultContainerIdAndTerminalStateSurviveReload() {
        val home = temp.newFolder("home")
        val store = CreateTaskStore(home)
        store.enqueue("task-1", "container-result", "image-1")
        store.update("task-1", CreateTaskStore.SUCCEEDED, CreateTaskStore.COMMITTED, "容器已创建")

        val reloaded = CreateTaskStore(home).get("task-1")
        assertEquals("container-result", reloaded.containerId)
        assertEquals("image-1", reloaded.imageId)
        assertEquals(CreateTaskStore.SUCCEEDED, reloaded.state)
        assertEquals(CreateTaskStore.COMMITTED, reloaded.stage)
    }

    @Test fun rejectsInvalidIdsAndBoundsMessage() {
        val home = temp.newFolder("home")
        val store = CreateTaskStore(home)
        assertThrows(IllegalArgumentException::class.java) { store.enqueue("../bad", "container-1", "image-1") }
        assertThrows(IllegalArgumentException::class.java) { store.enqueue("task-1", "bad/id", "image-1") }
        assertThrows(IllegalArgumentException::class.java) { store.enqueue("task-1", "container-1", "") }
        assertTrue(store.tasks.value.isEmpty())

        store.enqueue("task-1", "container-1", "image-1")
        val updated = store.update("task-1", CreateTaskStore.FAILED, CreateTaskStore.CLONE, "x".repeat(3000))
        assertEquals(CreateTaskStore.MAX_MESSAGE, updated.message.length)
        assertThrows(IllegalArgumentException::class.java) { store.get("../bad") }
    }

    @Test fun rejectsEnqueueWhenAllTasksAreActive() {
        val home = temp.newFolder("home")
        val store = CreateTaskStore(home)
        repeat(CreateTaskStore.MAX_TASKS) { index ->
            store.enqueue("task-$index", "container-$index", "image-$index")
        }
        store.update("task-1", CreateTaskStore.RUNNING, CreateTaskStore.CLONE, "运行中")
        store.update("task-2", CreateTaskStore.CANCELLING, CreateTaskStore.CLONE, "正在取消")

        assertThrows(IllegalStateException::class.java) {
            store.enqueue("task-overflow", "container-overflow", "image-overflow")
        }
        assertEquals(CreateTaskStore.MAX_TASKS, store.tasks.value.size)
        assertEquals(CreateTaskStore.QUEUED, store.get("task-0").state)
        assertEquals(CreateTaskStore.RUNNING, store.get("task-1").state)
        assertEquals(CreateTaskStore.CANCELLING, store.get("task-2").state)
    }

    @Test fun fullHistoryRotatesOldestTerminalAndPreservesOlderActiveTask() {
        val home = temp.newFolder("home")
        val store = CreateTaskStore(home)
        repeat(CreateTaskStore.MAX_TASKS) { index ->
            store.enqueue("task-$index", "container-$index", "image-$index")
        }
        store.update("task-0", CreateTaskStore.CLEANUP_PENDING, "cleanup-pending", "待清理")
        store.update("task-1", CreateTaskStore.INTERRUPTED, "failed", "结果待核对")
        store.update("task-2", CreateTaskStore.SUCCEEDED, CreateTaskStore.COMMITTED, "已创建")
        store.update("task-3", CreateTaskStore.CANCELLED, "cancelled", "已取消")
        store.enqueue("task-overflow", "container-overflow", "image-overflow")

        assertEquals(CreateTaskStore.MAX_TASKS, store.tasks.value.size)
        assertEquals(null, store.getOrNull("task-2"))
        assertEquals(CreateTaskStore.CLEANUP_PENDING, store.get("task-0").state)
        assertEquals(CreateTaskStore.INTERRUPTED, store.get("task-1").state)
        assertEquals("task-3", store.get("task-3").id)
        assertEquals("task-4", store.get("task-4").id)
        assertEquals("container-overflow", store.get("task-overflow").containerId)
        assertFalse(File(home, "create-tasks/task-2.json").exists())
        val reloaded = CreateTaskStore(home)
        assertEquals(null, reloaded.getOrNull("task-2"))
        assertEquals(CreateTaskStore.MAX_TASKS, reloaded.tasks.value.size)
    }

    @Test fun failedHistoryDeletionRejectsNewTaskAndRestoresHistory() {
        val home = temp.newFolder("home")
        val store = CreateTaskStore(home, removeEvictedFile = { throw java.io.IOException("delete failed") })
        repeat(CreateTaskStore.MAX_TASKS) { index ->
            store.enqueue("task-$index", "container-$index", "image-$index")
        }
        store.update("task-0", CreateTaskStore.CANCELLED, CreateTaskStore.CLONE, "已取消")
        val previous = store.tasks.value

        assertThrows(java.io.IOException::class.java) {
            store.enqueue("task-overflow", "container-overflow", "image-overflow")
        }
        assertEquals(previous, store.tasks.value)
        assertTrue(File(home, "create-tasks/task-0.json").isFile)
        assertFalse(File(home, "create-tasks/task-overflow.json").exists())
        assertEquals(CreateTaskStore.CANCELLED, CreateTaskStore(home).get("task-0").state)
    }

    @Test fun interruptedBacklogDoesNotBlockNewWorkOrLoseRecordsAfterRestart() {
        val home = temp.newFolder("home")
        val first = CreateTaskStore(home)
        repeat(CreateTaskStore.MAX_TASKS) { first.enqueue("t-$it", "c-$it", "img") }
        val second = CreateTaskStore(home)
        assertEquals(CreateTaskStore.MAX_TASKS, second.unresolvedTasks().size)
        second.enqueue("new", "c-new", "img")
        assertEquals(CreateTaskStore.MAX_TASKS, second.tasks.value.size)
        assertFalse(second.tasks.value.any { it.id == "t-0" })
        assertEquals(CreateTaskStore.INTERRUPTED, second.get("t-0").state)
        assertThrows(IllegalArgumentException::class.java) { second.enqueue("t-0", "other", "img") }

        val third = CreateTaskStore(home)
        assertEquals(CreateTaskStore.MAX_TASKS + 1, third.unresolvedTasks().size)
        repeat(CreateTaskStore.MAX_TASKS) { assertEquals("c-$it", third.get("t-$it").containerId) }
        val resolved = third.update("t-0", CreateTaskStore.SUCCEEDED, CreateTaskStore.COMMITTED, "已核对")
        val fourth = CreateTaskStore(home)
        assertEquals(resolved, fourth.getOrNull("t-0"))
        assertEquals(CreateTaskStore.MAX_TASKS, fourth.unresolvedTasks().size)
        assertEquals(CreateTaskStore.INTERRUPTED, fourth.get("new").state)
        fourth.archive("t-1")
        fourth.enqueue("next", "c-next", "img")
        fourth.enqueue("another", "c-another", "img")
        assertEquals(null, CreateTaskStore(home).getOrNull("t-1"))
        assertEquals(CreateTaskStore.INTERRUPTED, fourth.get("t-2").state)
    }

    @Test fun cleanupBacklogPreservesActiveLimitAndDoesNotRotateUnresolvedRows() {
        val home = temp.newFolder("home")
        val store = CreateTaskStore(home)
        store.enqueue("cleanup", "c-old", "img")
        val cleanup = store.update("cleanup", CreateTaskStore.CLEANUP_PENDING, "cleanup-pending", "待清理")
        repeat(CreateTaskStore.MAX_TASKS) { store.enqueue("t-$it", "c-$it", "img") }
        assertEquals(listOf(cleanup), store.unresolvedTasks())
        assertTrue(store.tasks.value.all { it.state == CreateTaskStore.QUEUED })
        assertThrows(IllegalStateException::class.java) { store.enqueue("busy", "c-new", "img") }
        store.update("t-0", CreateTaskStore.FAILED, "failed", "失败")
        store.enqueue("retry", "c-new", "img")
        assertEquals(null, store.getOrNull("t-0"))
        assertEquals(cleanup, CreateTaskStore(home).get("cleanup"))
    }

    @Test fun failedOverflowWriteDoesNotLoseHiddenOrVisibleRows() {
        val home = temp.newFolder("home")
        val first = CreateTaskStore(home)
        repeat(CreateTaskStore.MAX_TASKS) { first.enqueue("t-$it", "c-$it", "img") }
        CreateTaskStore(home).enqueue("new", "c-new", "img")
        val store = CreateTaskStore(home) { _, _ -> throw java.io.IOException("write failed") }
        val before = store.unresolvedTasks()
        assertThrows(java.io.IOException::class.java) { store.enqueue("extra", "c-extra", "img") }
        assertThrows(java.io.IOException::class.java) {
            store.update("t-0", CreateTaskStore.SUCCEEDED, CreateTaskStore.COMMITTED, "已核对")
        }
        assertThrows(java.io.IOException::class.java) { store.archive("t-0") }
        assertEquals(before, store.unresolvedTasks())
        assertEquals(before, CreateTaskStore(home).unresolvedTasks())
    }

    @Test fun getOrNullReturnsNullForMissingIdAndValidatesId() {
        val store = CreateTaskStore(temp.newFolder("home"))
        assertEquals(null, store.getOrNull("missing"))
        assertThrows(IllegalArgumentException::class.java) { store.getOrNull("../bad") }
    }
}
