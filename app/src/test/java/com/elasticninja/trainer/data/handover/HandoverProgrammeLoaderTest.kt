package com.elasticninja.trainer.data.handover

import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.how
import java.io.ByteArrayInputStream
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Fixture text is invented; the real programme is only read at runtime from -Dhandover.assets. */
class HandoverProgrammeLoaderTest {
    private fun fixture(
        items: String = """{"exercise":"aa","dose":"2 × 15 sec"},{"exercise":"bb","dose":"3 × 12"},{"exercise":"qq","dose":"1 go"}""",
        id: String = "fixture",
    ) = """
        {"id":"$id","exercises":{
          "aa":{"kind":"K","homeName":"Alpha","homeHow":"Alpha how","gymName":"Alpha gym","gymHow":"Alpha how"},
          "bb":{"kind":"K","homeName":"Beta","homeHow":"Beta how","gymName":"Beta","gymHow":"Beta gym how","logsWeight":true},
          "qq":{"kind":"K","homeName":"Quiz","homeHow":"Quiz how","gymName":"Quiz","gymHow":"Quiz how"},
          "rest":{"kind":"K","homeName":"Off","homeHow":"Off how","gymName":"Off","gymHow":"Off how"}},
         "weeks":[{"name":"W1","sub":"s","text":"t","days":[
           {"title":"D1","minutes":12,"items":[$items]},
           {"title":"D2","minutes":0,"items":[{"exercise":"rest","dose":"Day off"}]}]}],
         "cues":{"aa":"Alpha cue","bb":"Beta cue"},"gymCues":{"bb":"Beta gym cue"},
         "tests":[{"key":"t1","name":"T","area":"A","unit":"s"}],"testFeeds":{"qq":"t1"},
         "testColumns":{"0":0},"ownAchievements":["x"]}
    """.trimIndent()

    private val poses = """{"diagrams":{"aa":[{"head":[1,2,3],"torso":[[1,2],[3,4]]}]}}"""

    @Test fun mapsFixture() {
        val p = requireNotNull(HandoverProgrammeLoader.fromJson(fixture(), poses))
        assertEquals("fixture", p.id)
        val (d1, d2) = p.weeks.single().days
        assertEquals(false, d1.restDay)
        assertEquals(true, d2.restDay)
        assertEquals(listOf("aa", "bb", "qq"), d1.items.map { it.exerciseKey })
        assertEquals(listOf(null, null, "t1"), d1.items.map { it.testKey })
        assertTrue(d1.items[0].timerPlan() is TimerPlan.Steps)
        assertEquals(TimerPlan.Reps(3, 12, perSide = false), d1.items[1].timerPlan())
        assertTrue(d1.items[2].timerPlan() is TimerPlan.CountUp)
        assertNull(d2.items.single().timerPlan())
        assertEquals("aa", p.exercises.getValue("aa").diagramKey)
        assertNull(p.exercises.getValue("bb").diagramKey)
        assertTrue(p.exercises.getValue("bb").logsWeight)
    }

    @Test fun gymFallsBackToHomePerField() {
        val ex = HandoverProgrammeLoader.fromJson(fixture())!!.exercises
        val a = ex.getValue("aa").how(Mode.GYM)
        assertEquals(listOf("Alpha gym", "Alpha how", "Alpha cue"), listOf(a.name, a.howTo, a.cue))
        val b = ex.getValue("bb").how(Mode.GYM)
        assertEquals(listOf("Beta", "Beta gym how", "Beta gym cue"), listOf(b.name, b.howTo, b.cue))
        val bHome = ex.getValue("bb").how(Mode.HOME)
        assertEquals(listOf("Beta", "Beta how", "Beta cue"), listOf(bHome.name, bHome.howTo, bHome.cue))
        assertNull(ex.getValue("qq").how(Mode.GYM).cue)
    }

    @Test fun nullForMissingMalformedOrInvalid() {
        assertNull(HandoverProgrammeLoader.fromJson(null))
        assertNull(HandoverProgrammeLoader.fromJson(""))
        assertNull(HandoverProgrammeLoader.fromJson("{not json"))
        assertNull(HandoverProgrammeLoader.fromJson("""{"id":"x"}"""))
        assertNull(HandoverProgrammeLoader.fromJson(fixture(items = """{"exercise":"nope","dose":"1 min"}""")))
        assertNull(HandoverProgrammeLoader.fromJson(fixture(items = """{"exercise":"aa","dose":" "}""")))
        assertNull(HandoverProgrammeLoader.fromJson(fixture(id = "")))
        // Bad poses never reject the programme; they only drop the diagrams.
        assertNull(HandoverProgrammeLoader.fromJson(fixture(), "{bad")!!.exercises.getValue("aa").diagramKey)
    }

