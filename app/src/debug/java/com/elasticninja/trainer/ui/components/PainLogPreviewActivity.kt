package com.elasticninja.trainer.ui.components

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.PainCopy
import com.elasticninja.trainer.domain.progress.PainEntry
import com.elasticninja.trainer.domain.progress.PainLog
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.domain.safety.DayAdvice
import com.elasticninja.trainer.ui.theme.TrainerTheme

/** Debug only: the pain log and banner with an INVENTED copy, for screenshots. Extra "fallback" drops the copy. */
class PainLogPreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val copy = if (intent.getBooleanExtra("fallback", false)) null else FIXTURE
        setContent {
            TrainerTheme {
                var state by remember {
                    mutableStateOf(ProgressState(pain = mapOf(4 to PainEntry(3, 5), 5 to PainEntry(6, 2, "Invented fixture note"))))
                }
                val day = 5
                val stopText = stringResource(R.string.safety_generic_stop)
                val headingFormat = stringResource(R.string.pain_generic_heading)
                val advice = PainLog.adviceFor(state, day, copy, stopText) { n, score -> headingFormat.format(n, score) }
                Column(
                    Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding()
                        .verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    // Banner below the card, so its height changes never move the pickers.
                    PainLogCard(copy, PainLog.entry(state, day), PainLog.previous(state, day),
                        onChange = { state = PainLog.setPain(state, day, it) }, dayIndex = day)
                    PainAdviceBanner((advice as? DayAdvice.Lines)?.lines.orEmpty())
                }
            }
        }
    }

    private companion object {
        val FIXTURE = PainCopy(
            areas = listOf(
                PainCopy.Area("area1", "Area A", "Area A, 0–10", "Invented caution for area A."),
                PainCopy.Area("area2", "Area B", "Area B, 0–10", "Invented caution for area B."),
            ),
            stop = "Invented stop advice.", headingTemplate = "{label} at {score}.", panelTitle = "Invented panel",
            notLogged = "Not logged", rules = emptyList(), urgent = PainCopy.Rule("Invented", "Invented"),
            notTreatment = "Invented",
        )
    }
}
