package com.vani.app

import com.vani.app.data.*
import com.vani.app.data.Target
import com.vani.app.executor.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** Fake accessibility tree: clicking a node can swap the screen, so verification logic is exercised for real. */
class FakeNode(
    override val viewId: String? = null, override val text: String? = null, override val contentDesc: String? = null,
    override val bounds: Bounds = Bounds(0, 0, 100, 100), override val editable: Boolean = false, override val password: Boolean = false,
    override val scrollable: Boolean = false, override var children: List<UiNode> = emptyList(), var onClick: (() -> Unit)? = null,
) : UiNode {
    var typed: String? = null
    override fun click(): Boolean { onClick?.invoke(); return onClick != null }
    override fun longClick() = false
    override fun setText(value: String): Boolean { typed = value; return true }
    override fun scroll(forward: Boolean) = false
}
class FakeEditText(id: String, val owner: FakeScreen, password: Boolean = false) : UiNode by FakeNode(viewId = id, editable = true, password = password) {
    override val text: String? get() = owner.fieldText
    override fun setText(value: String): Boolean { owner.fieldText = value; return true }
}

class FakeScreen : ScreenDriver {
    var pkg = "home"; var fieldText: String? = null; var tapCount = 0; var clock = 0L
    var screen = "list"
    var launched = mutableListOf<String>()
    private fun listScreen() = FakeNode(children = listOf(
        FakeNode(viewId = "com.app:id/row_rahul", text = "Rahul", bounds = Bounds(0, 100, 500, 200), onClick = { screen = "chat" }),
        FakeNode(viewId = "com.app:id/row_mom", text = "Mom", bounds = Bounds(0, 200, 500, 300), onClick = { screen = "chat" })))
    private fun chatScreen() = FakeNode(children = listOf(
        FakeEditText("com.app:id/input", this),
        FakeNode(viewId = "com.app:id/send", contentDesc = "Send", bounds = Bounds(400, 900, 500, 1000), onClick = { screen = "sent" }),
        FakeEditText("com.app:id/pw", this, password = true)))
    override suspend fun root(): UiNode? = when (screen) { "list" -> listScreen(); "chat" -> chatScreen(); else -> FakeNode(text = "Sent!") }
    override suspend fun currentPackage() = pkg
    override suspend fun screenSize() = 1000 to 2000
    override suspend fun tapAt(x: Int, y: Int): Boolean { tapCount++; return false }
    override suspend fun longPressAt(x: Int, y: Int) = false
        override suspend fun swipe(direction: String, gentle: Boolean) = false
        override suspend fun back() = false
        override suspend fun launch(packageName: String): Boolean { launched += packageName; pkg = packageName; return true }
    override suspend fun pause(ms: Long) { clock += ms }
}

class ExecutorTest {
    private val flow = listOf(
        Step(StepType.LAUNCH, value = "com.app"),
        Step(StepType.TAP, Target(text = "{contact}")),
        Step(StepType.SET_TEXT, Target(viewId = "com.app:id/input"), "{msg}"),
        Step(StepType.TAP, Target(contentDesc = "Send")),
    )

    @Test fun runsFullFlowWithSubstitution() = runTest {
        val d = FakeScreen(); val events = mutableListOf<StepEvent>()
        val err = StepExecutor(d).run(flow, mapOf("contact" to "Rahul", "msg" to "hello")) { events += it }
        assertNull(err); assertEquals("sent", d.screen); assertEquals("hello", d.fieldText)
        assertEquals(4, events.count { it is StepEvent.Done })
    }
    @Test fun refusesWhenInputsMissing() = runTest {
        val err = StepExecutor(FakeScreen()).run(flow, mapOf("contact" to "Rahul"))
        assertTrue(err!!.contains("msg"))
    }
    @Test fun failsClearlyWhenTargetMissing() = runTest {
        val d = FakeScreen()
        val err = StepExecutor(d).run(listOf(Step(StepType.TAP, Target(text = "Nobody"), timeoutMs = 1000, retries = 0)), emptyMap())
        assertTrue(err!!.contains("Could not find")); assertTrue(d.clock >= 1000)
    }
    @Test fun fallsBackToDescriptionThenPosition() = runTest {
        val d = FakeScreen(); d.screen = "chat"
        assertNull(StepExecutor(d).run(listOf(Step(StepType.TAP, Target(viewId = "gone:id/x", text = "nope", contentDesc = "send"))), emptyMap()))
        val d2 = FakeScreen(); d2.screen = "list"
        val m = NodeFinder.find(d2.root()!!, Target(relX = .2f, relY = .075f), 1000 to 2000)
        assertEquals("row_rahul", m?.node?.viewId?.substringAfter("/")?.removePrefix("id/"))
    }
    @Test fun detectsTapWithNoVisibleEffect() = runTest {
        val d = FakeScreen(); d.screen = "sent"
        val err = StepExecutor(d).run(listOf(Step(StepType.TAP, Target(relX = .5f, relY = .5f), timeoutMs = 500, retries = 0)), emptyMap())
        assertTrue(err!!.contains("no visible effect") || err.contains("rejected"))
    }
    @Test fun neverTypesIntoPasswordField() = runTest {
        val d = FakeScreen(); d.screen = "chat"
        val err = StepExecutor(d).run(listOf(Step(StepType.SET_TEXT, Target(viewId = "com.app:id/pw"), "secret", timeoutMs = 500, retries = 0)), emptyMap())
        assertNotEquals("secret", d.fieldText.takeIf { err == null }); 
    }
    @Test fun logDescriptionNeverContainsTypedText() { assertFalse(describeStep(Step(StepType.SET_TEXT, Target(viewId = "a"), "hunter2")).contains("hunter2")) }
    @Test fun cancellationAbortsImmediately() = runTest {
        val d = FakeScreen(); val job = launch { StepExecutor(d).run(listOf(Step(StepType.WAIT, value = "60000"), Step(StepType.LAUNCH, value = "never")), emptyMap()) }
        job.cancel(); job.join(); assertTrue(d.launched.isEmpty())
    }

