package com.vani.app.data

import kotlinx.serialization.Serializable

enum class StepType(val label: String) {
    LAUNCH("Launch app"), TAP("Tap"), LONG_PRESS("Long-press"), HOLD("Hold"), SET_TEXT("Set text"),
    SCROLL("Scroll"), SWIPE("Swipe"), BACK("Back"), WAIT("Wait"), WAIT_UNTIL("Wait until"),
    IF_PRESENT("If present"), ON_ERROR("On error"), AI_STEP("AI step"),
    SUBMIT("Enter / Search"), OPEN_URL("Open URL"), WEB_SEARCH("Web search"),
        IF("If"), ELSE("Else"), END_IF("End if"), LOOP("Repeat"), END_LOOP("End repeat"), END("End"), SET_VAR("Set variable"),
        PINCH("Pinch / zoom"), SELECT_TEXT("Select text"), GLOBAL("System action"), SYSTEM("System setting")
}

/** How to find a UI element. Tried in order: viewId, text, contentDesc, then relative position. */
@Serializable
data class Target(
    val viewId: String? = null,
    val text: String? = null,
    val contentDesc: String? = null,
    val relX: Float? = null,
    val relY: Float? = null,
) {
    fun describe(): String = listOfNotNull(
        viewId?.let { "id=$it" }, text?.let { "text=\"$it\"" },
        contentDesc?.let { "desc=\"$it\"" },
        if (relX != null && relY != null) "pos=(%.2f,%.2f)".format(relX, relY) else null,
    ).joinToString(", ").ifEmpty { "screen" }
}

@Serializable
data class Step(
    val type: StepType,
    val target: Target? = null,
    /** SET_TEXT: text. LAUNCH: package. SCROLL/SWIPE: up|down|left|right. WAIT: millis. OPEN_URL: url. WEB_SEARCH: query. May contain {vars}. */
    val value: String? = null,
    val timeoutMs: Long = 5000,
    val retries: Int = 1,
    val holdMs: Long = 700,
    val elseAction: String? = null,
    /** SET_TEXT: replace (default) | append. SCROLL: fast | top | bottom | until (target text to find). */
    val mode: String? = null,
    /** SCROLL: fraction of the scroll area to travel (0.1-0.95). PINCH: finger span as a fraction of the screen. */
    val amount: Float? = null,
    /** Learned skills: the app that was in front right after this step worked. A replay that lands elsewhere stops here instead of carrying on. */
    val pkgAfter: String? = null,
)

@Serializable
data class ActionDef(
    val id: Long = 0,
    val packageName: String,
    val name: String,
    val steps: List<Step> = emptyList(),
    val phrases: List<String> = emptyList(),
) {
    val isDefined get() = steps.isNotEmpty()
    val inputs: List<String> get() = InputTemplate.variablesIn(steps)
    val risky: Boolean get() = Safety.isRisky(name, steps)
}

@Serializable data class AppDef(val packageName: String, val label: String, val manual: Boolean = false)
@Serializable data class ContactAlias(val alias: String, val contactName: String, val number: String)

@Serializable
data class ExportBundle(
    val version: Int = 1,
    val apps: List<AppDef> = emptyList(),
    val actions: List<ActionDef> = emptyList(),
    val aliases: List<ContactAlias> = emptyList(),
)

/** Plan returned by Gemini; checked by PlanValidator before it is shown. */
@Serializable data class Plan(val summary: String = "", val steps: List<PlanStep> = emptyList())
@Serializable
data class PlanStep(
    val type: String,
    val packageName: String? = null,
    val text: String? = null,
    val contentDesc: String? = null,
    val viewId: String? = null,
    val value: String? = null,
    val holdMs: Long? = null,
    val timeoutMs: Long? = null,
    val elseAction: String? = null,
    val mode: String? = null,
    val amount: Float? = null,
)
