package com.jimmy0933.myplayer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Shared building blocks for the settings and cloud-account screens. */
internal object SettingsColors {
    val Card = Color(0xFF141E33)
    val Divider = Color(0xFF223050)
    val Warning = Color(0xFFFFD18A)
    val Danger = Color(0xFFFFA4A9)
}

@Composable
internal fun SettingsTopBar(
    title: String,
    onClose: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {}
) {
    Row(
        Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onClose) {
            Icon(Icons.Default.Close, "關閉", tint = Color.White)
        }
        Text(title, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f).padding(start = 4.dp))
        actions()
    }
}

@Composable
internal fun SectionLabel(text: String) {
    Text(text, color = UiColors.Lavender, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.sp,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 8.dp))
}

@Composable
internal fun SettingsCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 14.dp)
            .clip(RoundedCornerShape(18.dp)).background(SettingsColors.Card),
        content = content
    )
}

@Composable
internal fun CardDivider() {
    HorizontalDivider(Modifier.padding(start = 64.dp), color = SettingsColors.Divider)
}

/** A round tinted icon badge used at the start of rows. */
@Composable
internal fun IconBadge(icon: ImageVector, tint: Color = UiColors.Mint) {
    Box(
        Modifier.size(36.dp).clip(CircleShape).background(tint.copy(alpha = .16f)),
        contentAlignment = Alignment.Center
    ) { Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp)) }
}

/** A tappable row: icon, title, optional subtitle, trailing content or a chevron. */
@Composable
internal fun SettingsRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    tint: Color = UiColors.Mint,
    titleColor: Color = Color.White,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null
) {
    Row(
        Modifier.fillMaxWidth()
            .let { if (onClick != null) it.clickable(onClick = onClick) else it }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconBadge(icon, tint)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = titleColor, fontSize = 16.sp)
            if (subtitle != null) {
                Text(subtitle, color = UiColors.Subtle, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
        when {
            trailing != null -> trailing()
            onClick != null -> Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null,
                tint = UiColors.Subtle)
        }
    }
}

/** A small rounded status label. */
@Composable
internal fun StatusPill(text: String, color: Color) {
    Text(
        text, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(color.copy(alpha = .15f))
            .padding(horizontal = 10.dp, vertical = 3.dp)
    )
}

/** A labelled slider with its value shown on the right. */
@Composable
internal fun SliderRow(
    icon: ImageVector,
    title: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(icon)
            Spacer(Modifier.width(14.dp))
            Text(title, color = Color.White, fontSize = 16.sp, modifier = Modifier.weight(1f))
            Text(valueText, color = UiColors.Mint, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        }
        Slider(
            value = value, onValueChange = onChange, valueRange = range,
            modifier = Modifier.padding(start = 50.dp),
            colors = SliderDefaults.colors(
                thumbColor = UiColors.Mint, activeTrackColor = UiColors.Mint,
                inactiveTrackColor = SettingsColors.Divider
            )
        )
    }
}
