package com.vani.app.data

object InputTemplate {
    private val rx = Regex("\\{([A-Za-z_][A-Za-z0-9_ ]{0,30})\\}")

    private fun texts(s: Step) = listOfNotNull(s.value, s.target?.text, s.target?.contentDesc)

    fun variablesIn(steps: List<Step>): List<String> =
        steps.flatMap { texts(it) }.flatMap { t -> rx.findAll(t).map { it.groupValues[1].trim() }.toList() }.distinct()

    fun missing(steps: List<Step>, inputs: Map<String, String>): List<String> =
        variablesIn(steps).filter { inputs[it].isNullOrBlank() }

    fun apply(text: String?, inputs: Map<String, String>): String? =
        text?.let { rx.replace(it) { m -> inputs[m.groupValues[1].trim()] ?: m.value } }

    fun apply(step: Step, inputs: Map<String, String>): Step = step.copy(
        value = apply(step.value, inputs),
        target = step.target?.copy(text = apply(step.target.text, inputs), contentDesc = apply(step.target.contentDesc, inputs)),
    )
}
