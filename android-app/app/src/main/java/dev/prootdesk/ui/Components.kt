package dev.prootdesk.ui

import androidx.compose.ui.res.stringResource
import dev.prootdesk.R

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

enum class Tone { Neutral, Accent, Ok, Warn, Danger }

@Composable
@ReadOnlyComposable
fun Tone.color(): Color = when (this) {
    Tone.Neutral -> Ds.colors.idle
    Tone.Accent -> Ds.colors.accent
    Tone.Ok -> Ds.colors.ok
    Tone.Warn -> Ds.colors.warn
    Tone.Danger -> Ds.colors.danger
}

// ---------------------------------------------------------------------------------------------
// Surfaces
// ---------------------------------------------------------------------------------------------

/** The basic slab: flat surface, hairline border, no shadow. A tone only tints the border. */
@Composable
fun Panel(
    modifier: Modifier = Modifier,
    tone: Tone? = null,
    padding: PaddingValues = PaddingValues(Ds.cardPadding),
    spacing: Dp = 0.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = Ds.colors
    Column(
        modifier.fillMaxWidth().clip(Ds.cardShape).background(colors.surface)
            .border(1.dp, if (tone == null) colors.border else colors.edge(tone.color()), Ds.cardShape).padding(padding),
        verticalArrangement = Arrangement.spacedBy(spacing), content = content,
    )
}

@Composable
fun Hairline(modifier: Modifier = Modifier) = HorizontalDivider(modifier, thickness = 1.dp, color = Ds.colors.border)

@Composable
fun ProgressLine(active: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(2.dp)) {
        if (active) LinearProgressIndicator(Modifier.fillMaxSize(), color = Ds.colors.accent, trackColor = Color.Transparent)
    }
}

// ---------------------------------------------------------------------------------------------
// Status
// ---------------------------------------------------------------------------------------------

/** An indicator light. Lit = filled with a halo, unlit = hollow ring, pulsing = in transition. */
@Composable
fun StatusLed(color: Color, modifier: Modifier = Modifier, lit: Boolean = true, pulsing: Boolean = false, size: Dp = 10.dp) {
    val level = if (pulsing) {
        val transition = rememberInfiniteTransition(label = "led")
        val value by transition.animateFloat(1f, 0.3f, infiniteRepeatable(tween(650), RepeatMode.Reverse), label = "led-level")
        value
    } else 1f
    Canvas(modifier.size(size)) {
        val radius = this.size.minDimension / 2
        if (lit) {
            drawCircle(color.copy(alpha = 0.24f * level), radius)
            drawCircle(color.copy(alpha = level), radius * 0.56f)
        } else drawCircle(color, radius * 0.56f, style = Stroke(1.5.dp.toPx()))
    }
}