    @Test fun nullForOversize() {
        val big = fixture().replace("\"Alpha how\"", "\"" + "a".repeat(MAX_HANDOVER_ASSET_BYTES) + "\"")
        assertNull(HandoverProgrammeLoader.fromJson(big))
        val source = AssetProgrammeSource { path ->
            if (path == HandoverProgrammeLoader.PROGRAMME_ASSET) ByteArrayInputStream(big.encodeToByteArray()) else null
        }
        assertNull(source.load())
    }

    @Test fun assetSourceReadsOrReturnsNull() {
        val files = mapOf(HandoverProgrammeLoader.PROGRAMME_ASSET to fixture(), HandoverProgrammeLoader.POSES_ASSET to poses)
        val ok = AssetProgrammeSource { files[it]?.encodeToByteArray()?.let(::ByteArrayInputStream) }.load()
        assertEquals("aa", ok!!.exercises.getValue("aa").diagramKey)
        assertNull(AssetProgrammeSource { null }.load())
        assertNull(AssetProgrammeSource { throw java.io.FileNotFoundException(it) }.load())
    }

    /** Structural parity with the raw generated JSON for every week and day; no programme text is asserted. */
    @Test fun parityWithGeneratedProgrammeForAll28Days() {
        val dir = System.getProperty("handover.assets")
        val file = dir?.let { File(it, HandoverProgrammeLoader.PROGRAMME_ASSET) }
        assumeTrue("no local handover programme (handover.assets=$dir)", file?.isFile == true)
        val text = file!!.readText()
        val posesFile = File(dir, HandoverProgrammeLoader.POSES_ASSET).takeIf { it.isFile }
            ?: File("src/main/assets/${HandoverProgrammeLoader.POSES_ASSET}")
        val p = requireNotNull(HandoverProgrammeLoader.fromJson(text, posesFile.readText()))
        val raw = Json.parseToJsonElement(text).jsonObject
        val rawWeeks = raw.getValue("weeks").jsonArray
        val feeds = raw.getValue("testFeeds").jsonObject
        assertEquals(rawWeeks.size, p.weeks.size)
        var days = 0
        rawWeeks.forEachIndexed { w, rw ->
            val rawDays = rw.jsonObject.getValue("days").jsonArray
            assertEquals("week $w", rawDays.size, p.weeks[w].days.size)
            rawDays.forEachIndexed { d, rd ->
                val where = "week $w day $d"
                val day = p.weeks[w].days[d]
                val o = rd.jsonObject
                val minutes = o.getValue("minutes").jsonPrimitive.int
                assertEquals(where, minutes, day.minutes)
                assertEquals(where, minutes == 0, day.restDay)
                val rawItems = o.getValue("items").jsonArray.map { it.jsonObject }
                assertEquals(where, rawItems.size, day.items.size)
                assertEquals(where, rawItems.map { it.getValue("exercise").jsonPrimitive.content }, day.items.map { it.exerciseKey })
                assertEquals(where, rawItems.map { it.getValue("dose").jsonPrimitive.content }, day.items.map { it.dose })
                assertEquals(where, rawItems.map { feeds[it.getValue("exercise").jsonPrimitive.content]?.jsonPrimitive?.content },
                    day.items.map { it.testKey })
                days++
            }
        }
        assertEquals(28, days)
        assertEquals(raw.getValue("exercises").jsonObject.keys, p.exercises.keys)
    }

    /** Every item gets the plan its dose shape implies: timed → Steps, reps → Reps, test → CountUp, rest/pack → null. */
    @Test fun generatedProgrammeDosesPlan() {
        val dir = System.getProperty("handover.assets")
        val file = dir?.let { File(it, HandoverProgrammeLoader.PROGRAMME_ASSET) }
        assumeTrue("no local handover programme (handover.assets=$dir)", file?.isFile == true)
        val p = requireNotNull(HandoverProgrammeLoader.fromJson(file!!.readText()))
        val timed = Regex("""^(?:Up to )?(?:\d+ × )?\d+ (sec|min)""")
        val reps = Regex("""^\d+ × \d+""")
        p.days.flatMap { it.items }.forEach { item ->
            val plan = item.timerPlan()
            val what = "${item.exerciseKey}: ${plan?.let { it::class.simpleName }}"
            when {
                item.exerciseKey == "rest" || item.exerciseKey == "pack" -> assertNull(what, plan)
                item.testKey != null -> assertTrue(what, plan is TimerPlan.CountUp)
                timed.containsMatchIn(item.dose) -> assertTrue(what, plan is TimerPlan.Steps)
                reps.containsMatchIn(item.dose) -> assertTrue(what, plan is TimerPlan.Reps)
                else -> throw AssertionError("unplanned dose shape for ${item.exerciseKey}")
            }
        }
    }
}
