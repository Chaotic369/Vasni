package com.vani.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.isActive
import kotlin.math.*

/** True while the app is at least STARTED. Animations stop when hidden. */
@Composable fun rememberVisible(): State<Boolean> {
    val owner = LocalLifecycleOwner.current
    val v = remember { mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    DisposableEffect(owner) {
        val o = LifecycleEventObserver { _, _ -> v.value = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }
        owner.lifecycle.addObserver(o); onDispose { owner.lifecycle.removeObserver(o) }
    }
    return v
}

/** Thin curved geometric rings that rotate slowly and speed up while listening. */
@Composable fun GeoRings(listening: Boolean, color: Color, size: Dp, modifier: Modifier = Modifier) {
    val visible by rememberVisible(); val calm = reducedMotion()
    var angle by remember { mutableFloatStateOf(0f) }
    val speed by animateSpeed(if (listening) 90f else 14f)
    LaunchedEffect(visible, calm) {
        if (!visible || calm) return@LaunchedEffect
        var last = withFrameNanos { it }
        while (isActive) { val now = withFrameNanos { it }; angle = (angle + speed * (now - last) / 1_000_000_000f) % 360f; last = now }
    }
    Canvas(modifier.size(size)) {
        val c = Offset(this.size.width / 2, this.size.height / 2); val r = this.size.minDimension / 2
        val a = if (listening) 1f else .6f
        for (i in 0 until 3) {
            val rr = r * (0.55f + i * 0.22f); val dir = if (i % 2 == 0) 1 else -1
            rotate(angle * dir * (1f + i * .35f), c) {
                drawArc(color.copy(alpha = a), 10f, 120f, false, Offset(c.x - rr, c.y - rr), Size(rr * 2, rr * 2), style = Stroke(1.2f))
                drawArc(color.copy(alpha = a * .7f), 160f, 70f, false, Offset(c.x - rr, c.y - rr), Size(rr * 2, rr * 2), style = Stroke(1.2f))
                drawArc(color.copy(alpha = a * .5f), 260f, 80f, false, Offset(c.x - rr, c.y - rr), Size(rr * 2, rr * 2), style = Stroke(1.2f))
            }
        }
        // thin hexagon
        val hr = r * .5f; val p = Path()
        for (k in 0..5) { val t = Math.toRadians(60.0 * k + angle * .5); val x = c.x + hr * cos(t).toFloat(); val y = c.y + hr * sin(t).toFloat(); if (k == 0) p.moveTo(x, y) else p.lineTo(x, y) }
        p.close(); drawPath(p, color.copy(alpha = a * .6f), style = Stroke(1f))
    }
}

@Composable private fun animateSpeed(target: Float): State<Float> {
    val s = remember { mutableFloatStateOf(target) }
    LaunchedEffect(target) { while (abs(s.floatValue - target) > .5f) { s.floatValue += (target - s.floatValue) * .08f; withFrameNanos { } }; s.floatValue = target }
    return s
}

/** Thin flowing wave grid; bends toward touch and ripples on tap. Pauses when hidden, static with reduced motion. */
@Composable fun WaveGrid(color: Color, modifier: Modifier = Modifier) {
    val visible by rememberVisible(); val calm = reducedMotion()
    var t by remember { mutableFloatStateOf(0f) }
    var touch by remember { mutableStateOf<Offset?>(null) }
    var ripple by remember { mutableStateOf<Pair<Offset, Float>?>(null) }
    LaunchedEffect(visible, calm) {
        if (!visible || calm) return@LaunchedEffect
        var last = withFrameNanos { it }
        while (isActive) {
            val now = withFrameNanos { it }; val dt = (now - last) / 1_000_000_000f; last = now
            t += dt; ripple = ripple?.let { (o, age) -> if (age > 1.6f) null else o to age + dt }
        }
    }
    Canvas(modifier.fillMaxSize().pointerInput(Unit) {
        awaitEachGesture {
            val d = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            touch = d.position; ripple = d.position to 0f
            do { val e = awaitPointerEvent(PointerEventPass.Initial); touch = e.changes.firstOrNull()?.takeIf { it.pressed }?.position } while (e.changes.any { it.pressed })
            touch = null
        }
    }) {
        val cols = 14; val rows = 22; val w = size.width; val h = size.height
        fun pt(i: Int, j: Int): Offset {
            var x = w * i / cols; var y = h * j / rows
            y += sin(t * .9f + i * .6f) * 6f + cos(t * .6f + j * .5f) * 3f
            touch?.let { o -> val dx = o.x - x; val dy = o.y - y; val d = hypot(dx, dy); val k = exp(-d / 140f) * 18f; if (d > 1f) { x += dx / d * k; y += dy / d * k } }
            ripple?.let { (o, age) -> val d = hypot(o.x - x, o.y - y); val front = age * 520f; val k = exp(-((d - front) / 50f).pow(2)) * 14f * (1.6f - age).coerceAtLeast(0f) / 1.6f
                if (d > 1f) { x += (x - o.x) / d * k; y += (y - o.y) / d * k } }
            return Offset(x, y)
        }
        for (j in 0..rows) { val p = Path(); for (i in 0..cols) { val q = pt(i, j); if (i == 0) p.moveTo(q.x, q.y) else p.lineTo(q.x, q.y) }; drawPath(p, color.copy(alpha = .10f), style = Stroke(1f)) }
        for (i in 0..cols) { val p = Path(); for (j in 0..rows) { val q = pt(i, j); if (j == 0) p.moveTo(q.x, q.y) else p.lineTo(q.x, q.y) }; drawPath(p, color.copy(alpha = .07f), style = Stroke(1f)) }
    }
}