@Composable
fun Tag(
    text: String,
    modifier: Modifier = Modifier,
    tone: Tone = Tone.Neutral,
    icon: ImageVector? = null,
    mono: Boolean = false,
) {
    val colors = Ds.colors
    val ink = if (tone == Tone.Neutral) colors.textSecondary else tone.color()
    Row(
        modifier.clip(Ds.chipShape).background(if (tone == Tone.Neutral) colors.sunken else colors.soft(tone.color()))
            .padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(12.dp), tint = ink)
        Text(text, color = ink, style = if (mono) Ds.monoLabel else MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A declared port, drawn as a labelled jack: number in ink, protocol dimmed. */
@Composable
fun PortJack(port: String, modifier: Modifier = Modifier) {
    val colors = Ds.colors
    val number = port.substringBefore('/')
    val protocol = port.substringAfter('/', "")
    Row(
        modifier.clip(Ds.chipShape).border(1.dp, colors.borderStrong, Ds.chipShape).padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(buildAnnotatedString {
            append(number)
            if (protocol.isNotEmpty()) withStyle(SpanStyle(color = colors.textMuted)) { append("/$protocol") }
        }, color = colors.text, style = Ds.monoLabel, maxLines = 1)
    }
}

enum class PowerState { Off, On, Busy }

/** The one primary control of a container: a round power key that also shows whether it is on. */
@Composable
fun PowerKey(state: PowerState, description: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val colors = Ds.colors
    val active = enabled && state != PowerState.Busy
    Box(
        modifier.size(48.dp).clip(CircleShape).clickable(enabled = active, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        val ring = when {
            state == PowerState.On -> colors.ok
            state == PowerState.Busy -> colors.warn
            enabled -> colors.borderStrong
            else -> colors.border
        }
        Box(
            Modifier.size(40.dp).clip(CircleShape)
                .background(if (state == PowerState.On) colors.soft(colors.ok) else colors.sunken).border(1.5.dp, ring, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (state == PowerState.Busy) CircularProgressIndicator(Modifier.size(18.dp), color = colors.warn, strokeWidth = 2.dp, trackColor = Color.Transparent)
            else Icon(DsIcons.Power, null, Modifier.size(18.dp), tint = when {
                state == PowerState.On -> colors.ok
                enabled -> colors.text
                else -> colors.textMuted.copy(alpha = 0.5f)
            })
        }
    }
}

/** Equal bars for a staged background job; the current bar pulses, finished bars stay filled. */
@Composable
fun StepTrack(total: Int, current: Int, modifier: Modifier = Modifier, tone: Tone = Tone.Accent, running: Boolean = true) {
    val colors = Ds.colors
    val ink = tone.color()
    val level = if (running) {
        val transition = rememberInfiniteTransition(label = "step")
        val value by transition.animateFloat(1f, 0.35f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "step-level")
        value
    } else 1f
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        repeat(total) { index ->
            val fill = when {
                index < current -> ink
                index == current -> ink.copy(alpha = level)
                else -> colors.border
            }
            Box(Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(2.dp)).background(fill))
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Buttons
// ---------------------------------------------------------------------------------------------

enum class ButtonKind { Primary, Tonal, Outline, Ghost, Danger, DangerGhost }

@Composable
fun DsButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ButtonKind = ButtonKind.Primary,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    busy: Boolean = false,
    compact: Boolean = false,
) {
    val colors = Ds.colors
    val container = when (kind) {
        ButtonKind.Primary -> colors.accentSolid
        ButtonKind.Tonal -> colors.soft(colors.accent)
        ButtonKind.Danger -> colors.soft(colors.danger)
        else -> Color.Transparent
    }
    val ink = when (kind) {
        ButtonKind.Primary -> colors.onAccentSolid
        ButtonKind.Tonal, ButtonKind.Ghost -> colors.accent
        ButtonKind.Outline -> colors.text
        ButtonKind.Danger, ButtonKind.DangerGhost -> colors.danger
    }
    val filled = kind == ButtonKind.Primary || kind == ButtonKind.Tonal || kind == ButtonKind.Danger
    val border = when (kind) {
        ButtonKind.Outline -> BorderStroke(1.dp, if (enabled) colors.borderStrong else colors.border)
        ButtonKind.Danger -> BorderStroke(1.dp, if (enabled) colors.edge(colors.danger) else colors.border)
        else -> null
    }
    Button(
        onClick = onClick, modifier = modifier.heightIn(min = if (compact) 36.dp else 44.dp), enabled = enabled && !busy,
        shape = Ds.controlShape, border = border, elevation = null,
        colors = ButtonDefaults.buttonColors(
            containerColor = container, contentColor = ink,
            disabledContainerColor = if (filled) colors.sunken else Color.Transparent,
            disabledContentColor = colors.textMuted.copy(alpha = 0.7f),
        ),
        contentPadding = PaddingValues(horizontal = if (compact) 10.dp else 16.dp, vertical = 0.dp),
    ) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(16.dp), color = LocalContentColor.current, strokeWidth = 2.dp, trackColor = Color.Transparent)
            Spacer(Modifier.width(8.dp))
        } else if (icon != null) {
            Icon(icon, null, Modifier.size(if (compact) 16.dp else 18.dp))
            Spacer(Modifier.width(if (compact) 6.dp else 8.dp))
        }
        Text(text, style = if (compact) MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp) else MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun DsIconButton(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = Ds.colors.textSecondary,
    container: Color = Color.Transparent,
) {
    IconButton(
        onClick = onClick, modifier = modifier, enabled = enabled,
        colors = IconButtonDefaults.iconButtonColors(containerColor = container, contentColor = tint,
            disabledContainerColor = Color.Transparent, disabledContentColor = Ds.colors.textMuted.copy(alpha = 0.45f)),
    ) { Icon(icon, description, Modifier.size(20.dp)) }
}

/** Icon over label, used in a row of equally weighted secondary actions. */
@Composable
fun QuickAction(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val colors = Ds.colors
    val ink = if (enabled) colors.text else colors.textMuted.copy(alpha = 0.5f)
    Row(
        modifier.heightIn(min = 38.dp).clip(Ds.controlShape).clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
    ) {
        Icon(icon, null, Modifier.size(16.dp), tint = if (enabled) colors.textSecondary else ink)
        Text(label, color = ink, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A two-to-four way switch. The selected segment is a raised key inside a sunken track. */
@Composable
fun <T> Segmented(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, compact: Boolean = false) {
    val colors = Ds.colors
    Row(
        modifier.fillMaxWidth().height(if (compact) 40.dp else 48.dp).clip(Ds.controlShape).background(colors.sunken).border(1.dp, colors.border, Ds.controlShape)
            .padding(if (compact) 2.dp else 3.dp).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        options.forEach { (key, label) ->
            val active = key == selected
            Box(
                Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(7.dp))
                    .background(if (active) colors.raised else Color.Transparent)
                    .then(if (active) Modifier.border(1.dp, colors.borderStrong, RoundedCornerShape(7.dp)) else Modifier)
                    .selectable(selected = active, enabled = enabled, role = Role.Tab, onClick = { onSelect(key) }),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, color = if (active) colors.text else colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = if (compact) MaterialTheme.typography.labelMedium.copy(fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium)
                        else MaterialTheme.typography.labelLarge.copy(fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium))
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Text blocks
// ---------------------------------------------------------------------------------------------

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier, trailing: (@Composable () -> Unit)? = null) {
    Row(modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f).semantics { heading() }, color = Ds.colors.textSecondary, style = MaterialTheme.typography.titleSmall)
        trailing?.invoke()
    }
}

/** Secondary explanation under a control. */
@Composable
fun Hint(text: String, modifier: Modifier = Modifier, tone: Tone? = null) {
    Text(text, modifier, color = tone?.color() ?: Ds.colors.textSecondary, style = MaterialTheme.typography.bodySmall)
}

/** A boxed notice. Neutral explains, Warn and Danger state a consequence the user must know. */
@Composable
fun Callout(
    text: String,
    modifier: Modifier = Modifier,
    tone: Tone = Tone.Neutral,
    title: String? = null,
    icon: ImageVector? = when (tone) {
        Tone.Warn -> DsIcons.TriangleAlert
        Tone.Danger -> DsIcons.CircleAlert
        Tone.Ok -> DsIcons.CircleCheck
        else -> DsIcons.Info
    },
    onDismiss: (() -> Unit)? = null,
    dismissDescription: String = stringResource(R.string.common_dismiss),
) {
    val colors = Ds.colors
    val neutral = tone == Tone.Neutral
    val ink = if (neutral) colors.textSecondary else tone.color()
    Row(
        modifier.fillMaxWidth().clip(Ds.controlShape).background(if (neutral) colors.sunken else colors.soft(ink))
            .border(1.dp, if (neutral) colors.border else colors.edge(ink), Ds.controlShape)
            .padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = if (onDismiss == null) 12.dp else 2.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (icon != null) Icon(icon, null, Modifier.padding(top = 1.dp).size(16.dp), tint = ink)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (title != null) Text(title, color = colors.text, style = MaterialTheme.typography.titleSmall)
            Text(text, color = if (neutral) colors.textSecondary else colors.text, style = MaterialTheme.typography.bodySmall)
        }
        if (onDismiss != null) DsIconButton(DsIcons.X, dismissDescription, onDismiss, Modifier.size(36.dp), tint = colors.textSecondary)
    }
}

@Composable
fun EmptyState(icon: ImageVector, title: String, body: String, modifier: Modifier = Modifier, actions: @Composable RowScope.() -> Unit = {}) {
    val colors = Ds.colors
    Column(modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(56.dp).clip(RoundedCornerShape(16.dp)).background(colors.surface).border(1.dp, colors.border, RoundedCornerShape(16.dp)),
            contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(26.dp), tint = colors.textSecondary) }
        Spacer(Modifier.height(16.dp))
        Text(title, color = colors.text, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(body, color = colors.textSecondary, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), content = actions)
    }
}

/** Label above, value below; the value is mono when it is an identifier. */
@Composable
fun LabeledValue(label: String, value: String, modifier: Modifier = Modifier, mono: Boolean = true, maxLines: Int = 2) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, color = Ds.colors.textMuted, style = MaterialTheme.typography.labelSmall)
        Text(value, color = Ds.colors.text, style = if (mono) Ds.mono else MaterialTheme.typography.bodyMedium, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    }
}

