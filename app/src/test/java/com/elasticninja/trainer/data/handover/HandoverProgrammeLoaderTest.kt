package com.elasticninja.trainer.data.handover

import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.v2.ExerciseText
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.ResultTest
import com.elasticninja.trainer.model.v2.how
import java.io.ByteArrayInputStream
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Fixture text is invented; the real programme is only read at runtime from -Dhandover.assets. */
class HandoverProgrammeLoaderTest {
    private val firstItems = """{"exercise":"aa","dose":"2 × 15 sec"},{"exercise":"bb","dose":"3 × 12"},{"exercise":"qq","dose":"1 go"}"""

    /** Seven days: the first with [items], five fillers, and a rest day. */
    private fun week(name: String = "W", items: String = firstItems, minutes: Int = 12, days: Int = 7): String {
        val train = listOf("""{"title":"D0","minutes":$minutes,"items":[$items]}""") +
            (1 until days - 1).map { """{"title":"D$it","minutes":10,"items":[{"exercise":"aa","dose":"1 min"}]}""" }
        val all = (train + """{"title":"Off","minutes":0,"items":[{"exercise":"rest","dose":"Day off"}]}""").take(days)
        return """{"name":"$name","sub":"s","text":"t","days":[${all.joinToString(",")}]}"""
    }

    private fun fixture(
        items: String = firstItems,
        id: String = "fixture",
        weeks: String = week("W1", items) + "," + week("W2"),
    ) = """
        {"id":"$id","exercises":{
          "aa":{"kind":"K","homeName":"Alpha","homeHow":"Alpha how","gymName":"Alpha gym","gymHow":"Alpha how"},
          "bb":{"kind":"K","homeName":"Beta","homeHow":"Beta how","gymName":"Beta","gymHow":"Beta gym how","logsWeight":true},
          "qq":{"kind":"K","homeName":"Quiz","homeHow":"Quiz how","gymName":"Quiz","gymHow":"Quiz how","easier":"Quiz easier"},
          "rest":{"kind":"K","homeName":"Off","homeHow":"Off how","gymName":"Off","gymHow":"Off how"}},
         "weeks":[$weeks],
         "cues":{"aa":"Alpha cue","bb":"Beta cue"},"gymCues":{"bb":"Beta gym cue"},
         "tests":[{"key":"t1","name":"T","area":"A","unit":"s"}],"testFeeds":{"qq":"t1"},
         "testColumns":{"0":0,"1":1},"ownAchievements":["x","y"]}
    """.trimIndent()

    private val poses = """{"diagrams":{"aa":[{"head":[1,2,3],"torso":[[1,2],[3,4]]}]}}"""

    @Test fun mapsFixture() {
        val p = requireNotNull(HandoverProgrammeLoader.fromJson(fixture(), poses))
        assertEquals("fixture", p.id)
        assertEquals(2, p.weeks.size)
        val days = p.weeks[0].days
        assertEquals(List(7) { it == 6 }, days.map { it.restDay })
        val d0 = days[0]
        assertEquals(listOf("aa", "bb", "qq"), d0.items.map { it.exerciseKey })
        assertEquals(listOf(null, null, "t1"), d0.items.map { it.resultKey })
        assertTrue(d0.items[0].timerPlan() is TimerPlan.Steps)
        assertEquals(TimerPlan.Reps(3, 12, perSide = false), d0.items[1].timerPlan())
        // CountUp.testKey is the exercise key; the results key stays on the item.
        assertEquals(TimerPlan.CountUp(120, "qq"), d0.items[2].timerPlan())
        assertNull(days[6].items.single().timerPlan())
        assertEquals("aa", p.exercises.getValue("aa").diagramKey)
        assertNull(p.exercises.getValue("bb").diagramKey)
        assertTrue(p.exercises.getValue("bb").logsWeight)
        assertEquals("Quiz easier", p.exercises.getValue("qq").easier)
        assertEquals(listOf(ResultTest("t1", "T", "A", "s")), p.tests)
        assertEquals(mapOf("qq" to "t1"), p.testFeeds)
        assertEquals(mapOf(0 to 0, 1 to 1), p.testColumns)
        assertEquals(listOf("x", "y"), p.ownAchievements)
    }

