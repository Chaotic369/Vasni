package com.vani.app

import com.vani.app.assistant.SkillCompiler
import com.vani.app.assistant.TaskJournal
import com.vani.app.assistant.TaskRecord
import com.vani.app.data.*
import com.vani.app.data.Target
import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.encodeToString

class SkillTests {
    @Test fun templatizeReplacesLiteralsWithPlaceholders() {
        val steps = listOf(
            Step(StepType.LAUNCH, value = "com.whatsapp"),
            Step(StepType.TAP, Target(text = "Mom", relX = .5f, relY = .2f)),
            Step(StepType.SET_TEXT, value = "I am late"),
        )
        val out = SkillCompiler.templatize(steps, mapOf("contact" to "Mom", "message" to "I am late"))
        assertEquals("{contact}", out[1].target?.text)
        assertEquals("{message}", out[2].value)
        assertEquals("com.whatsapp", out[0].value)          // package names are never templated
        assertEquals(listOf("contact", "message"), InputTemplate.variablesIn(out))
    }

    @Test fun compactDropsRepeatsAndAddsLaunch() {
        val raw = listOf(
            Step(StepType.SET_TEXT, Target(relX = .5f, relY = .9f), value = "hel"),
            Step(StepType.SET_TEXT, Target(relX = .5f, relY = .9f), value = "hello"),
            Step(StepType.SUBMIT),
        )
        val out = SkillCompiler.compact(raw, "com.whatsapp")
        assertEquals(StepType.LAUNCH, out.first().type)
        assertEquals("com.whatsapp", out.first().value)
        assertEquals(1, out.count { it.type == StepType.SET_TEXT })
        assertEquals("hello", out.first { it.type == StepType.SET_TEXT }.value)
    }

    @Test fun launcherStartPackageIsNotLaunched() {
        val out = SkillCompiler.compact(listOf(Step(StepType.LAUNCH, value = "com.x")), "com.google.android.apps.nexuslauncher")
        assertEquals(1, out.size)
    }

    @Test fun newStepTypesSurviveJson() {
        val s = Step(StepType.SCROLL, Target(text = "Settings"), value = "down", mode = "until", amount = 0.4f)
        val back = AppJson.decodeFromString<Step>(AppJson.encodeToString(Step.serializer(), s))
        assertEquals("until", back.mode); assertEquals(0.4f, back.amount)
        // old saved actions (no mode/amount) still load
        assertEquals(StepType.TAP, AppJson.decodeFromString<Step>("""{"type":"TAP"}""").type)
    }

    @Test fun taskRecordsSurviveJsonAndSummaryShowsContactAndSavedState() {
        val rec = TaskRecord(id = 1, goal = "message Rahul I am late", pkg = "com.whatsapp", contact = "Rahul", startedAt = 1000,
            steps = listOf(Step(StepType.LAUNCH, value = "com.whatsapp"), Step(StepType.TAP, Target(text = "Rahul", relX = .4f, relY = .3f))))
        val back = AppJson.decodeFromString<List<TaskRecord>>(AppJson.encodeToString(listOf(rec, rec.copy(id = 2, savedAs = "WhatsApp message"))))
        assertEquals("Rahul", back[0].contact); assertEquals(.4f, back[0].steps[1].target?.relX)
        val text = TaskJournal.summary(back, 8) { "t" }
        assertTrue(text.contains("for Rahul")); assertTrue(text.contains("not saved yet")); assertTrue(text.contains("saved as \"WhatsApp message\""))
        assertEquals("", TaskJournal.summary(listOf(rec.copy(steps = emptyList()))))
    }
}