// ---------------------------------------------------------------------------------------------
// Inputs
// ---------------------------------------------------------------------------------------------

/** A text field with a fixed label above it, so the label never moves or truncates into the border. */
@Composable
fun DsField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    helper: String? = null,
    error: String? = null,
    mono: Boolean = false,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else 8,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = Ds.colors
    val style = if (mono) Ds.mono.copy(fontSize = 13.5.sp, lineHeight = 20.sp) else MaterialTheme.typography.bodyLarge
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = colors.textSecondary, style = MaterialTheme.typography.labelMedium)
        OutlinedTextField(
            value = value, onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
            enabled = enabled, readOnly = readOnly, textStyle = style.copy(color = colors.text),
            placeholder = placeholder?.let { text -> { Text(text, color = colors.textMuted, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
            trailingIcon = trailing, isError = error != null, singleLine = singleLine,
            minLines = minLines, maxLines = maxLines, shape = Ds.controlShape,
            keyboardOptions = keyboardOptions, keyboardActions = keyboardActions, visualTransformation = visualTransformation,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = colors.sunken, unfocusedContainerColor = colors.sunken,
                disabledContainerColor = colors.sunken, errorContainerColor = colors.sunken,
                focusedBorderColor = colors.accent, unfocusedBorderColor = colors.border,
                disabledBorderColor = colors.border, errorBorderColor = colors.danger,
                cursorColor = colors.accent, disabledTextColor = colors.textMuted,
            ),
        )
        if (error != null) Hint(error, tone = Tone.Danger) else if (helper != null) Hint(helper)
    }
}