    @Test fun dayIndexIsFlattenedAcrossWeeks() {
        val p = requireNotNull(HandoverProgrammeLoader.fromJson(fixture()))
        assertEquals((0 until 14).toList(), p.days.map { it.index })
        assertEquals(7, p.weeks[1].days[0].index)
        assertEquals(13, p.weeks[1].days[6].index)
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
        assertNull(HandoverProgrammeLoader.fromJson(fixture(weeks = "")))
        assertNull(HandoverProgrammeLoader.fromJson(fixture(weeks = """{"name":"W","days":[]}""")))
        assertNull(HandoverProgrammeLoader.fromJson(fixture(weeks = week(days = 6))))
        assertNull(HandoverProgrammeLoader.fromJson(fixture(weeks = week() + "," + week(days = 8))))
        assertNull(HandoverProgrammeLoader.fromJson(fixture(weeks = week(minutes = -1))))
        assertNull(HandoverProgrammeLoader.fromJson(fixture().replace(""""testColumns":{"0":0""", """"testColumns":{"zero":0""")))
        assertNotNull(HandoverProgrammeLoader.fromJson(fixture(weeks = week())))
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
        val ok = requireNotNull(AssetProgrammeSource { files[it]?.encodeToByteArray()?.let(::ByteArrayInputStream) }.load())
        assertEquals("aa", ok.programme.exercises.getValue("aa").diagramKey)
        assertNotNull(ok.poses?.forExercise("aa", gym = true))
        val noPoses = requireNotNull(AssetProgrammeSource { if (it == HandoverProgrammeLoader.PROGRAMME_ASSET) fixture().byteInputStream() else null }.load())
        assertNull(noPoses.poses)
        assertNull(AssetProgrammeSource { null }.load())
        assertNull(AssetProgrammeSource { throw java.io.FileNotFoundException(it) }.load())
    }

    private fun loadGenerated(): Pair<String, String>? {
        val dir = System.getProperty("handover.assets")
        val file = dir?.let { File(it, HandoverProgrammeLoader.PROGRAMME_ASSET) }
        assumeTrue("no local handover programme (handover.assets=$dir)", file?.isFile == true)
        val posesFile = File(dir, HandoverProgrammeLoader.POSES_ASSET).takeIf { it.isFile }
            ?: File("src/main/assets/${HandoverProgrammeLoader.POSES_ASSET}")
        return file!!.readText() to posesFile.readText()
    }

    private fun JsonObject.str(k: String): String? = (get(k) as? JsonPrimitive)?.takeIf { it.isString }?.content

