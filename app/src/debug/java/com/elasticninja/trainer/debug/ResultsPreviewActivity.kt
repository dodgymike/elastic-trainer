package com.elasticninja.trainer.debug

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Scaffold
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.domain.progress.Achievements
import com.elasticninja.trainer.domain.progress.AutoAchievement
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.domain.progress.ScoreRow
import com.elasticninja.trainer.domain.progress.TestScores
import com.elasticninja.trainer.domain.safety.SafetyPanel
import com.elasticninja.trainer.domain.safety.SafetyRule
import com.elasticninja.trainer.ui.components.AchievementsSection
import com.elasticninja.trainer.ui.components.SafetySection
import com.elasticninja.trainer.ui.components.ScoreTable
import com.elasticninja.trainer.ui.components.autoAchievementLabel
import com.elasticninja.trainer.ui.theme.TrainerTheme

/** Debug-only: invented fixtures for the scores, achievements and safety sections. Launch via adb. */
class ResultsPreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val keys = listOf("k1" to ("Sample test A" to "Area one"), "k2" to ("Sample test B" to "Area two"))
        val units = mapOf("k1" to "seconds", "k2" to "reps")
        setContent {
            TrainerTheme {
                var state by remember { mutableStateOf(ProgressState(
                    tests = mapOf("k1" to listOf("40", "45", "52"), "k2" to listOf("-5", "", "5")),
                    own = setOf(0),
                    custom = listOf(com.elasticninja.trainer.domain.progress.CustomAchievement("Invented goal", true)),
                )) }
                val rows = keys.map { (k, nameArea) ->
                    val s = state.tests[k].orEmpty()
                    ScoreRow(k, nameArea.first, nameArea.second, units.getValue(k), s.getOrElse(0) { "" },
                        s.getOrElse(1) { "" }, s.getOrElse(2) { "" }, TestScores.change(s))
                }
                val panel = SafetyPanel(
                    "Invented safety title",
                    listOf(SafetyRule("Rule heading", "Invented rule body text for the layout check.")),
                    SafetyRule("Urgent heading", "Invented urgent text."),
                    "Invented note that this is not treatment.", "Not logged",
                )
                val snack = remember { SnackbarHostState() }
                Scaffold(snackbarHost = { SnackbarHost(snack) }) { inner ->
                Column(Modifier.padding(inner).windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    ScoreTable(rows, { k, c, t -> state = TestScores.setScore(state, k, c, t) }, intro = "Invented intro line for the scores.")
                    AchievementsSection(
                        auto = listOf(AutoAchievement("first-day", true), AutoAchievement("week-1", true),
                            AutoAchievement("week-2", false), AutoAchievement("all-days", false)),
                        autoLabel = { autoAchievementLabel(it) },
                        own = listOf("Invented own goal one", "Invented own goal two"),
                        ownTicked = state.own, custom = state.custom,
                        onToggleOwn = { state = state.copy(own = if (it in state.own) state.own - it else state.own + it) },
                        onAddCustom = { state = Achievements.addCustom(state, it) },
                        onToggleCustom = { state = Achievements.toggleCustom(state, it) },
                        onRemoveCustom = { state = Achievements.removeCustom(state, it) },
                        snackbar = snack,
                        onUndoRemove = { i, g -> state = Achievements.restoreCustom(state, i, g) },
                    )
                    SafetySection(panel)
                }
                }
            }
        }
    }
}
