package com.vani.app.assistant

/** "Only act when I say Vani": decides whether a spoken sentence is addressed to Vani. */
object VaniGate {
    private val rx = Regex("""^[\s\p{P}]*(?:(?:hey|ok|okay|hi|hello)[\s,]+)?(?:vani|vaani|vanee|vaanee|wani|waani|vanni)\b[\s,.:;!?\-]*""", RegexOption.IGNORE_CASE)

    /** The sentence without the leading "Vani" (empty if only "Vani" was said), or null when it did not start with Vani. */
    fun strip(t: String): String? {
        val m = rx.find(t) ?: return null
        return t.substring(m.range.last + 1).trim()
    }

    const val WAKE_RULE = "\n\nWAKE WORD MODE IS ON: act and speak ONLY when the user's sentence begins with \"Vani\" (it may be transcribed Vaani). Everything else is background talk that is not meant for you: say nothing and call no tools, stay completely silent. The one exception is a direct answer to a question you just asked. When addressed, ignore the word Vani itself and do what follows it. If the user says only \"Vani\", reply with just \"Yes?\"."
}