@Composable
fun SwitchRow(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier, summary: String? = null, enabled: Boolean = true) {
    val colors = Ds.colors
    Row(
        modifier.fillMaxWidth().clip(Ds.controlShape).toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .heightIn(min = 48.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = if (enabled) colors.text else colors.textMuted, style = MaterialTheme.typography.bodyLarge)
            if (summary != null) Text(summary, color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled, colors = SwitchDefaults.colors(
            checkedThumbColor = colors.onAccentSolid, checkedTrackColor = colors.accentSolid, checkedBorderColor = colors.accentSolid,
            uncheckedThumbColor = colors.textSecondary, uncheckedTrackColor = colors.sunken, uncheckedBorderColor = colors.borderStrong))
    }
}

@Composable
fun CheckRow(text: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Row(
        modifier.fillMaxWidth().clip(Ds.controlShape).toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onCheckedChange)
            .heightIn(min = 48.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(text, Modifier.weight(1f), color = if (enabled) Ds.colors.text else Ds.colors.textMuted, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun RadioRow(text: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, mono: Boolean = false, summary: String? = null) {
    Row(
        modifier.fillMaxWidth().clip(Ds.controlShape).selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 48.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text, color = if (enabled) Ds.colors.text else Ds.colors.textMuted, style = if (mono) Ds.mono.copy(fontSize = 14.sp) else MaterialTheme.typography.bodyMedium)
            if (summary != null) Text(summary, color = Ds.colors.textSecondary, style = MaterialTheme.typography.bodySmall)
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Navigation chrome
// ---------------------------------------------------------------------------------------------

@Composable
fun DsTopBar(
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    backIcon: ImageVector = DsIcons.ArrowLeft,
    backDescription: String = stringResource(R.string.settings_back),
    actions: @Composable RowScope.() -> Unit = {},
    title: @Composable () -> Unit,
) {
    Row(
        modifier.fillMaxWidth().statusBarsPadding().height(56.dp).padding(start = if (onBack == null) Ds.gutter else 4.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) DsIconButton(backIcon, backDescription, onBack, tint = Ds.colors.text)
        Box(Modifier.weight(1f).padding(end = 8.dp), contentAlignment = Alignment.CenterStart) { title() }
        actions()
    }
}

@Composable
fun PageTitle(title: String, subtitle: String? = null, monoSubtitle: Boolean = true) {
    Column {
        Text(title, Modifier.semantics { heading() }, color = Ds.colors.text, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (subtitle != null) Text(subtitle, color = Ds.colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = if (monoSubtitle) Ds.monoSmall else MaterialTheme.typography.labelSmall)
    }
}

data class NavItem(val icon: ImageVector, val label: String)

@Composable
fun DsBottomNav(items: List<NavItem>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val colors = Ds.colors
    Column(modifier.fillMaxWidth().background(colors.surface)) {
        Hairline()
        Row(Modifier.fillMaxWidth().navigationBarsPadding().height(60.dp).selectableGroup()) {
            items.forEachIndexed { index, item ->
                val active = index == selected
                Column(
                    Modifier.weight(1f).fillMaxHeight().selectable(selected = active, role = Role.Tab, onClick = { onSelect(index) }),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                ) {
                    Box(Modifier.size(width = 52.dp, height = 28.dp).clip(RoundedCornerShape(9.dp))
                        .background(if (active) colors.soft(colors.accent) else Color.Transparent), contentAlignment = Alignment.Center) {
                        Icon(item.icon, null, Modifier.size(20.dp), tint = if (active) colors.accent else colors.textSecondary)
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(item.label, color = if (active) colors.text else colors.textSecondary,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium))
                }
            }
        }
    }
}

/** A page that covers the whole window: its own top bar, optional progress line and bottom bar. */
@Composable
fun FullScreenPage(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    backIcon: ImageVector = DsIcons.ArrowLeft,
    backDescription: String = stringResource(R.string.settings_back),
    background: Color = Ds.colors.bg,
    progress: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
    bottomBar: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = Ds.colors
    Surface(modifier.fillMaxSize(), color = background, contentColor = colors.text) {
        Column(Modifier.fillMaxSize().imePadding()) {
            DsTopBar(onBack = onBack, backIcon = backIcon, backDescription = backDescription, actions = actions) { PageTitle(title, subtitle) }
            Hairline()
            ProgressLine(progress)
            Column(Modifier.weight(1f).fillMaxWidth(), content = content)
            if (bottomBar != null) {
                Hairline()
                Column(Modifier.fillMaxWidth().background(colors.surface).navigationBarsPadding().padding(horizontal = Ds.gutter, vertical = 10.dp), content = bottomBar)
            } else Spacer(Modifier.navigationBarsPadding())
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Lists and menus
// ---------------------------------------------------------------------------------------------

@Composable
fun IconTile(icon: ImageVector, modifier: Modifier = Modifier, tone: Tone = Tone.Neutral, size: Dp = 36.dp) {
    val colors = Ds.colors
    val neutral = tone == Tone.Neutral
    Box(modifier.size(size).clip(RoundedCornerShape(10.dp)).background(if (neutral) colors.sunken else colors.soft(tone.color())),
        contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(size * 0.5f), tint = if (neutral) colors.textSecondary else tone.color())
    }
}

/** A navigational row: what it is, its current state in one line, and a chevron. */
@Composable
fun SettingRow(icon: ImageVector, title: String, onClick: () -> Unit, modifier: Modifier = Modifier, summary: String? = null, tone: Tone = Tone.Neutral) {
    val colors = Ds.colors
    Row(
        modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 64.dp).padding(horizontal = Ds.cardPadding, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        IconTile(icon, tone = tone)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = colors.text, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium))
            if (summary != null) Text(summary, color = colors.textSecondary, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Icon(DsIcons.ChevronRight, null, Modifier.size(18.dp), tint = colors.textMuted)
    }
}

@Composable
fun DsMenuItem(text: String, onClick: () -> Unit, icon: ImageVector? = null, enabled: Boolean = true, danger: Boolean = false) {
    val colors = Ds.colors
    val ink = if (danger) colors.danger else colors.text
    DropdownMenuItem(
        text = { Text(text, style = MaterialTheme.typography.bodyMedium) }, onClick = onClick, enabled = enabled,
        leadingIcon = icon?.let { vector -> { Icon(vector, null, Modifier.size(18.dp)) } },
        colors = MenuDefaults.itemColors(textColor = ink, leadingIconColor = if (danger) colors.danger else colors.textSecondary,
            disabledTextColor = colors.textMuted.copy(alpha = 0.6f), disabledLeadingIconColor = colors.textMuted.copy(alpha = 0.5f)),
    )
}

// ---------------------------------------------------------------------------------------------
// Dialogs
// ---------------------------------------------------------------------------------------------

/** One dialog frame for every modal: title, scrolling body, wrapping right-aligned buttons. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DsDialog(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    dismissible: Boolean = true,
    progress: Boolean = false,
    buttons: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = Ds.colors
    // The frame sets its own margins: platform dialog widths differ between vendors and Android versions.
    Dialog(onDismissRequest = { if (dismissible) onDismiss() },
        properties = DialogProperties(dismissOnBackPress = dismissible, dismissOnClickOutside = dismissible, usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxWidth().pointerInput(dismissible) { detectTapGestures { if (dismissible) onDismiss() } }
            .padding(horizontal = 20.dp, vertical = 24.dp), contentAlignment = Alignment.Center) {
            Surface(modifier.widthIn(max = 480.dp).fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = colors.raised, contentColor = colors.text,
                border = BorderStroke(1.dp, colors.borderStrong)) {
                Column {
                    Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(title, Modifier.semantics { heading() }, color = colors.text, style = MaterialTheme.typography.titleLarge)
                        if (subtitle != null) Text(subtitle, color = colors.textSecondary, style = Ds.mono, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    ProgressLine(progress)
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
                    FlowRow(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(2.dp)) { buttons() }
                }
            }
        }
    }
}

@Composable
fun ConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    danger: Boolean = false,
    busy: Boolean = false,
    confirmEnabled: Boolean = true,
    dismissLabel: String = stringResource(R.string.common_cancel),
    extra: (@Composable ColumnScope.() -> Unit)? = null,
) {
    DsDialog(title = title, onDismiss = onDismiss, subtitle = subtitle, dismissible = !busy, progress = busy, buttons = {
        DsButton(dismissLabel, onDismiss, kind = ButtonKind.Ghost, enabled = !busy)
        DsButton(confirmLabel, onConfirm, kind = if (danger) ButtonKind.Danger else ButtonKind.Primary, enabled = confirmEnabled && !busy)
    }) {
        Text(text, color = Ds.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
        extra?.invoke(this)
    }
}

/** Provides the content colour for a subtree that is not inside a Surface. */
@Composable
fun WithInk(color: Color = Ds.colors.text, content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalContentColor provides color, content = content)
