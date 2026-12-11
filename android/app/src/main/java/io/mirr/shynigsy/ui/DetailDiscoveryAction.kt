package io.mirr.shynigsy.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun DetailDiscoveryAction(modifier: Modifier = Modifier, enabled: Boolean, onClick: () -> Unit) {
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val pressed by interactions.collectIsPressedAsState()
    Box(modifier.heightIn(min = 48.dp).clickable(
        interactionSource = interactions, indication = null, enabled = enabled,
        role = Role.Button, onClick = onClick,
    ), contentAlignment = Alignment.Center) {
        DetailDiscoveryLabel(focused || pressed, enabled)
    }
}

@Composable
internal fun DetailDiscoveryLabel(active: Boolean = false, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    val fill = if (active) colors.primary else colors.surface
    val ink = if (active) colors.onPrimary else colors.onSurface.copy(alpha = if (enabled) 1f else .38f)
    Text("출연진 · 관련 작품", style = MaterialTheme.typography.labelLarge, color = ink,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.background(fill, CircleShape)
            .border(if (active) 2.dp else 1.dp, if (active) colors.onPrimary else colors.outline, CircleShape)
            .padding(horizontal = 10.dp, vertical = 3.dp))
}
