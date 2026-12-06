package com.vani.app

import com.vani.app.assistant.LocalControls
import org.junit.Assert.*
import org.junit.Test

/** Round 10: number words, the added controls, and when a control may run before the end-of-speech pause. */
class Round10Tests {
    private fun m(s: String) = LocalControls.match(s)
    private fun delay(s: String) = LocalControls.earlyDelayMs(s, m(s)!!)

    @Test fun numberWordsBecomeDigits() {
        assertEquals("120", LocalControls.digitize("one hundred twenty"))
        assertEquals("7 30", LocalControls.digitize("seven thirty"))
        assertEquals("25", LocalControls.digitize("twenty five"))
        assertEquals("music:50%", m("volume to fifty")!!.args["value"])
        assertEquals("19:30", m("alarm for seven thirty pm")!!.args["value"])
        assertEquals("300", m("set a five minute timer")!!.args["value"])
    }

    @Test fun quickWinsUseExistingActions() {
        assertEquals("landscape", m("rotate to landscape")!!.args["value"])
        assertEquals("30", m("screen timeout 30 seconds")!!.args["value"])
        assertEquals("wake_screen", m("wake the screen")!!.args["key"])
        assertEquals("up", m("bigger text")!!.args["value"])
        assertEquals("play_pause", m("play pause")!!.args["value"])
        assertEquals("launch_app", m("open camera")!!.tool)
        assertEquals("settings", m("open settings")!!.args["page"])
        assertEquals("dismiss_timer", m("stop timer")!!.args["key"])
        assertEquals("dismiss_alarm", m("cancel alarm")!!.args["key"])
        // the old behaviour is untouched
        assertEquals("rotation", m("rotate")!!.args["key"]); assertEquals("on", m("wifi on")!!.args["value"])
    }

    @Test fun gesturesAndAnswers() {
        assertEquals("0.8", m("swipe left")!!.args["x1"])
        assertEquals("send", m("tap send")!!.args["query"])
        assertEquals("hold_element", m("long press photos")!!.tool)
        assertEquals("12 times 8 is 96.", m("12 times 8")!!.args["value"])
        assertEquals("10 divided by 4 is 2.5.", m("what is 10 divided by 4")!!.args["value"])
        assertEquals("current_app", m("which app is open")!!.args["key"])
        assertEquals("wifi_state", m("am i on wifi")!!.args["key"])
        assertTrue(m("search cats on youtube")!!.args["url"]!!.endsWith("search_query=cats"))
        assertEquals("https://youtube.com", m("open youtube dot com")!!.args["url"])
        assertEquals("pizza", m("search for pizza")!!.args["query"])
    }

    @Test fun earlyFiringWaitsWhenMoreWordsCouldComeAfter() {
        assertEquals(LocalControls.EARLY_FAST_MS, delay("home"))
        assertEquals(LocalControls.EARLY_FAST_MS, delay("flashlight on"))
        assertEquals(LocalControls.EARLY_SLOW_MS, delay("volume to 5"))   // "5" could still become "50"
        assertEquals(LocalControls.EARLY_SLOW_MS, delay("play"))          // "play despacito"
        assertNull(delay("call 98765 43210"))                              // never dial a half-heard number
        assertNull(delay("tap send"))                                      // free text: wait for the end
        assertNull(delay("12 times 8"))
        assertNull(delay("alarm for seven"))                               // "seven thirty" may follow
    }
}
