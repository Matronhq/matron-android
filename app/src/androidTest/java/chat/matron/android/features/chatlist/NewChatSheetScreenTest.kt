package chat.matron.android.features.chatlist

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import chat.matron.android.MainActivity
import chat.matron.android.designsystem.MatronAppearance
import chat.matron.android.designsystem.MatronTheme
import chat.matron.android.journal.DeviceDTO
import chat.matron.android.journal.RPCReply
import chat.matron.android.models.SyncConnectionState
import chat.matron.android.viewmodels.AgentRPCProviding
import chat.matron.android.viewmodels.BoxCapacity
import chat.matron.android.viewmodels.BoxCapacityCaching
import chat.matron.android.viewmodels.BoxStatus
import chat.matron.android.viewmodels.CachedBoxCapacity
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.Json
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** New Chat's folder step, drawn from one fixture box; no server or account required. */
@RunWith(AndroidJUnit4::class)
class NewChatSheetScreenTest {
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    private fun text(value: String): UiObject2 =
        checkNotNull(device.wait(Until.findObject(By.text(value)), 5_000)) { "Missing $value" }

    // Optional review artifacts, containing only the fixture below.
    private fun screenshot(name: String) {
        if (InstrumentationRegistry.getArguments().getString("screenshots") != "true") return
        device.waitForIdle()
        Thread.sleep(800)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.getExternalFilesDir(null), "new-chat").apply { mkdirs() }
        assertTrue(device.takeScreenshot(File(directory, "$name.png")))
    }

    @OptIn(ExperimentalMaterial3Api::class)
    private fun show(appearance: MatronAppearance) =
        ActivityScenario.launch(MainActivity::class.java).also { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    MatronTheme(appearance) {
                        Surface(Modifier.fillMaxSize()) {
                            ModalBottomSheet(onDismissRequest = {}, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                                NewChatSheet(
                                    api = OneBox,
                                    capacityCache = EmptyCapacityCache,
                                    prepareConversation = {},
                                    onCreated = {},
                                    onCancel = {},
                                )
                            }
                        }
                    }
                }
            }
        }

    @Test
    fun effortPicker_picksALevelAndHidesForCodex() {
        for (appearance in listOf(MatronAppearance.Light, MatronAppearance.Dark)) {
            show(appearance).use {
                text("Model")
                screenshot("effort-${appearance.rawValue}")
                text("Effort")
                text("Default (High)").click()
                text("Max")
                screenshot("effort-menu-${appearance.rawValue}")
                text("Max").click()
                assertTrue(device.wait(Until.gone(By.text("Default (High)")), 5_000))
                screenshot("effort-picked-${appearance.rawValue}")

                text("Codex").click()
                assertTrue("a Codex session takes no Claude effort", device.wait(Until.gone(By.text("Effort")), 5_000))
                screenshot("effort-codex-${appearance.rawValue}")
                text("Claude Code").click()
                text("Max")
            }
        }
    }

    /** One connected box, so the sheet opens on its folders. */
    private object OneBox : AgentRPCProviding {
        override suspend fun devices(): List<DeviceDTO> = listOf(
            DeviceDTO(
                id = 2, kind = "agent", name = "box-a", createdAt = 0, cursor = 0, lag = 0,
                lastSeenAt = System.currentTimeMillis(), isSelf = false, connected = true,
            ),
        )

        override suspend fun agentRequest(agentDeviceID: Long, method: String, paramsJson: String): RPCReply =
            RPCReply.Ok(
                Json.parseToJsonElement(
                    """{"folders":[{"path":"~/projects/shop","last_used":${System.currentTimeMillis() - 3_600_000}},
                        {"path":"~/projects/docs","last_used":${System.currentTimeMillis() - 90_000_000}}],
                        "default_agent":"claude",
                        "agent_options":[{"value":"claude","label":"Claude Code"},{"value":"codex","label":"Codex"}],
                        "default_model":"fable",
                        "model_options":[{"value":"fable","label":"Fable"},{"value":"opus","label":"Opus"},{"value":"sonnet","label":"Sonnet"}],
                        "default_effort":"high",
                        "effort_options":[{"value":"low","label":"Low"},{"value":"medium","label":"Medium"},{"value":"high","label":"High"},
                            {"value":"xhigh","label":"X-High"},{"value":"max","label":"Max"}]}""",
                ),
            )

        override fun boxStatusUpdates(): Flow<Pair<Long, BoxStatus>> = emptyFlow()

        override fun connectionState(): StateFlow<SyncConnectionState> = MutableStateFlow(SyncConnectionState.Running)
    }

    private object EmptyCapacityCache : BoxCapacityCaching {
        override fun loadAll(): Map<Long, CachedBoxCapacity> = emptyMap()
        override fun save(capacity: BoxCapacity, agentID: Long, capturedAtMs: Long) {}
        override fun prune(keeping: Set<Long>) {}
    }
}
