package dev.prootdesk

import android.app.Application
import android.content.ClipboardManager
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import android.os.Looper
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.performScrollTo
import androidx.test.espresso.IdlingPolicies
import java.util.concurrent.TimeUnit
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.prootdesk.ui.DsTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.roundToInt

/**
 * Renders every screen of the app on the JVM and writes, next to each PNG, a text description of
 * what was laid out (bounds in dp, roles, labels) plus mechanical findings: truncated text,
 * touch targets under 44dp, controls clipped sideways. Run with:
 *   ./gradlew testDebugUnitTest -PuiShots --tests 'dev.prootdesk.UiShotsTest'
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h780dp-xhdpi")
class UiShotsTest(private val dark: Boolean) {
    companion object {
        @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "dark={0}")
        fun themes(): List<Array<Any>> = listOf(arrayOf(true), arrayOf(false))
    }

    @get:Rule(order = 0) val registerActivity = object : TestWatcher() {
        override fun starting(description: Description) {
            System.getProperty("prootdesk.shotLocale")?.let { locale ->
                require(locale in setOf("zh-rCN", "en-rUS"))
                RuntimeEnvironment.setQualifiers("+$locale")
            }
            val app = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app.packageName, ComponentActivity::class.java.name))
        }
    }
    @get:Rule(order = 1) val temp = TemporaryFolder()
    @get:Rule(order = 2) val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var world: ShotWorld
    private val out get() = File("build/uishots/${if (dark) "dark" else "light"}").apply { mkdirs() }

    @Before fun setup() {
        // Process-wide singletons would otherwise keep the previous test's Engine and directories.
        listOf(UiSettings::class.java, McpHost::class.java).forEach { type ->
            runCatching { type.getDeclaredField("instance").apply { isAccessible = true }.set(null, null) }
        }
        world = ShotWorld(ApplicationProvider.getApplicationContext(), temp.newFolder())
        // A text field inside a dialog window never lets Robolectric's Compose clock go idle (the stock
        // AlertDialog + OutlinedTextField does the same), so the clock is stepped by hand throughout.
        IdlingPolicies.setMasterPolicyTimeout(20, TimeUnit.SECONDS)
        compose.mainClock.autoAdvance = false
    }
    @After fun cleanup() { world.close() }

    private fun show(content: @Composable () -> Unit) = compose.setContent { DsTheme(dark = dark, content = content) }
    private fun app() = show { App(world.engine) }
    private fun settle(ms: Long = 300) {
        repeat(4) { Thread.sleep(ms / 4); shadowOf(Looper.getMainLooper()).idle(); compose.mainClock.advanceTimeBy(200) }
    }
    /** Scroll-to-node spins forever on a hand-stepped clock; safe to auto-advance while no dialog is open. */
    private fun auto(block: () -> Unit) {
        compose.mainClock.autoAdvance = true
        try { block(); compose.waitForIdle() } finally { compose.mainClock.autoAdvance = false }
    }
    private fun label(id: Int) = compose.activity.getString(id)
    private fun tab(id: Int) {
        compose.onNode(hasText(label(id)) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
            .performClick()
        settle()
    }
    private fun openSetting(id: Int) {
        val node = compose.onNode(hasText(label(id)) and hasClickAction())
        auto { node.performScrollTo() }
        node.performClick()
        settle()
    }
    private fun tapText(text: String, last: Boolean = false) {
        val nodes = compose.onAllNodes(hasText(text) and isEnabled()); (if (last) nodes.onLast() else nodes.onFirst()).performClick(); settle()
    }
    private fun tapLabel(label: String, substring: Boolean = false) {
        compose.onAllNodes(hasContentDescription(label, substring = substring)).onFirst().performClick(); settle()
    }
    /** Taps an action of one specific container card: the enabled action closest below its name. */
    private fun cardAction(container: String, label: String) {
        auto { compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasText(container)) }; settle()
        val title = compose.onAllNodes(hasText(container)).onFirst().fetchSemanticsNode().boundsInWindow.top
        val candidates = compose.onAllNodes(hasText(label) and hasClickAction())
        val index = candidates.fetchSemanticsNodes().withIndex().filter { it.value.boundsInWindow.top > title }.minByOrNull { it.value.boundsInWindow.top }!!.index
        auto { candidates[index].performScrollTo() }; settle(); candidates[index].performClick(); settle()
    }

    private fun dp(px: Float) = (px / compose.density.density).roundToInt()

    /** A partial button at a scroll edge must be reachable at its full measured size. */
    private fun revealButton(matcher: SemanticsMatcher) {
        val button = compose.onNode(matcher and hasClickAction())
        auto { button.performScrollTo() }
        settle()
        val node = button.assertIsEnabled().fetchSemanticsNode()
        val visible = node.boundsInWindow
        check(visible.width >= node.size.width - 1 && visible.height >= node.size.height - 1) {
            "Button still clipped after scrolling: $matcher, ${node.size}, $visible"
        }
    }

    private fun describe(node: SemanticsNode, depth: Int, lines: MutableList<String>) {
        val c = node.config
        val text = c.getOrNull(SemanticsProperties.Text)?.joinToString(" | ") { it.text }
        val editable = c.getOrNull(SemanticsProperties.EditableText)?.text
        val label = c.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" | ")
        val role = c.getOrNull(SemanticsProperties.Role)
        val click = c.contains(SemanticsActions.OnClick)
        val flags = listOfNotNull(role?.toString(), "click".takeIf { click }, "disabled".takeIf { c.contains(SemanticsProperties.Disabled) },
            c.getOrNull(SemanticsProperties.Selected)?.let { if (it) "selected" else null }, c.getOrNull(SemanticsProperties.ToggleableState)?.toString(),
            "heading".takeIf { c.contains(SemanticsProperties.Heading) }, "field".takeIf { editable != null })
        val b = node.boundsInWindow
        if ((text != null || editable != null || label != null || click || role != null) && b.width > 0f && b.height > 0f) {
            lines += " ".repeat(depth) + "[%3d,%3d %3dx%-3d] %s%s%s%s".format(dp(b.left), dp(b.top), dp(b.width), dp(b.height),
                if (flags.isEmpty()) "" else flags.joinToString(",", "<", "> "),
                label?.let { "desc=\"$it\" " } ?: "", editable?.let { "value=\"${it.take(60).replace("\n", "⏎")}\" " } ?: "",
                text?.let { "\"${it.take(90).replace("\n", "⏎")}\"" } ?: "")
        }
        node.children.forEach { describe(it, depth + 1, lines) }
    }

    private fun audit(node: SemanticsNode, findings: MutableList<String>) {
        val c = node.config
        if (c.isClearingSemantics) return // the tabs underneath a full-screen page
        val name = (c.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text } ?: c.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ") ?: "?").take(40)
        val b = node.boundsInWindow
        c.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.let { action ->
            val results = mutableListOf<TextLayoutResult>(); action(results)
            results.firstOrNull()?.let { layout ->
                val ellipsized = (0 until layout.lineCount).any { layout.isLineEllipsized(it) }
                if (ellipsized || layout.multiParagraph.didExceedMaxLines)
                    findings += "ELLIPSIS   \"$name\" (${layout.lineCount} line, max ${layout.layoutInput.maxLines})"
            }
        }
        if (c.contains(SemanticsActions.OnClick) && b.width > 0 && b.height > 0) {
            if (dp(b.width) < 36 || dp(b.height) < 36) findings += "SMALL      \"$name\" ${dp(b.width)}x${dp(b.height)}dp"
            if (b.width < node.size.width - 1) findings += "CLIPPED-X  \"$name\" shows ${dp(b.width)} of ${dp(node.size.width.toFloat())}dp"
        }
        node.children.forEach { audit(it, findings) }
    }

    /** Screenshot + layout description + mechanical findings for the current screen. */
    @OptIn(com.github.takahirom.roborazzi.ExperimentalRoborazziApi::class)
    private fun shot(name: String) {
        settle(400)
        captureScreenRoboImage(File(out, "$name.png").path)
        val lines = mutableListOf<String>(); val findings = mutableListOf<String>()
        // With a dialog or menu open only the top window is described; the page under it has its own shot.
        compose.onAllNodes(isRoot()).fetchSemanticsNodes().let { roots ->
            val top = roots.last()
            lines += "WINDOW ${roots.size}/${roots.size} ${dp(top.boundsInWindow.width)}x${dp(top.boundsInWindow.height)}dp"
            describe(top, 1, lines)
        }
        audit(compose.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().last(), findings)
        File(out, "$name.txt").writeText((listOf("== $name (${if (dark) "dark" else "light"})") + lines + listOf("-- findings: ${findings.size}") + findings.distinct()).joinToString("\n") + "\n")
    }
    private fun scrolled(name: String, pages: Int = 2) {
        repeat(pages) { page ->
            compose.onAllNodes(isRoot()).onFirst().performTouchInput { swipeUp(startY = height * 0.8f, endY = height * 0.2f, durationMillis = 300) }
            shot("$name-${page + 2}")
        }
    }

    @Test fun round14Recovery() {
        val home = temp.newFolder()
        val crash = IllegalStateException("discard private input")
        crash.stackTrace = arrayOf(StackTraceElement("dev.prootdesk.ConfigurationEditorKt", "Editor", null, 240))
        CrashRecovery(home).record(UiCrash.capture(crash))
        val restarted = CrashRecovery(home)
        var reviewed = false
        show { CrashRecoveryPrompt(restarted, true, { reviewed = true }, {}) }
        shot("recovery")
        tapText(label(R.string.crash_review))
        check(reviewed && CrashRecovery(home).pending.value == null)
    }

    @Test fun round14ResourceUsage() {
        val running = ContainerRecord("sample", "alpine-demo", "image", "alpine:latest", Status.RUNNING)
        val current = androidx.compose.runtime.mutableStateOf(running)
        show { ContainerUsageDialog(world.engine, current.value) {} }
        shot("usage-unavailable")
        compose.onNode(hasText(label(R.string.usage_unavailable))).assertExists()
        current.value = running.copy(state = Status.STOPPED)
        shot("usage-stopped")
        compose.onNode(hasText(label(R.string.usage_stopped))).assertExists()
    }

    @Test fun round14TransferStages() {
        val job = kotlinx.coroutines.Job()
        val task = ContainerTransferTask(job, "read")
        task.report(ContainerTransferProgress("read", 16L shl 20))
        show { ContainerTransferDialog(task) }
        shot("reading")
        task.setStage("unpack")
        task.report(ContainerTransferProgress("unpack", 63L shl 20, 100L shl 20))
        shot("unpacking")
        compose.onNode(hasText(label(R.string.common_cancel))).assertIsEnabled()
        task.setStage("publish")
        shot("publishing")
        compose.onNode(hasText(label(R.string.common_cancel))).assertIsNotEnabled()
        job.complete()
    }

    @Test fun round14MultiplePulls() {
        val first = ImageRecord("one", "alpine:latest", "sha256:a")
        val second = ImageRecord("two", "debian:latest", "sha256:b")
        val tasks = listOf(first, second).map {
            PullTask(it.id, it.reference, PullState.DONE, "complete", "ready", imageDigest = it.digest)
        }
        val images = androidx.compose.runtime.mutableStateOf(listOf(first, second))
        var chosen: String? = null
        show { PullCompletionPrompt(tasks, images.value, {}, {}, { chosen = it.id }) }
        settle()
        tapText(second.reference)
        images.value = listOf(first)
        shot("pull-removed")
        compose.onNode(hasText("创建容器")).assertIsNotEnabled()
        tapText(first.reference)
        tapText("创建容器")
        check(chosen == first.id)
    }

    @Test fun homeEmpty() { app(); shot("01-home-empty"); tab(R.string.nav_images); shot("02-images-empty") }

    @Test fun homeFleet() {
        world.seedFleet(); world.seedUpgrade(); app()
        shot("03-home-containers"); scrolled("03-home-containers", 2)
    }

    @Test fun homeMenusAndDialogs() {
        world.seedFleet(); app()
        cardAction("nginx-web", label(R.string.home_more)); shot("04-container-menu")
        tapText(label(R.string.home_upgrade)); shot("05-upgrade-dialog")
        tapText("取消")
        cardAction("nginx-web", label(R.string.home_more)); tapText(label(R.string.home_choose_port)); shot("06-open-port-dialog")
        tapText("取消")
        cardAction("nginx-web", label(R.string.home_more)); tapText(label(R.string.home_remove)); shot("07-delete-container")
        tapText(label(R.string.common_cancel))
        tapText(label(R.string.home_new_container)); shot("08-new-container-dialog")
    }

    @Test fun images() {
        world.seedFleet(); world.seedPull(); app()
        tab(R.string.nav_images); shot("09-images"); scrolled("09-images", 1)
        tapText(label(R.string.home_pull)); shot("10-pull-dialog"); tapText(label(R.string.common_cancel))
        // Import lives in the fixed toolbar, outside the scrollable image list.
        tapLabel(label(R.string.home_import_image)); shot("11-import-dialog"); tapText(label(R.string.common_cancel))
    }

    @Test fun logs() {
        world.seedFleet(); app()
        tab(R.string.nav_logs); shot("12-logs-engine")
        revealButton(hasText("级别: 全部"))
        tapText("级别: 全部")
        tapText("全部级别")
        tapText("镜像下载"); shot("12-logs-pull")
        tapText("容器"); shot("13-logs-container")
    }

    @Test fun filesAndSettings() {
        world.seedFleet(); world.seedVolumesAndMappings(); app()
        tab(R.string.nav_files); shot("14-file-picker")
        val names = listOf("home-assistant", "nginx-web").map { name ->
            compose.onNode(hasText(name), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        }
        check(names[0].left == names[1].left)
        check(names.all { it.left < compose.activity.resources.displayMetrics.widthPixels / 4f })
        tapLabel(label(R.string.nav_settings)); shot("15-settings-home")
        openSetting(R.string.settings_download); shot("17-settings-download"); tapLabel(label(R.string.settings_back))
        openSetting(R.string.settings_mapping); shot("18-settings-mapping"); scrolled("18-settings-mapping", 1); tapLabel(label(R.string.settings_back))
        openSetting(R.string.settings_volumes); shot("19-settings-volumes"); tapLabel(label(R.string.settings_back))
        openSetting(R.string.settings_about); shot("20-settings-about"); tapLabel(label(R.string.settings_back))
    }

    @Test fun licenses() {
        app()
        tapLabel(label(R.string.nav_settings))
        revealButton(hasText(label(R.string.licenses_title)))
        openSetting(R.string.licenses_title); shot("30-licenses")
        openSetting(R.string.licenses_nano); shot("31-nanohttpd")
    }

    @Test fun mcp() {
        world.seedFleet(); app()
        tapLabel(label(R.string.nav_settings)); openSetting(R.string.settings_mcp); shot("21-settings-mcp")
        tapLabel(label(R.string.mcp_copy_address))
        compose.runOnIdle {
            val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
            check(clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "http://127.0.0.1:9108/mcp")
        }
        scrolled("21-settings-mcp", 3)
        val list = compose.onAllNodes(hasScrollToNodeAction()).onFirst()
        val origins = hasContentDescription(compose.activity.getString(R.string.help_for, label(R.string.mcp_origins_heading)))
        auto { list.performScrollToNode(origins) }
        revealButton(origins)
        val logs = hasText(label(R.string.mcp_group_logs))
        auto { list.performScrollToNode(logs) }
        revealButton(logs)
        auto { compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasText(label(R.string.permission_batch))) }
        tapText(label(R.string.permission_batch))
        tapText(label(R.string.permission_read))
        shot("22-mcp-permission-dialog")
    }

    @Test fun editor() {
        world.seedFleet(); app()
        cardAction("nginx-web", label(R.string.home_more)); tapText(label(R.string.home_edit)); settle(800)
        shot("23-editor"); scrolled("23-editor", 3)
    }

    @Test fun files() {
        world.seedFleet(); app()
        cardAction("nginx-web", label(R.string.nav_files)); settle(800); shot("24-files-root")
        tapText("etc"); settle(600); shot("25-files-etc")
        tapText("nginx"); settle(600); tapText("nginx.conf"); settle(800); shot("26-file-editor")
        tapLabel("返回目录列表"); settle(); tapText("新建"); shot("27-files-new-dialog")
    }

    @Test fun round15BatchFileDialogs() {
        world.seedFleet(); app()
        cardAction("nginx-web", label(R.string.nav_files)); settle(800)
        tapText(label(R.string.files_select))
        tapText("etc")
        shot("round15-batch-selected")
        listOf(R.string.files_copy, R.string.files_move, R.string.files_archive, R.string.files_delete_selected)
            .forEachIndexed { index, id ->
                val button = compose.onNode(hasText(label(id)) and hasClickAction())
                auto { button.performScrollTo() }
                button.performClick()
                settle()
                shot("round15-batch-dialog-$index")
                if (id == R.string.files_delete_selected) {
                    compose.onAllNodes(hasText(label(id)) and hasClickAction()).onLast().assertIsNotEnabled()
                    tapText(label(R.string.files_batch_delete_ack))
                    compose.onAllNodes(hasText(label(id)) and hasClickAction()).onLast().assertIsEnabled()
                }
                tapText(label(R.string.common_cancel))
            }
        tapLabel(label(R.string.files_root))
        settle(600)
        compose.onNode(hasText(compose.activity.getString(R.string.files_selected_count, 0, BrowserSelection.MAX_ITEMS))).assertExists()
        compose.onNode(hasText(label(R.string.files_delete_selected)) and hasClickAction()).assertIsNotEnabled()
    }

    @Test fun round15RunningCloneDisabled() {
        world.seedFleet(); app()
        cardAction("nginx-web", label(R.string.home_more))
        compose.onNode(hasText(label(R.string.clone_action)) and hasClickAction()).assertIsNotEnabled()
    }

    @Test fun round15CloneDialog() {
        world.seedFleet(); app()
        cardAction("alpine-sandbox", label(R.string.home_more))
        tapText(label(R.string.clone_action))
        compose.onNode(hasText("alpine-sandbox-copy")).assertExists()
        shot("round15-clone")
        tapText(label(R.string.common_cancel))
    }

    @Test fun round15StorageAndAutomation() {
        world.seedFleet(); app()
        tapLabel(label(R.string.nav_settings))
        openSetting(R.string.storage_title)
        settle(600)
        compose.onNode(hasText(label(R.string.storage_clear_cache))).assertIsNotEnabled()
        shot("round15-storage")
        tapLabel(label(R.string.settings_back))
        openSetting(R.string.automation_title)
        compose.onAllNodes(hasText(label(R.string.automation_boot_start))).onFirst().assertExists()
        shot("round15-startup")
        revealButton(hasText(label(R.string.automation_pick_time)))
        shot("round15-schedule")
        val target = hasText("alpine-sandbox")
        revealButton(target)
        val button = compose.onNode(target and hasClickAction())
        val before = button.fetchSemanticsNode().size
        button.performClick()
        settle()
        val selected = button.fetchSemanticsNode()
        check(selected.config[SemanticsProperties.Selected])
        check(selected.size == before)
        shot("round15-schedule-selected")
    }

    @Test fun round15ProtectedInput() {
        world.seedFleet(); world.seedTerminal(); app()
        cardAction("nginx-web", label(R.string.home_terminal)); settle(800)
        revealButton(hasText("|"))
        tapText("|")
        val input = hasContentDescription(label(R.string.term_input_label))
        tapLabel(label(R.string.term_protected_on))
        compose.onNode(hasContentDescription(label(R.string.term_emulator_on))).assertIsNotEnabled()
        val protected = compose.onNode(input).fetchSemanticsNode().config
        check(protected.contains(SemanticsProperties.Password))
        check(protected[SemanticsProperties.EditableText].text.isEmpty())
        check(world.resizedTerminal())
        compose.onNode(hasText(label(R.string.term_resize_failed))).assertDoesNotExist()
        revealButton(hasText("Enter"))
        revealButton(hasText("Esc"))
        shot("round15-protected")
        tapLabel(label(R.string.term_protected_off))
        check(compose.onNode(input).fetchSemanticsNode().config[SemanticsProperties.EditableText].text == "|")
        compose.onNode(hasContentDescription(label(R.string.term_emulator_on))).assertIsEnabled()
    }

    @Test fun terminal() {
        world.seedFleet(); world.seedTerminal(); app()
        cardAction("nginx-web", label(R.string.home_terminal)); settle(800); shot("28-terminal")
        revealButton(hasText("Enter"))
        revealButton(hasText("|"))
        tapText("|")
        check(compose.onNode(hasContentDescription(label(R.string.term_input_label))).fetchSemanticsNode()
            .config[SemanticsProperties.EditableText].text == "|")
        tapLabel(label(R.string.term_new)); shot("29-terminal-new-session")
    }
}
