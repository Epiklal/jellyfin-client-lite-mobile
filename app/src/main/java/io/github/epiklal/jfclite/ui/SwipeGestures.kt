package io.github.epiklal.jfclite.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

/**
 * Wie weit eine Wischgeste gerade ist. Mehrere Flächen können sich einen Zustand teilen
 * (Kopfzeile und Liedtext), dann bewegen sie sich gemeinsam.
 */
@Stable
class SwipeState(internal val scope: CoroutineScope) {
    internal val x = Animatable(0f)
    internal val y = Animatable(0f)
    internal var width = 1f
    internal var height = 1f
}

@Composable
fun rememberSwipeState(): SwipeState {
    val scope = rememberCoroutineScope()
    return remember { SwipeState(scope) }
}

/**
 * Lässt den Inhalt dem Finger folgen und blendet ihn dabei etwas aus.
 * Muss in der Kette nach [swipeGestures] stehen, sonst verschiebt sich die Fläche
 * unter dem Finger mit und die Geste misst zu wenig.
 */
fun Modifier.swipeOffset(state: SwipeState, vertical: Boolean = false): Modifier = graphicsLayer {
    val dx = state.x.value
    val dy = if (vertical) state.y.value else 0f
    translationX = dx
    translationY = dy
    alpha = (1f - maxOf(abs(dx) / state.width, abs(dy) / state.height) * 1.4f).coerceIn(0.15f, 1f)
}

/**
 * Wischen nach links = nächster Titel, nach rechts = vorheriger, dazu optional nach unten/oben.
 *
 * Kinder, die selbst ziehen oder scrollen (Liedtext, Positionsregler), bekommen jede Bewegung
 * zuerst; nehmen sie sie, bricht die Geste hier ab. Knöpfe nehmen keine Bewegung, ein Wisch
 * über einem Knopf wechselt also den Titel, statt ihn zu drücken.
 */
@Composable
fun Modifier.swipeGestures(
    state: SwipeState,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSwipeDown: (() -> Unit)? = null,
    onSwipeUp: (() -> Unit)? = null,
): Modifier {
    val next by rememberUpdatedState(onNext)
    val previous by rememberUpdatedState(onPrevious)
    val down by rememberUpdatedState(onSwipeDown)
    val up by rememberUpdatedState(onSwipeUp)
    val haptic = LocalHapticFeedback.current
    return pointerInput(state) {
        val minDistance = 64.dp.toPx()
        val minVelocity = 700.dp.toPx()
        awaitEachGesture {
            // Auch wenn ein Knopf oder eine Liedzeile den Druck schon genommen hat
            val first = awaitFirstDown(requireUnconsumed = false)
            state.width = size.width.toFloat().coerceAtLeast(1f)
            state.height = size.height.toFloat().coerceAtLeast(1f)
            val tracker = VelocityTracker()
            tracker.addPosition(first.uptimeMillis, first.position)
            var total = Offset.Zero
            var axis = Axis.NONE
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == first.id }
                if (change == null || change.isConsumed) {
                    // Ein Kind hat übernommen (Scrollen, Regler)
                    if (axis != Axis.NONE) state.settle()
                    return@awaitEachGesture
                }
                if (!change.pressed) {
                    if (axis == Axis.NONE) return@awaitEachGesture
                    change.consume()
                    val v = tracker.calculateVelocity()
                    if (axis == Axis.HORIZONTAL) {
                        val dir = sign(total.x)
                        val far = abs(total.x) > minDistance
                        val fast = abs(v.x) > minVelocity && sign(v.x) == dir
                        if (far || fast) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            state.skip(dir) { if (dir < 0) next() else previous() }
                        } else {
                            state.settle()
                        }
                    } else {
                        val dir = sign(total.y)
                        val far = abs(total.y) > minDistance
                        val fast = abs(v.y) > minVelocity && sign(v.y) == dir
                        val action = if (dir > 0) down else up
                        if ((far || fast) && action != null) {
                            state.scope.launch { state.y.snapTo(0f) }
                            action()
                        } else {
                            state.settle()
                        }
                    }
                    return@awaitEachGesture
                }
                tracker.addPosition(change.uptimeMillis, change.position)
                total += change.positionChange()
                if (axis == Axis.NONE) {
                    // Schwelle je Richtung, wie Regler und Listen sie auch nehmen: so gewinnt
                    // bei gleichem Weg das Kind, weil es die Bewegung vor uns sieht
                    val slop = viewConfiguration.touchSlop
                    axis = when {
                        abs(total.x) > slop && abs(total.x) >= abs(total.y) -> Axis.HORIZONTAL
                        abs(total.y) > slop -> Axis.VERTICAL
                        else -> Axis.NONE
                    }
                    if (axis == Axis.VERTICAL && (if (total.y > 0) down else up) == null) return@awaitEachGesture
                }
                if (axis != Axis.NONE) {
                    change.consume()
                    val pos = total
                    val dragAxis = axis
                    state.scope.launch {
                        if (dragAxis == Axis.HORIZONTAL) {
                            state.x.snapTo(pos.x)
                        } else {
                            // Nur in die Richtung mitgehen, für die es eine Aktion gibt
                            val min = if (up != null) -state.height else 0f
                            val max = if (down != null) state.height else 0f
                            state.y.snapTo(pos.y.coerceIn(min, max) * 0.6f)
                        }
                    }
                }
            }
        }
    }
}

private enum class Axis { NONE, HORIZONTAL, VERTICAL }

/** Zurück an den Platz, wenn die Geste nicht weit genug ging */
private fun SwipeState.settle() {
    scope.launch { x.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) }
    scope.launch { y.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) }
}

/**
 * Titel wechseln, raus zur Seite, und der neue kommt von der anderen Seite herein.
 * Der Wechsel kommt zuerst: wird die Animation von der nächsten Geste abgebrochen,
 * ist er trotzdem passiert. [dir] < 0 heißt nach links gewischt.
 */
private fun SwipeState.skip(dir: Float, action: () -> Unit) {
    action()
    scope.launch {
        x.animateTo(dir * width * 0.6f, tween(110))
        x.snapTo(-dir * width * 0.35f)
        x.animateTo(0f, spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessMediumLow))
    }
}
