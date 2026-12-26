package com.elasticninja.trainer.ui.home

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import com.elasticninja.trainer.R
import com.elasticninja.trainer.domain.progress.DayProgress
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.ui.theme.TrainerColors

/**
 * Below a card's tick row, like the page: the tip, "Last time" while the sheet is closed, the action button and the
 * collapsible "How to" sheet (full instructions, easier option and, for moves that log weights, the weight box).
 * The action is hidden while [onStartTimer] is null, and drawn outlined while [stopActive] (stop advice today).
 */
@Composable
fun DayCardDetails(
    details: CardDetails,
    name: String,
    day: Day,
    position: Int,
    exercise: Exercise,
    mode: Mode,
    onEdit: ProgressEdit,
    modifier: Modifier = Modifier,
    onStartTimer: (() -> Unit)? = null,
    stopActive: Boolean = false,
) {
    // Kept per day and item, like the page's openMore set, so redraws and rotation keep it open.
    var open by rememberSaveable(day.index, position) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        details.cue?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
        if (!open) details.lastTime?.let {
            Text(stringResource(R.string.daycard_last_time, it), style = MaterialTheme.typography.bodyLarge)
        }
        if (details.action != CardAction.NONE && onStartTimer != null) {
            val label = stringResource(if (details.action == CardAction.COUNT_REPS) R.string.daycard_count_reps else R.string.daycard_start_timer)
            val spoken = stringResource(R.string.daycard_action_label, label, name)
            val m = Modifier.heightIn(min = 48.dp).semantics { contentDescription = spoken }
            if (stopActive) {
                OutlinedButton(onClick = onStartTimer, modifier = m, border = BorderStroke(1.dp, TrainerColors.Outline)) {
                    Text(label, color = TrainerColors.Text)
                }
            } else {
                Button(onClick = onStartTimer, modifier = m,
                    colors = ButtonDefaults.buttonColors(containerColor = TrainerColors.Text, contentColor = Color.White),
                ) { Text(label, fontWeight = FontWeight.Bold) }
            }
        }
        if (details.hasSheet) HowToSheet(details, open, { open = it }, name, day, exercise, mode, onEdit)
    }
}

@Composable
private fun HowToSheet(
    details: CardDetails, open: Boolean, onOpen: (Boolean) -> Unit, name: String, day: Day, exercise: Exercise, mode: Mode,
    onEdit: ProgressEdit,
) {
    val parts = buildList {
        add(stringResource(R.string.daycard_sheet_how_to))
        if (details.easier != null) add(stringResource(R.string.daycard_sheet_easier))
        if (details.weightBox) add(stringResource(R.string.daycard_sheet_weight))
    }
    val title = parts.joinToString(stringResource(R.string.daycard_sheet_separator))
    val state = stringResource(if (open) R.string.daycard_expanded else R.string.daycard_collapsed)
    Column(Modifier.fillMaxWidth().animateContentSize()) {
        Row(
            Modifier.heightIn(min = 48.dp).clickable(role = Role.Button) { onOpen(!open) }.semantics { stateDescription = state },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The chevron is inline, so it stays next to the last word when the title wraps.
            val chevron = mapOf("chevron" to InlineTextContent(Placeholder(1.3.em, 1.3.em, PlaceholderVerticalAlign.TextCenter)) {
                Icon(if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, contentDescription = null, tint = TrainerColors.Text)
            })
            Text(buildAnnotatedString {
                withStyle(SpanStyle(textDecoration = TextDecoration.Underline)) { append(title) }
                append(' '); appendInlineContent("chevron")
            }, Modifier.clearAndSetSemantics { contentDescription = title }, inlineContent = chevron, fontWeight = FontWeight.SemiBold)
        }
        if (open) Column(Modifier.padding(bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (details.howTo.isNotBlank()) Text(details.howTo, Modifier.widthIn(max = 600.dp), style = MaterialTheme.typography.bodyLarge)
            details.easier?.let { easier ->
                Text(buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(stringResource(R.string.daycard_easier)) }
                    append(' '); append(easier)
                }, Modifier.widthIn(max = 600.dp), style = MaterialTheme.typography.bodyLarge)
            }
            if (details.weightBox) WeightBox(details, name, day, mode, exercise, onEdit)
        }
    }
}

/**
 * Free text, capped like the page (a long paste is cut, not dropped). While focused it shows what was typed, so a
 * late save never eats keystrokes; otherwise the stored value. Hosts clear focus before replacing progress
 * (Clear all, programme switch), or a focused box would keep showing the old text.
 */
@Composable
private fun WeightBox(details: CardDetails, name: String, day: Day, mode: Mode, exercise: Exercise, onEdit: ProgressEdit) {
    var text by rememberSaveable(day.index, mode, exercise.key) { mutableStateOf(details.weight) }
    var focused by remember { mutableStateOf(false) }
    val label = stringResource(R.string.daycard_weight_for, name)
    OutlinedTextField(
        value = if (focused) text else details.weight,
        onValueChange = { v ->
            val capped = v.take(DayProgress.MAX_WEIGHT_CHARS)
            text = capped
            onEdit { DayProgress.logWeight(it, day, mode, exercise, capped) }
        },
        // The name goes in the label slot: a description on the field itself is not exposed (it merges its children), D23.
        label = { Text(stringResource(R.string.daycard_weight_label), Modifier.semantics { contentDescription = label }) },
        supportingText = details.lastTime?.let { { Text(stringResource(R.string.daycard_last_time, it), style = MaterialTheme.typography.bodyMedium) } },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        modifier = Modifier.widthIn(max = 280.dp).fillMaxWidth()
            .onFocusChanged {
                if (it.isFocused && !focused) text = details.weight
                focused = it.isFocused
            },
    )
}

/** At the foot of the day's exercises while stop advice is active: says the advice is at the top, with a button that scrolls there. */
@Composable
fun StopAdviceNotice(onShow: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier.fillMaxWidth().border(2.dp, TrainerColors.Accent, shape).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(stringResource(R.string.daycard_stop_notice), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold)
        OutlinedButton(onClick = onShow, modifier = Modifier.heightIn(min = 48.dp), border = BorderStroke(1.dp, TrainerColors.Outline)) {
            Text(stringResource(R.string.daycard_stop_show), color = TrainerColors.Text)
        }
    }
}