    @Test fun fallsBackToOcrWhenNoNodeMatches() = runTest {
        val d = object : FakeScreenBase() { override suspend fun ocrFind(label: String) = if (label == "Pay") 500 to 900 else null }
        d.tapResult = true
        val err = StepExecutor(d).run(listOf(Step(StepType.TAP, Target(text = "Pay"), timeoutMs = 500, retries = 0)), emptyMap())
        // tap lands but the fake screen does not change, so the step fails on "no visible effect", not on "could not find"
        assertTrue(err!!.contains("no visible effect"))
        assertEquals(1, d.tapCount)
    }
    @Test fun submitFailsClearlyWhenDriverCannotSubmit() = runTest {
        val err = StepExecutor(FakeScreen()).run(listOf(Step(StepType.SUBMIT, retries = 0)), emptyMap())
        assertTrue(err!!.contains("Enter/Search"))
    }
    @Test fun openUrlAndSearchNeedValues() = runTest {
        assertNotNull(StepExecutor(FakeScreen()).run(listOf(Step(StepType.OPEN_URL, retries = 0)), emptyMap()))
        assertNotNull(StepExecutor(FakeScreen()).run(listOf(Step(StepType.WEB_SEARCH, value = " ", retries = 0)), emptyMap()))
    }
    @Test fun newStepsDescribeWithoutSecrets() {
            assertEquals("Press Enter / Search", describeStep(Step(StepType.SUBMIT)))
            assertTrue(describeStep(Step(StepType.WEB_SEARCH, value = "ranchi howrah trains")).contains("ranchi"))
        }
        @Test fun supportsHoldAndControlFlowSteps() = runTest {
            val d = FakeScreen()
            assertEquals("Hold pos=(0.50,0.50) (800 ms)", describeStep(Step(StepType.HOLD, Target(relX = .5f, relY = .5f), holdMs = 800)))
            assertEquals("Wait until \"settled\"", describeStep(Step(StepType.WAIT_UNTIL, value = "settled")))
            assertEquals("If present \"Search\"", describeStep(Step(StepType.IF_PRESENT, value = "Search")))
            assertEquals("On error -> continue", describeStep(Step(StepType.ON_ERROR, value = "continue")))
            assertEquals("AI step: \"dismiss popup\"", describeStep(Step(StepType.AI_STEP, value = "dismiss popup")))
            val err = StepExecutor(d).run(listOf(Step(StepType.ON_ERROR, value = "continue"), Step(StepType.WAIT_UNTIL, value = "settled", timeoutMs = 500)), emptyMap())
            assertNull(err)
        }
    }

open class FakeScreenBase : ScreenDriver {
    var tapResult = false; var tapCount = 0
    override suspend fun root(): UiNode? = FakeNode()
    override suspend fun currentPackage() = "home"
    override suspend fun screenSize() = 1000 to 2000
    override suspend fun tapAt(x: Int, y: Int): Boolean { tapCount++; return tapResult }
    override suspend fun longPressAt(x: Int, y: Int) = false
        override suspend fun swipe(direction: String, gentle: Boolean) = false
        override suspend fun back() = false
        override suspend fun launch(packageName: String) = false
    override suspend fun pause(ms: Long) {}
}
