package local.s20.smsdispatch

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource as str
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

// All custom symbols share the same 24 dp grid and rounded stroke.
internal object Symbols {
    private fun icon(name: String, draw: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            path(fill = null, stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = draw)
        }.build()

    val inbox = icon("Inbox") {
        moveTo(12f, 3f); verticalLineTo(13f)
        moveTo(8f, 9f); lineTo(12f, 13f); lineTo(16f, 9f)
        moveTo(5f, 10f); lineTo(3f, 15f); verticalLineTo(19f)
        quadTo(3f, 21f, 5f, 21f); horizontalLineTo(19f); quadTo(21f, 21f, 21f, 19f)
        verticalLineTo(15f); lineTo(19f, 10f)
        moveTo(3f, 15f); horizontalLineTo(8f); lineTo(10f, 17f); horizontalLineTo(14f)
        lineTo(16f, 15f); horizontalLineTo(21f)
    }
    val send = icon("Send") {
        moveTo(21f, 3f); lineTo(15f, 21f); lineTo(11f, 13f); lineTo(3f, 9f); close()
        moveTo(11f, 13f); lineTo(20f, 4f)
    }
    val pulse = icon("Activity") {
        moveTo(2f, 12f); horizontalLineTo(7f); lineTo(10f, 4f)
        lineTo(14f, 20f); lineTo(17f, 12f); horizontalLineTo(22f)
    }
    val bot = icon("Bot") {
        moveTo(12f, 7f); verticalLineTo(3f); horizontalLineTo(9f)
        moveTo(7f, 7f); horizontalLineTo(17f); quadTo(20f, 7f, 20f, 10f); verticalLineTo(17f)
        quadTo(20f, 20f, 17f, 20f); horizontalLineTo(7f); quadTo(4f, 20f, 4f, 17f)
        verticalLineTo(10f); quadTo(4f, 7f, 7f, 7f); close()
        moveTo(9f, 12f); verticalLineTo(15f); moveTo(15f, 12f); verticalLineTo(15f)
        moveTo(2f, 12f); verticalLineTo(15f); moveTo(22f, 12f); verticalLineTo(15f)
    }
    val sim = icon("SIM") {
        moveTo(10f, 3f); horizontalLineTo(17f); quadTo(19f, 3f, 19f, 5f); verticalLineTo(19f)
        quadTo(19f, 21f, 17f, 21f); horizontalLineTo(7f); quadTo(5f, 21f, 5f, 19f)
        verticalLineTo(8f); close()
        moveTo(9f, 11f); horizontalLineTo(15f); verticalLineTo(17f); horizontalLineTo(9f); close()
        moveTo(12f, 14f); verticalLineTo(17f)
    }
    val book = icon("Guide") {
        moveTo(12f, 6f); quadTo(8f, 3f, 2.5f, 5f); verticalLineTo(19f)
        quadTo(8f, 17f, 12f, 20f); quadTo(16f, 17f, 21.5f, 19f)
        verticalLineTo(5f); quadTo(16f, 3f, 12f, 6f); verticalLineTo(20f)
    }
}

private val day = lightColorScheme(
    primary = Color(0xFF006958), onPrimary = Color.White,
    primaryContainer = Color(0xFFDAF3EA), onPrimaryContainer = Color(0xFF005744),
    secondary = Color(0xFF49665C), secondaryContainer = Color(0xFFDFF1EB),
    onSecondaryContainer = Color(0xFF075E4B), tertiary = Color(0xFF435DA4),
    tertiaryContainer = Color(0xFFE7ECFE), onTertiaryContainer = Color(0xFF314D91),
    background = Color(0xFFF4F6F7), surface = Color(0xFFF4F6F7), surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF0F3F4), surfaceContainer = Color(0xFFE6EBED),
    surfaceContainerHigh = Color.White, surfaceContainerHighest = Color(0xFFE5EBEA),
    surfaceVariant = Color(0xFFE4EBE9), onSurfaceVariant = Color(0xFF586664),
    onSurface = Color(0xFF192522), onBackground = Color(0xFF192522),
    outline = Color(0xFF738480), outlineVariant = Color(0xFFE3E9E7),
)
private val night = darkColorScheme(
    primary = Color(0xFF8DE2C9), onPrimary = Color(0xFF00382E),
    primaryContainer = Color(0xFF133F37), onPrimaryContainer = Color(0xFF9EECD4),
    secondary = Color(0xFFAECEC5), secondaryContainer = Color(0xFF20443D),
    onSecondaryContainer = Color(0xFFB3F1DD), tertiary = Color(0xFFB1C6FF),
    tertiaryContainer = Color(0xFF293858), onTertiaryContainer = Color(0xFFC6D5FF),
    background = Color(0xFF101514), surface = Color(0xFF101514), surfaceContainerLowest = Color(0xFF1B2221),
    surfaceContainerLow = Color(0xFF242E2C), surfaceContainer = Color(0xFF303A37),
    surfaceContainerHigh = Color(0xFF212B29), surfaceContainerHighest = Color(0xFF344440),
    surfaceVariant = Color(0xFF293936), onSurfaceVariant = Color(0xFFB1BFBB),
    onSurface = Color(0xFFE5F1EC), onBackground = Color(0xFFE5F1EC),
    outline = Color(0xFF9EAEAB), outlineVariant = Color(0xFF333F3D),
)

