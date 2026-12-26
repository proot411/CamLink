package com.camlink.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.camlink.app.ui.theme.Accent
import com.camlink.app.ui.theme.Border
import com.camlink.app.ui.theme.Danger
import com.camlink.app.ui.theme.OnAccent
import com.camlink.app.ui.theme.Rec
import com.camlink.app.ui.theme.SurfaceAlt
import com.camlink.app.ui.theme.TextPrimary

/**
 * Visual role of a [CamButton]. Exactly one [Primary] action is allowed
 * per control group; [Recording] exists only for the live REC state.
 */
enum class CamButtonStyle { Primary, Neutral, Danger, Recording }

/**
 * The single button shape CamLink uses: flat fill, 8dp radius, 42dp
 * tall, 13sp medium label. Destructive actions keep the neutral fill
 * and only turn the label [Danger] red.
 *
 * @param text visible label.
 * @param style visual role, see [CamButtonStyle].
 * @param enabled false renders at 40% alpha and drops all input.
 * @param contentDescription announced by screen readers instead of
 *   [text]; defaults to [text] so icon+label buttons stay readable.
 * @param leading optional glyph drawn before the label, e.g. the REC dot.
 */
@Composable
fun CamButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: CamButtonStyle = CamButtonStyle.Neutral,
    enabled: Boolean = true,
    contentDescription: String? = null,
    leading: (@Composable RowScope.() -> Unit)? = null,
) {
    val containerColor = when (style) {
        CamButtonStyle.Primary -> Accent
        CamButtonStyle.Recording -> Rec
        CamButtonStyle.Neutral, CamButtonStyle.Danger -> SurfaceAlt
    }
    val contentColor = when (style) {
        CamButtonStyle.Primary -> OnAccent
        CamButtonStyle.Recording -> Color.White
        CamButtonStyle.Neutral -> TextPrimary
        CamButtonStyle.Danger -> Danger
    }
    val description = contentDescription ?: text

    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .height(42.dp)
            .alpha(if (enabled) 1f else 0.4f)
            .semantics { this.contentDescription = description },
        shape = RoundedCornerShape(8.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = containerColor,
            disabledContentColor = contentColor,
        ),
        elevation = ButtonDefaults.buttonElevation(
            defaultElevation = 0.dp,
            pressedElevation = 0.dp,
            focusedElevation = 0.dp,
            hoveredElevation = 0.dp,
            disabledElevation = 0.dp,
        ),
        border = when (style) {
            CamButtonStyle.Primary, CamButtonStyle.Recording -> null
            CamButtonStyle.Neutral, CamButtonStyle.Danger -> BorderStroke(1.dp, Border)
        },
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(6.dp))
        }
        Text(text = text, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}
