package com.elasticninja.trainer.data

import com.elasticninja.trainer.engine.SessionPlanner
import com.elasticninja.trainer.model.UserState

/**
 * Upgrades v1 user state in place (DECISIONS.md D13). Dates and results are kept as they are (results already
 * carry their programme id); bare-id overrides move under the 5-week programme's id. Idempotent.
 */
object V1Migration {
    /** Ids never contain ':' (BundleValidator), so a key without one is a pre-ET-29 bare override. */
    fun isBare(key: String): Boolean = ':' !in key

    fun migrate(user: UserState, programmeId: String): UserState {
        val bare = user.overrides.keys.filter(::isBare)
        if (bare.isEmpty()) return user
        val keyed = user.overrides.filterKeys { !isBare(it) }.toMutableMap()
        for (id in bare) {
            // A keyed value already there wins field by field; the bare value fills its gaps.
            SessionPlanner.override(user.overrides, programmeId, id)?.let { keyed[SessionPlanner.overrideKey(programmeId, id)] = it }
        }
        return user.copy(overrides = keyed)
    }
}
