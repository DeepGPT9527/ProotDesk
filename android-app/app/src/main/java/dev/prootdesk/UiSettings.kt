package dev.prootdesk

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow

class UiSettings private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("prootdesk-ui", Context.MODE_PRIVATE)

    init {
        // Drop the abandoned chat-page settings on upgrade; preserve pull-completion preferences.
        if (prefs.contains("agentWebUrl") || prefs.contains("agentPrivateHttp")) {
            prefs.edit().remove("agentWebUrl").remove("agentPrivateHttp").apply()
        }
    }

    val promptCreateAfterPull = MutableStateFlow(prefs.getBoolean("promptCreateAfterPull", true))

    fun setPromptCreateAfterPull(enabled: Boolean) {
        check(prefs.edit().putBoolean("promptCreateAfterPull", enabled).commit()) {
            "保存拉取完成提示偏好失败"
        }
        promptCreateAfterPull.value = enabled
    }

    internal fun pullCompletionTracker(): PullCompletionTracker = PullCompletionTracker(
        prefs.getStringSet("observedPullCompletionIds", emptySet()).orEmpty().toSet(),
    ) { ids ->
        check(prefs.edit().putStringSet("observedPullCompletionIds", ids).commit()) {
            "保存拉取完成提示记录失败"
        }
    }

    companion object {
        @Volatile private var instance: UiSettings? = null

        fun get(context: Context): UiSettings = instance ?: synchronized(this) {
            instance ?: UiSettings(context.applicationContext).also { instance = it }
        }
    }
}
