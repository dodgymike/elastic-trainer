package com.elasticninja.trainer.ui.components

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import com.elasticninja.trainer.ui.theme.TrainerTheme

/** Debug-only: shows the trail map with an invented programme (for the committed screenshots). */
class TrailMapPreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val programme = Programme(
            id = "preview", title = "Preview", exercises = emptyMap(),
            weeks = (0 until 4).map { w ->
                Week("Week ${w + 1}", days = (0 until 7).map { d -> Day(w * 7 + d, "Day", 10, d == 6, emptyList()) })
            },
        )
        setContent {
            TrainerTheme {
                var selected by rememberSaveable { mutableStateOf<Int?>(11) }
                Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                    Text("Trail map preview")
                    TrailMap(programme, done = (0..10).toSet(), selectedDay = selected, onDayTap = { selected = it })
                }
            }
        }
    }
}
