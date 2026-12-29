package tk.glucodata.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import tk.glucodata.R

/**
 * The Glucy lockup: the trace-and-sensor mark in a round badge, followed by the wordmark.
 *
 * It follows the theme the way the launcher's themed icon does: the badge is
 * `primaryContainer` with the launcher's monochrome layer in `onPrimaryContainer`. With
 * dynamic colour the in-app mark therefore matches the home screen. The fixed navy version
 * is for places the app doesn't theme (the store, the README).
 *
 * The proportions are the ones in docs/brand/README.md. The wordmark's cap height is 0.43
 * of the badge diameter, the gap is 0.28, and the cap line is centred on the badge. The
 * wordmark is drawn a step lighter on dark surfaces because light strokes on dark bleed
 * outwards.
 *
 * It reads as one element to screen readers, announced as the app name.
 */
@Composable
fun GlucyLockup(
    badgeSize: Dp,
    modifier: Modifier = Modifier,
    wordmarkColor: Color = MaterialTheme.colorScheme.onSurface,
    fullColorBadge: Boolean = false,
) {
    val name = stringResource(R.string.app_name)
    // Feejig: the wordmark drawables spell the upstream name, so the lockup sets the app name
    // as text instead, its cap height (about 0.7 of the font size) at 0.43 of the badge.
    val fontSize = with(LocalDensity.current) { (badgeSize * 0.43f / 0.7f).toSp() }
    Row(
        modifier = modifier.semantics(mergeDescendants = true) { contentDescription = name },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlucyBadge(size = badgeSize, fullColor = fullColorBadge)
        Spacer(Modifier.width(badgeSize * 0.28f))
        Text(
            text = name,
            color = wordmarkColor,
            style = MaterialTheme.typography.headlineSmall.copy(
                fontSize = fontSize,
                lineHeight = fontSize,
                fontWeight = FontWeight.SemiBold,
            ),
            maxLines = 1,
        )
    }
}

/**
 * The mark alone in its round badge, themed like the launcher's themed icon. The launcher
 * layer is 108 units with the visible part in the central 72, so it is drawn at 1.5 × the
 * badge and the circle crops it as the launcher mask does.
 */
@Composable
fun GlucyBadge(
    size: Dp,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.primaryContainer,
    contentColor: Color = MaterialTheme.colorScheme.onPrimaryContainer,
    fullColor: Boolean = false,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(if (fullColor) Color.Transparent else containerColor),
        contentAlignment = Alignment.Center,
    ) {
        if (fullColor) {
            Image(
                painter = painterResource(R.drawable.ic_launcher_background),
                contentDescription = null,
                modifier = Modifier.matchParentSize(),
            )
        }
        Image(
            painter = painterResource(
                if (fullColor) R.drawable.ic_launcher_foreground else R.drawable.ic_launcher_monochrome
            ),
            contentDescription = null,
            colorFilter = if (fullColor) null else ColorFilter.tint(contentColor),
            modifier = Modifier.requiredSize(size * 1.5f),
        )
    }
}