    /**
     * Parity with the raw generated JSON for every week, day and exercise. Text is compared by
     * equality with assertTrue, so a failure names only indices, never programme wording.
     */
    @Test fun parityWithGeneratedProgrammeForAll28Days() {
        val (text, posesText) = requireNotNull(loadGenerated())
        val p = requireNotNull(HandoverProgrammeLoader.fromJson(text, posesText))
        val raw = Json.parseToJsonElement(text).jsonObject
        val rawWeeks = raw.getValue("weeks").jsonArray
        val feeds = raw.getValue("testFeeds").jsonObject
        assertEquals(rawWeeks.size, p.weeks.size)
        var days = 0
        rawWeeks.forEachIndexed { w, rw ->
            val ow = rw.jsonObject
            val week = p.weeks[w]
            assertTrue("week $w name", ow.str("name") == week.name)
            assertTrue("week $w sub", ow.str("sub") == week.sub)
            assertTrue("week $w text", ow.str("text") == week.text)
            val rawDays = ow.getValue("days").jsonArray
            assertEquals("week $w", rawDays.size, week.days.size)
            rawDays.forEachIndexed { d, rd ->
                val where = "week $w day $d"
                val day = week.days[d]
                val o = rd.jsonObject
                assertEquals(where, w * 7 + d, day.index)
                assertTrue("$where title", o.str("title") == day.title)
                val minutes = o.getValue("minutes").jsonPrimitive.int
                assertEquals(where, minutes, day.minutes)
                assertEquals(where, minutes == 0, day.restDay)
                val rawItems = o.getValue("items").jsonArray.map { it.jsonObject }
                assertEquals(where, rawItems.size, day.items.size)
                rawItems.forEachIndexed { i, ri ->
                    val item = day.items[i]
                    val key = ri.str("exercise")
                    assertTrue("$where item $i key", key == item.exerciseKey)
                    assertTrue("$where item $i dose", ri.str("dose") == item.dose)
                    assertTrue("$where item $i result key", feeds[key]?.jsonPrimitive?.content == item.resultKey)
                }
                days++
            }
        }
        assertEquals(28, days)
        assertEquals(28, p.days.map { it.index }.toSet().size)

        val rawEx = raw.getValue("exercises").jsonObject
        val cues = raw.getValue("cues").jsonObject
        val gymCues = raw["gymCues"]?.jsonObject ?: JsonObject(emptyMap())
        assertTrue("exercise keys", rawEx.keys == p.exercises.keys)
        rawEx.keys.sorted().forEachIndexed { n, key ->
            val e = rawEx.getValue(key).jsonObject
            val ex = p.exercises.getValue(key)
            val homeCue = cues[key]?.jsonPrimitive?.content
            val home = ExerciseText(e.str("homeName")!!, e.str("homeHow")!!, homeCue)
            val gym = ExerciseText(
                e.str("gymName")?.takeIf { it.isNotBlank() } ?: home.name,
                e.str("gymHow")?.takeIf { it.isNotBlank() } ?: home.howTo,
                gymCues[key]?.jsonPrimitive?.content ?: homeCue,
            )
            assertTrue("exercise $n home", ex.how(Mode.HOME) == home)
            assertTrue("exercise $n gym", ex.how(Mode.GYM) == gym)
            assertTrue("exercise $n kind", e.str("kind") == ex.kind)
            assertTrue("exercise $n easier", e.str("easier") == ex.easier)
            assertEquals("exercise $n logsWeight", e["logsWeight"]?.jsonPrimitive?.boolean ?: false, ex.logsWeight)
        }

        val rawTests = raw.getValue("tests").jsonArray.map { it.jsonObject }
            .map { ResultTest(it.str("key")!!, it.str("name")!!, it.str("area")!!, it.str("unit")!!) }
        assertTrue("tests", rawTests == p.tests)
        assertTrue("testFeeds", feeds.mapValues { it.value.jsonPrimitive.content } == p.testFeeds)
        val columns = raw.getValue("testColumns").jsonObject.entries.associate { (k, v) -> k.toInt() to v.jsonPrimitive.int }
        assertTrue("testColumns", columns == p.testColumns)
        assertTrue("ownAchievements", raw.getValue("ownAchievements").jsonArray.map { it.jsonPrimitive.content } == p.ownAchievements)
    }

    /** Every item gets the plan its dose shape implies: timed → Steps, reps → Reps, test → CountUp, rest/pack → null. */
    @Test fun generatedProgrammeDosesPlan() {
        val p = requireNotNull(HandoverProgrammeLoader.fromJson(requireNotNull(loadGenerated()).first))
        val timed = Regex("""^(?:Up to )?(?:\d+ × )?\d+ (sec|min)""")
        val reps = Regex("""^\d+ × \d+""")
        p.days.flatMap { it.items }.forEach { item ->
            val plan = item.timerPlan()
            val what = "${item.exerciseKey}: ${plan?.let { it::class.simpleName }}"
            when {
                item.exerciseKey == "rest" || item.exerciseKey == "pack" -> assertNull(what, plan)
                item.resultKey != null -> assertTrue(what, plan is TimerPlan.CountUp)
                timed.containsMatchIn(item.dose) -> assertTrue(what, plan is TimerPlan.Steps)
                reps.containsMatchIn(item.dose) -> assertTrue(what, plan is TimerPlan.Reps)
                else -> throw AssertionError("unplanned dose shape for ${item.exerciseKey}")
            }
        }
    }
}
