package com.elasticninja.trainer.ui.home

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.domain.progress.DayProgress
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.ui.theme.TrainerColors

/**
 * Below a card's tick row, like the page: the tip, the action button and the collapsible "How to" sheet holding the
 * full instructions, the easier option and (for moves that log weights) the weight/reps box with "Last time".
 */
@Composable
fun DayCardDetails(
    details: CardDetails,
    name: String,
    day: Day,
    position: Int,
    exercise: Exercise,
    mode: Mode,
    onStartTimer: () -> Unit,
    onEdit: ProgressEdit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        details.cue?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
        if (details.action != CardAction.NONE) {
            val label = stringResource(if (details.action == CardAction.COUNT_REPS) R.string.daycard_count_reps else R.string.daycard_start_timer)
            val spoken = stringResource(R.string.daycard_action_label, label, name)
            Button(
                onClick = onStartTimer,
                modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = spoken },
                colors = ButtonDefaults.buttonColors(containerColor = TrainerColors.Text, contentColor = Color.White),
            ) { Text(label, fontWeight = FontWeight.Bold) }
        }
        if (details.hasSheet) HowToSheet(details, day, position, exercise, mode, onEdit)
    }
}

@Composable
private fun HowToSheet(details: CardDetails, day: Day, position: Int, exercise: Exercise, mode: Mode, onEdit: ProgressEdit) {
    // Kept per day and item, like the page's openMore set, so redraws and rotation keep it open.
    var open by rememberSaveable(day.index, position) { mutableStateOf(false) }
    val title = stringResource(if (details.weightBox) R.string.daycard_how_to_weights else R.string.daycard_how_to)
    val state = stringResource(if (open) R.string.daycard_expanded else R.string.daycard_collapsed)
    Column(Modifier.fillMaxWidth().animateContentSize()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(role = Role.Button) { open = !open }
                .semantics { stateDescription = state },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, Modifier.weight(1f, fill = false), fontWeight = FontWeight.SemiBold, textDecoration = TextDecoration.Underline)
            Spacer(Modifier.width(4.dp))
            Icon(if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, contentDescription = null, tint = TrainerColors.Text)
        }
        if (open) Column(Modifier.padding(bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (details.howTo.isNotBlank()) Text(details.howTo, Modifier.widthIn(max = 600.dp), style = MaterialTheme.typography.bodyLarge)
            details.easier?.let { easier ->
                Text(buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(stringResource(R.string.daycard_easier)) }
                    append(' '); append(easier)
                }, Modifier.widthIn(max = 600.dp), style = MaterialTheme.typography.bodyLarge)
            }
            if (details.weightBox) WeightBox(details, day, mode, exercise, onEdit)
        }
    }
}

/**
 * Free text, capped like the page. While focused it ignores the stored value, so a late save never eats keystrokes.
 * The label and "Last time" sit inside the field's own semantics, so TalkBack reads them with it.
 */
@Composable
private fun WeightBox(details: CardDetails, day: Day, mode: Mode, exercise: Exercise, onEdit: ProgressEdit) {
    var text by rememberSaveable(day.index, mode, exercise.key) { mutableStateOf(details.weight) }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(details.weight, focused) { if (!focused) text = details.weight }
    OutlinedTextField(
        value = text,
        onValueChange = { v ->
            if (v.length <= DayProgress.MAX_WEIGHT_CHARS) {
                text = v
                onEdit { DayProgress.logWeight(it, day, mode, exercise, v) }
            }
        },
        label = { Text(stringResource(R.string.daycard_weight_label)) },
        supportingText = details.lastTime?.let { { Text(stringResource(R.string.daycard_last_time, it)) } },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        modifier = Modifier.widthIn(max = 280.dp).fillMaxWidth().onFocusChanged { focused = it.isFocused },
    )
}