private fun type(size: Int, height: Int, weight: FontWeight = FontWeight.Normal) =
    TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = weight, fontSize = size.sp,
        lineHeight = height.sp, letterSpacing = 0.sp)

private val typography = Typography(
    headlineMedium = type(26, 34, FontWeight.SemiBold), headlineSmall = type(23, 31, FontWeight.SemiBold),
    titleLarge = type(22, 30, FontWeight.SemiBold), titleMedium = type(16, 23, FontWeight.Medium),
    titleSmall = type(14, 20, FontWeight.Medium), bodyLarge = type(16, 24),
    bodyMedium = type(14, 21), bodySmall = type(13, 19),
    labelLarge = type(14, 20, FontWeight.Medium), labelMedium = type(13, 18, FontWeight.Medium),
    labelSmall = type(12, 17, FontWeight.Medium),
)
private val shapes = Shapes(RoundedCornerShape(10.dp), RoundedCornerShape(12.dp),
    RoundedCornerShape(16.dp), RoundedCornerShape(22.dp), RoundedCornerShape(28.dp))

@Composable
internal fun GatewayTheme(theme: ThemeChoice, content: @Composable () -> Unit) {
    val dark = when (theme) {
        ThemeChoice.SYSTEM -> isSystemInDarkTheme()
        ThemeChoice.DARK -> true
        ThemeChoice.LIGHT -> false
    }
    val view = LocalView.current
    val activity = view.context as? MainActivity
    if (activity != null) SideEffect {
        WindowCompat.getInsetsController(activity.window, view).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
    val target = if (dark) night else day
    @Composable fun blend(c: Color) = animateColorAsState(c, tween(240), label = "palette").value
    val colors = target.copy(background = blend(target.background), surface = blend(target.surface),
        surfaceContainerLowest = blend(target.surfaceContainerLowest), surfaceContainerLow = blend(target.surfaceContainerLow),
        primary = blend(target.primary), primaryContainer = blend(target.primaryContainer),
        onBackground = blend(target.onBackground), onSurface = blend(target.onSurface),
        onSurfaceVariant = blend(target.onSurfaceVariant), outlineVariant = blend(target.outlineVariant))
    MaterialTheme(colorScheme = colors, typography = typography, shapes = shapes, content = content)
}

@Composable
internal fun Panel(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        if (title != null) Text(title, style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 12.dp).semantics { heading() })
        Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLowest) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp), content = content)
        }
    }
}

@Composable
internal fun Caption(text: String, modifier: Modifier = Modifier, error: Boolean = false) {
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun Symbol(icon: ImageVector, accent: Boolean = false, warning: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val background = when {
        warning -> colors.errorContainer
        accent -> colors.tertiaryContainer
        else -> colors.primaryContainer
    }
    Surface(shape = RoundedCornerShape(14.dp), color = background, modifier = Modifier.size(42.dp)) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(23.dp), tint = when {
                warning -> colors.onErrorContainer
                accent -> colors.tertiary
                else -> colors.primary
            })
        }
    }
}

@Composable
internal fun Tile(
    icon: ImageVector, title: String, description: String = "", accent: Boolean = false,
    click: (() -> Unit)? = null, warning: Boolean = false, trailing: (@Composable () -> Unit)? = null,
) {
    val row: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(13.dp), verticalAlignment = Alignment.CenterVertically) {
            Symbol(icon, accent, warning)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                if (description.isNotEmpty()) Caption(description)
            }
            if (trailing != null) trailing()
            else if (click != null) Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null,
                Modifier.size(20.dp), tint = MaterialTheme.colorScheme.outline)
        }
    }
    if (click == null) row()
    else Surface(onClick = click, color = Color.Transparent, contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.small, content = row)
}

@Composable
internal fun Confirm(title: String, message: String, dismiss: () -> Unit, accept: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(title) },
        text = { Text(message, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { Button(onClick = { dismiss(); accept() }) { Text(str(R.string.confirm)) } },
        dismissButton = { TextButton(onClick = dismiss) { Text(str(android.R.string.cancel)) } })
}
