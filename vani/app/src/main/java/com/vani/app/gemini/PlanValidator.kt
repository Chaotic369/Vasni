package com.vani.app.gemini

import com.vani.app.data.*
import com.vani.app.data.Target

sealed interface PlanResult {
    data class Ok(val steps: List<Step>) : PlanResult
    data class Invalid(val errors: List<String>) : PlanResult
}

object PlanValidator {
    private val dirs = setOf("up", "down", "left", "right")
    private const val MAX_STEPS = 40

    fun validate(plan: Plan, installed: Set<String>): PlanResult {
        val errors = mutableListOf<String>()
        if (plan.steps.isEmpty()) errors += "The plan has no steps."
        if (plan.steps.size > MAX_STEPS) errors += "The plan has more than $MAX_STEPS steps."
        val steps = plan.steps.mapIndexedNotNull { i, p ->
            val n = i + 1
            val type = runCatching { StepType.valueOf(p.type.trim().uppercase().replace(Regex("[\\s-]+"), "_").replace(Regex("[^A-Z_]"), "")) }.getOrNull()
            if (type == null) { errors += "Step $n: unknown type \"${p.type}\"."; return@mapIndexedNotNull null }
            val target = Target(viewId = p.viewId?.takeIf { it.isNotBlank() }, text = p.text?.takeIf { it.isNotBlank() }, contentDesc = p.contentDesc?.takeIf { it.isNotBlank() })
            val hasTarget = target.viewId != null || target.text != null || target.contentDesc != null
            when (type) {
                StepType.LAUNCH -> {
                    val pkg = p.packageName ?: p.value
                    if (pkg.isNullOrBlank()) errors += "Step $n: LAUNCH needs packageName."
                    else if (pkg !in installed) errors += "Step $n: $pkg is not an app Vani knows about."
                    Step(type, value = pkg)
                }
                StepType.TAP, StepType.LONG_PRESS -> { if (!hasTarget) errors += "Step $n: ${type.name} needs a target."; Step(type, target, timeoutMs = p.timeoutMs ?: 5000) }
                                StepType.HOLD -> { if (!hasTarget) errors += "Step $n: HOLD needs a target."; Step(type, target, holdMs = (p.holdMs ?: 700).coerceIn(200, 10_000), timeoutMs = p.timeoutMs ?: 5000) }
                                StepType.SET_TEXT -> {
                                    if (p.value == null) errors += "Step $n: SET_TEXT needs value."
                                    Step(type, target, p.value, timeoutMs = p.timeoutMs ?: 5000, mode = p.mode)
                                }
                                StepType.SCROLL, StepType.SWIPE -> {
                                                    val d = p.value?.lowercase()?.replace(Regex("[^a-z]"), "")
                                                    if (d !in dirs) errors += "Step $n: direction must be up, down, left or right."
                                                    Step(type, if (hasTarget) target else null, value = d, mode = p.mode, amount = p.amount)
                                                }
                                StepType.PINCH -> Step(type, if (hasTarget) target else null, value = if (p.value?.trim()?.lowercase() == "out") "out" else "in", amount = p.amount)
                                StepType.SELECT_TEXT -> Step(type, if (hasTarget) target else null, value = p.value?.takeIf { it.isNotBlank() } ?: "all")
                                StepType.GLOBAL -> { if (p.value.isNullOrBlank()) errors += "Step $n: GLOBAL needs value (home, recents, notifications, quick_settings, lock_screen...)."; Step(type, value = p.value) }
                                StepType.SYSTEM -> { if (p.value.isNullOrBlank() || !p.value.contains('=')) errors += "Step $n: SYSTEM needs value like brightness=50."; Step(type, value = p.value) }
                                StepType.BACK -> Step(type)
                                StepType.SUBMIT -> Step(type)
                                StepType.OPEN_URL -> { if (p.value.isNullOrBlank()) errors += "Step $n: OPEN_URL needs value (the address)."; Step(type, value = p.value) }
                                StepType.WEB_SEARCH -> { if (p.value.isNullOrBlank()) errors += "Step $n: WEB_SEARCH needs value (the query)."; Step(type, value = p.value) }
                                StepType.WAIT -> { if (p.value?.toLongOrNull()?.let { it in 0..60_000 } != true) errors += "Step $n: WAIT needs 0-60000 ms."; Step(type, value = p.value) }
                                StepType.WAIT_UNTIL -> {
                                    if (p.value.isNullOrBlank()) errors += "Step $n: WAIT_UNTIL needs a condition or text."
                                    Step(type, value = p.value, timeoutMs = (p.timeoutMs ?: 8000).coerceIn(500, 30_000))
                                }
                                StepType.IF_PRESENT -> {
                                    if (p.value.isNullOrBlank()) errors += "Step $n: IF_PRESENT needs text or condition to check."
                                    Step(type, value = p.value, elseAction = p.elseAction)
                                }
                                StepType.ON_ERROR -> {
                                    val mode = p.value?.trim()?.lowercase()
                                    if (mode !in setOf("abort", "continue", "skip_next")) errors += "Step $n: ON_ERROR value must be abort, continue, or skip_next."
                                    Step(type, value = mode)
                                }
                                StepType.IF, StepType.ELSE, StepType.END_IF, StepType.LOOP, StepType.END_LOOP, StepType.END, StepType.SET_VAR -> Step(type, value = p.value, elseAction = p.elseAction)
                                                                StepType.AI_STEP -> {
                                    if (p.value.isNullOrBlank()) errors += "Step $n: AI_STEP needs a goal."
                                    Step(type, value = p.value)
                                }
            }
        }
        return if (errors.isEmpty()) PlanResult.Ok(steps) else PlanResult.Invalid(errors)
    }
}
