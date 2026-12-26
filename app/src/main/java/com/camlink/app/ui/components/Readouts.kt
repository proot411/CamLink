package com.camlink.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.camlink.app.ui.theme.Border
import com.camlink.app.ui.theme.MonoStyle
import com.camlink.app.ui.theme.Surface as SurfaceColor
import com.camlink.app.ui.theme.TextMuted

/**
 * Group heading in the panel voice: 11sp uppercase, 0.05em tracking,
 * muted. Optionally carries a trailing readout (device count, value).
 */
@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = title,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.55.sp,
            color = TextMuted,
            maxLines = 1,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke(this)
    }
}

/**
 * Compact mono badge for pipeline states: LIVE, REC, PREVIEW, STARTING.
 *
 * @param container solid badge fill — no blur, no gradient.
 * @param border optional hairline, used by the neutral badges.
 */
@Composable
fun StatusBadge(
    text: String,
    container: Color,
    content: Color,
    modifier: Modifier = Modifier,
    border: BorderStroke? = null,
) {
    Surface(
        color = container,
        shape = RoundedCornerShape(4.dp),
        border = border,
        modifier = modifier,
    ) {
        Text(
            text = text,
            style = MonoStyle.copy(fontSize = 11.sp),
            color = content,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

/** 1px rule used instead of a divider. */
@Composable
fun Hairline(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(1.dp).background(Border))
}
