package com.vani.app

import com.vani.app.assistant.IntentMatcher
import com.vani.app.assistant.LocalIntent
import com.vani.app.data.*
import com.vani.app.data.Target
import com.vani.app.gemini.PlanResult
import com.vani.app.gemini.PlanValidator
import org.junit.Assert.*
import org.junit.Test

class InputTemplateTest {
    private val steps = listOf(Step(StepType.TAP, Target(text = "{contact}")), Step(StepType.SET_TEXT, Target(viewId = "x:id/in"), "Hi {contact}, {msg}"))
    @Test fun findsDistinctVariables() = assertEquals(listOf("contact", "msg"), InputTemplate.variablesIn(steps))
    @Test fun missingReportsBlank() = assertEquals(listOf("msg"), InputTemplate.missing(steps, mapOf("contact" to "Rahul", "msg" to " ")))
    @Test fun substitutesEverywhere() {
        val s = InputTemplate.apply(steps[1], mapOf("contact" to "Rahul", "msg" to "hello"))
        assertEquals("Hi Rahul, hello", s.value)
        assertEquals("Rahul", InputTemplate.apply(steps[0], mapOf("contact" to "Rahul")).target?.text)
    }
    @Test fun unknownBracesStayVisible() = assertEquals("a {b}", InputTemplate.apply("a {b}", emptyMap()))
}

class IntentMatcherTest {
    private val wa = AppDef("com.whatsapp", "WhatsApp"); private val sp = AppDef("com.spotify.music", "Spotify")
    private val send = ActionDef(1, "com.whatsapp", "message {contact} {text}", listOf(Step(StepType.TAP, Target(text = "{contact}"))))
    private val undefined = ActionDef(2, "com.spotify.music", "play liked songs")
    private val like = ActionDef(3, "com.spotify.music", "like song", listOf(Step(StepType.TAP, Target(contentDesc = "Like"))))
    private val m = IntentMatcher(listOf(wa, sp), listOf(send, undefined, like), listOf(ContactAlias("mom", "Mother", "+911234")))

    @Test fun callsAlias() = assertTrue(m.match("Vani, call mom") is LocalIntent.CallContact)
    @Test fun opensApp() = assertEquals(wa, (m.match("open whatsapp") as LocalIntent.OpenApp).app)
    @Test fun opensAppByPrefix() = assertEquals(sp, (m.match("please open spot") as LocalIntent.OpenApp).app)
    @Test fun extractsInputs() {
        val r = m.match("message Rahul hello there") as LocalIntent.RunAction
        assertEquals(mapOf("contact" to "Rahul", "text" to "hello there"), r.inputs)
    }
    @Test fun undefinedActionNeedsSetup() = assertTrue(m.match("play liked songs") is LocalIntent.NeedsSetup)
    @Test fun definedActionWithoutVariablesRuns() = assertTrue(m.match("like song on spotify") is LocalIntent.RunAction)
    @Test fun actionNameWithoutValuesAsksForInputs() { val r = m.match("message") ; assertTrue(r is LocalIntent.NeedInputs || r is LocalIntent.None) }
    @Test fun unknownGoesToAi() = assertEquals(LocalIntent.None, m.match("what is the weather"))
    @Test fun unknownContactIsNotACall() = assertEquals(LocalIntent.None, m.match("call dad"))
}

class PlanValidatorTest {
    private val installed = setOf("com.whatsapp")
    @Test fun acceptsGoodPlan() {
            val p = Plan("x", listOf(
                PlanStep("LAUNCH", packageName = "com.whatsapp"),
                PlanStep("TAP", text = "Chats"),
                PlanStep("SET_TEXT", text = "Search", value = "hi"),
                PlanStep("SCROLL", value = "down"),
                PlanStep("HOLD", text = "Chats", holdMs = 900),
                PlanStep("WAIT_UNTIL", value = "settled", timeoutMs = 2000),
                PlanStep("IF_PRESENT", value = "Allow", elseAction = "skip_next"),
                PlanStep("ON_ERROR", value = "continue"),
                PlanStep("AI_STEP", value = "dismiss any popup")
            ))
            assertTrue(PlanValidator.validate(p, installed) is PlanResult.Ok)
        }
    @Test fun rejectsUnknownTypeUnknownAppAndMissingTarget() {
        val p = Plan("x", listOf(PlanStep("HACK"), PlanStep("LAUNCH", packageName = "evil.app"), PlanStep("TAP"), PlanStep("SWIPE", value = "diagonal")))
        val r = PlanValidator.validate(p, installed) as PlanResult.Invalid
        assertEquals(4, r.errors.size)
    }
    @Test fun rejectsEmptyPlan() = assertTrue(PlanValidator.validate(Plan(), installed) is PlanResult.Invalid)
}

class SafetyTest {
    @Test fun flagsRiskyWords() = assertTrue(Safety.isRisky("Delete message for everyone", emptyList()))
    @Test fun doesNotFlagSubstrings() = assertFalse(Safety.isRisky("Open spending dashboard", emptyList()))
    @Test fun looksAtStepText() = assertTrue(Safety.isRisky("x", listOf(Step(StepType.TAP, Target(text = "Send")))))
}

class MessageIntentTest {
    private val m = IntentMatcher(listOf(AppDef("com.whatsapp", "WhatsApp")), emptyList(), emptyList())
    @Test fun openAppThenMessageKeepsCase() = assertEquals("RCB Hai done", (m.match("open WhatsApp message RCB Hai done") as LocalIntent.Message).rest)
    @Test fun plainMessage() = assertEquals("Rahul hi there", (m.match("Vani, message Rahul hi there") as LocalIntent.Message).rest)
    @Test fun otherAppIsNotWhatsApp() = assertEquals(LocalIntent.None, m.match("open spotify message x"))
}
