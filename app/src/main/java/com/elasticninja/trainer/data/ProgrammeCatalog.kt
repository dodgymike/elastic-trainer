package com.elasticninja.trainer.data

import androidx.annotation.StringRes
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.handover.LoadedProgramme
import com.elasticninja.trainer.model.ProgrammeBundle

/** Where a catalog entry's content comes from: v1 and v2 programmes share no type. */
sealed interface CatalogSource {
    data class Designer(val loaded: LoadedProgramme) : CatalogSource
    data class Bundled(val bundle: ProgrammeBundle) : CatalogSource
}

/**
 * One selectable programme. [titleRes] is used unless [customTitle] is set (an imported v1 plan keeps its own
 * name). [caution] marks a plan shown behind a warning, with the reason in [cautionRes].
 */
data class CatalogEntry(
    val id: String,
    @StringRes val titleRes: Int,
    val caution: Boolean,
    @StringRes val cautionRes: Int?,
    val source: CatalogSource,
    val customTitle: String? = null,
)

/** The programmes on offer (D9): the 28-day designer plan first when its asset loaded, then the v1 plan. */
class ProgrammeCatalog(val entries: List<CatalogEntry>) {
    init {
        require(entries.isNotEmpty()) { "The catalog always holds the bundled plan" }
    }

    val default: CatalogEntry get() = entries.first()

    fun entry(id: String?): CatalogEntry? = entries.firstOrNull { it.id == id }

    /** The saved choice while it still exists, else [default]; without the handover that is the v1 plan. */
    fun selected(savedId: String?): CatalogEntry = entry(savedId) ?: default

    companion object {
        /** Id of the plan shipped in assets/programmes; v1 users' data lives under it. */
        const val FIVE_WEEK_ID = "snowboard-5wk"

        /** [designer] is null when the handover asset is missing or invalid. [v1] is the repository's bundle. */
        fun build(designer: LoadedProgramme?, v1: ProgrammeBundle): ProgrammeCatalog {
            val bundled = v1.programme.id == FIVE_WEEK_ID
            val fiveWeek = CatalogEntry(
                id = v1.programme.id,
                titleRes = R.string.programme_title_five_week,
                caution = bundled,
                cautionRes = if (bundled) R.string.programme_caution_jumping else null,
                source = CatalogSource.Bundled(v1),
                customTitle = if (bundled) null else v1.programme.name,
            )
            // An id clash would merge two programmes' progress, so the v1 plan (holding existing data) wins.
            val designerEntry = designer?.takeIf { it.programme.id != v1.programme.id }?.let {
                CatalogEntry(it.programme.id, R.string.programme_title_designer, false, null, CatalogSource.Designer(it))
            }
            return ProgrammeCatalog(listOfNotNull(designerEntry, fiveWeek))
        }
    }
}
