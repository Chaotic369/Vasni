package com.vani.app

import com.vani.app.assistant.LocalControls
import com.vani.app.data.Target
import com.vani.app.executor.*
import org.junit.Assert.*
import org.junit.Test

class Round9Tests {
    @Test fun pauseAndStopMapToVerifiedMediaPause() {
        val m = LocalControls.match("pause")!!
        assertEquals("system_action", m.tool); assertEquals("media", m.args["key"]); assertEquals("pause", m.args["value"])
        assertEquals("pause", LocalControls.match("stop the music")!!.args["value"])
        assertEquals("play", LocalControls.match("resume")!!.args["value"])
        assertEquals("next", LocalControls.match("skip")!!.args["value"])
    }

    @Test fun positionLookupSkipsHiddenNodes() {
        val hidden = object : UiNode by FakeNode(text = "ghost", bounds = Bounds(0, 0, 1000, 2000)) { override val visible = false }
        val real = FakeNode(text = "real", bounds = Bounds(0, 0, 500, 500))
        val root = FakeNode(bounds = Bounds(0, 0, 1000, 2000), children = listOf(hidden, real))
        val m = NodeFinder.find(root, Target(relX = .1f, relY = .1f), 1000 to 2000)
        assertEquals("real", m?.node?.text)
    }

    @Test fun signatureSeesContentDescriptionChange() {
        assertNotEquals(FakeNode(contentDesc = "Play").signature(), FakeNode(contentDesc = "Pause").signature())
    }
}
