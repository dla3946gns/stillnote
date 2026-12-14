package com.stillnotes.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/** Touch preview is local UI state; navigation is committed only on release. */
@Composable
internal fun NotesBottomBar(
    destination: NotesDestination,
    onNavigate: (NotesDestination) -> Unit,
    modifier: Modifier = Modifier
) {
    val pages = NotesDestination.entries
    val colors = MaterialTheme.colorScheme
    val layoutDirection = LocalLayoutDirection.current
    val navigate by rememberUpdatedState(onNavigate)
    var preview by remember { mutableStateOf<NotesDestination?>(null) }
    val highlighted = preview ?: destination

    Surface(
        modifier = modifier.widthIn(max = 420.dp).fillMaxWidth().testTag("notes-bottom-bar"),
        shape = CircleShape,
        color = colors.surface.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.55f)),
        shadowElevation = 6.dp
    ) {
        // A translucent tonal surface works on every supported Android version.
        // This is intentionally not a blur of the icons or a backdrop capture.
        Box(
            Modifier.background(Brush.verticalGradient(listOf(
                colors.surface.copy(alpha = 0.35f),
                colors.surfaceVariant.copy(alpha = 0.45f),
                colors.surface.copy(alpha = 0.2f)
            ))).padding(4.dp)
        ) {
            Row(
                Modifier.fillMaxWidth().selectableGroup()
                    .pointerInput(layoutDirection) {
                        awaitEachGesture {
                            val down = awaitFirstDown(pass = PointerEventPass.Initial)
                            // Mouse/keyboard/accessibility activation uses selectable below.
                            if (down.type == PointerType.Mouse) return@awaitEachGesture
                            val first = bottomBarIndex(down.position, size, pages.size, layoutDirection)
                                ?: return@awaitEachGesture
                            down.consume()
                            preview = pages[first]
                            try {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                    // Never turn a multi-finger gesture or a stolen event into navigation.
                                    if (change == null || change.isConsumed ||
                                        event.changes.any { it.id != down.id && it.pressed }) break
                                    val index = bottomBarIndex(change.position, size, pages.size, layoutDirection)
                                    preview = index?.let { pages[it] }
                                    change.consume()
                                    if (!change.pressed) {
                                        preview?.let { navigate(it) }
                                        break
                                    }
                                }
                            } finally {
                                // Also runs when the IME hides the bar or the gesture is cancelled.
                                preview = null
                            }
                        }
                    },
                verticalAlignment = Alignment.CenterVertically
            ) {
                pages.forEach { page ->
                    val active = destination == page
                    val interactions = remember { MutableInteractionSource() }
                    val pressed by interactions.collectIsPressedAsState()
                    val hovered by interactions.collectIsHoveredAsState()
                    val focused by interactions.collectIsFocusedAsState()
                    val engaged = preview == page || pressed || hovered || focused
                    val emphasized = highlighted == page || engaged
                    val scale by animateFloatAsState(
                        targetValue = if (engaged) 1.10f else if (active) 1.03f else 1f,
                        animationSpec = spring(dampingRatio = 0.8f, stiffness = 650f),
                        label = "bottom bar icon scale"
                    )
                    val background by animateColorAsState(
                        targetValue = when {
                            emphasized -> colors.onSurface.copy(alpha = if (engaged) 0.13f else 0.09f)
                            else -> Color.Transparent
                        },
                        animationSpec = tween(140), label = "bottom bar selection"
                    )
                    val tint by animateColorAsState(
                        targetValue = if (active || engaged) colors.primary else colors.onSurfaceVariant,
                        animationSpec = tween(140), label = "bottom bar tint"
                    )
                    Column(
                        modifier = Modifier.weight(1f).clip(CircleShape)
                            .background(background)
                            .selectable(
                                selected = active,
                                role = Role.Tab,
                                interactionSource = interactions,
                                indication = null,
                                onClick = { navigate(page) }
                            )
                            .heightIn(min = 60.dp)
                            .padding(horizontal = 4.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically)
                    ) {
                        Icon(
                            painterResource(page.icon), contentDescription = null, tint = tint,
                            modifier = Modifier.size(24.dp).graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                            }
                        )
                        Text(
                            page.label, color = tint, style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (active || engaged) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/** Out-of-bounds releases cancel; visual order follows the Row in RTL layouts. */
private fun bottomBarIndex(
    position: Offset,
    size: IntSize,
    count: Int,
    layoutDirection: LayoutDirection
): Int? {
    if (size.width <= 0 || size.height <= 0 || count <= 0 ||
        position.x < 0 || position.x >= size.width ||
        position.y < 0 || position.y >= size.height) return null
    val visualIndex = (position.x / size.width * count).toInt().coerceIn(0, count - 1)
    return if (layoutDirection == LayoutDirection.Rtl) count - 1 - visualIndex else visualIndex
}
