package com.elasticninja.trainer.data.handover

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runs everywhere: the poses asset is committed, and the loader limits need no page. */
class HandoverPosesTest {
    private val poses = requireNotNull(parseHandoverPoses(File("src/main/assets/diagrams/first-chair-poses.json").readText()))

    @Test fun diagramsStayOnTheGrid() {
        val frames = poses.diagrams.values.flatten()
        assertFalse(frames.isEmpty())
        frames.forEach { f ->
            val pts = listOfNotNull(f.torso, f.nearArm, f.nearLeg, f.farArm, f.farLeg).flatten() + listOf(f.head)
            pts.forEach { p -> assertEquals(2, p.size); assertTrue(p.all { it in 0.0..100.0 }) }
            f.props.forEach { assertTrue(it.style, it.style in setOf("prop", "weight", "band", "arrow")) }
        }
    }

    @Test fun gymVariantsHaveAHomeDiagramAndFallBack() {
        val gym = poses.diagrams.keys.filter { it.endsWith("_g") }
        assertTrue(gym.isNotEmpty())
        gym.forEach { assertTrue(it, it.removeSuffix("_g") in poses.diagrams) }
        val homeOnly = poses.diagrams.keys.first { !it.endsWith("_g") && "${it}_g" !in poses.diagrams }
        assertEquals(poses.diagrams[homeOnly], poses.forExercise(homeOnly, gym = true))
        val withGym = gym.first().removeSuffix("_g")
        assertTrue(poses.forExercise(withGym, gym = true) != poses.forExercise(withGym, gym = false))
    }

    @Test fun loaderRejectsOversizedAndMalformedAssets() {
        val big = "{\"diagrams\":{},\"pad\":\"" + "x".repeat(MAX_HANDOVER_ASSET_BYTES) + "\"}"
        assertNull(parseHandoverPoses(big))
        assertNull(parseHandoverProgramme(big))
        assertNull(parseHandoverProgramme("{not json"))
        assertNull(parseHandoverProgramme("{}"))
        assertTrue(parseHandoverPoses("{\"diagrams\":{}}") != null)
    }
}
