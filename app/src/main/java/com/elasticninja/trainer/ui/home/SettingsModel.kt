package com.elasticninja.trainer.ui.home

import androidx.annotation.StringRes
import com.elasticninja.trainer.data.CatalogEntry
import com.elasticninja.trainer.data.ImportResult
import com.elasticninja.trainer.data.ProgrammeCatalog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** User preferences from user.json (D21). [name] never leaves the phone. */
data class UserSettings(val name: String = "", val keepScreenOn: Boolean = true)

/** One programme in the settings list. A [caution] plan is only selected after its caution is confirmed. */
data class ProgrammeChoice(
    val id: String,
    @StringRes val titleRes: Int,
    val customTitle: String?,
    val caution: Boolean,
    @StringRes val cautionRes: Int?,
    val selected: Boolean,
) {
    companion object {
        fun from(catalog: ProgrammeCatalog, selectedId: String): List<ProgrammeChoice> = catalog.entries.map {
            ProgrammeChoice(it.id, it.titleRes, it.customTitle, it.caution, it.cautionRes, it.id == selectedId)
        }
    }
}

/** The caution gate for programme switching, kept pure so it is unit-tested. */
object ProgrammeSwitch {
    sealed interface Step {
        /** Already selected: nothing to do. */
        data object None : Step
        /** Show the caution and wait for the user's answer. */
        data class Confirm(val choice: ProgrammeChoice) : Step
        data class Apply(val choice: ProgrammeChoice) : Step
    }

    /** What a tap on [choice] does. */
    fun onPick(choice: ProgrammeChoice): Step = when {
        choice.selected -> Step.None
        choice.caution -> Step.Confirm(choice)
        else -> Step.Apply(choice)
    }

    /** The one check before saving a selection: a caution plan needs [cautionConfirmed]. */
    fun allowed(choice: ProgrammeChoice, cautionConfirmed: Boolean): Boolean =
        !choice.selected && (!choice.caution || cautionConfirmed)

    /** The write-time check against the catalog itself: the id exists, and a caution plan was confirmed. */
    fun canSave(entry: CatalogEntry?, cautionConfirmed: Boolean): Boolean =
        entry != null && (!entry.caution || cautionConfirmed)
}

/**
 * The settings side of the home source (ET-44). Defaults let fakes that don't test settings skip them.
 * [settings] is the live user.json preferences.
 */
interface SettingsSource {
    val settings: Flow<UserSettings> get() = flowOf(UserSettings())
    suspend fun setName(name: String): Boolean = false
    suspend fun setKeepScreenOn(on: Boolean): Boolean = false
    /** The catalog, with the current selection marked. */
    suspend fun programmes(): List<ProgrammeChoice> = emptyList()
    /** Saves the selection. Refuses an unknown id, or a caution plan unless [cautionConfirmed] (re-checked here). */
    suspend fun selectProgramme(id: String, cautionConfirmed: Boolean): Boolean = false
    /** The journaled, validated import of a programme file (replaces the imported/5-week slot). */
    suspend fun importBundle(json: String): ImportResult = ImportResult.Invalid(emptyList())
}
