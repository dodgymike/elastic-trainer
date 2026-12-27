package com.elasticninja.trainer.debug

import com.elasticninja.trainer.data.handover.PathOp
import com.elasticninja.trainer.data.handover.PoseFrame
import com.elasticninja.trainer.data.handover.PoseProp

/** Invented poses for the debug gallery and previews; not from the programme. */
object DiagramFixtures {
    private fun p(vararg xy: Int) = xy.toList().chunked(2).map { (x, y) -> listOf(x.toDouble(), y.toDouble()) }
    private fun head(x: Int, y: Int) = listOf(x.toDouble(), y.toDouble())

    private val stand = PoseFrame(
        head = head(50, 14), torso = p(50, 22, 50, 52),
        nearArm = p(50, 26, 44, 40, 46, 54), farArm = p(50, 26, 56, 40, 54, 54),
        nearLeg = p(50, 52, 46, 72, 46, 90, 52, 90), farLeg = p(50, 52, 54, 72, 54, 90, 60, 90),
    )
    private val reach = PoseFrame(
        head = head(50, 14), torso = p(50, 22, 50, 52),
        nearArm = p(50, 26, 42, 16, 38, 8), farArm = p(50, 26, 58, 16, 62, 8),
        nearLeg = p(50, 52, 42, 72, 40, 90, 46, 90), farLeg = p(50, 52, 58, 72, 60, 90, 66, 90),
    )
    private val lunge = PoseFrame(
        head = head(46, 20), torso = p(46, 28, 48, 56),
        nearArm = p(46, 32, 54, 42, 62, 48), farArm = p(46, 32, 54, 44, 52, 54),
        nearLeg = p(48, 56, 66, 70, 66, 90, 74, 90), farLeg = p(48, 56, 34, 74, 22, 88, 18, 90),
        props = listOf(PoseProp(shape = "circle", style = "weight", cx = 66.0, cy = 50.0, r = 5.0)),
    )
    private val bench = PoseFrame(
        head = head(20, 60), torso = p(28, 64, 58, 66),
        nearArm = p(34, 64, 34, 50, 34, 38), farArm = p(36, 64, 38, 52, 38, 40),
        nearLeg = p(58, 66, 70, 76, 72, 90), farLeg = p(58, 66, 74, 72, 80, 90),
        props = listOf(
            PoseProp(shape = "rect", style = "prop", x = 14.0, y = 70.0, width = 54.0, height = 6.0, rx = 2.0),
            PoseProp(shape = "path", style = "band", ops = listOf(
                PathOp("M", 34.0, 38.0), PathOp("Q", 50.0, 20.0, cx = 42.0, cy = 24.0), PathOp("L", 60.0, 30.0))),
            PoseProp(shape = "path", style = "arrow", ops = listOf(
                PathOp("M", 76.0, 46.0), PathOp("L", 76.0, 30.0), PathOp("M", 71.0, 35.0), PathOp("L", 76.0, 30.0), PathOp("L", 81.0, 35.0))),
        ),
    )
    private val topDown = PoseFrame(
        head = head(50, 22), torso = p(50, 30, 50, 60), ground = false,
        nearArm = p(50, 34, 30, 42, 18, 50), farArm = p(50, 34, 70, 42, 82, 50),
        nearLeg = p(50, 60, 40, 76, 36, 92), farLeg = p(50, 60, 60, 76, 64, 92),
    )
    private val topDownWide = topDown.copy(
        nearLeg = p(50, 60, 32, 74, 22, 90), farLeg = p(50, 60, 68, 74, 78, 90),
    )

    private val box = PoseProp(shape = "rect", style = "prop", x = 46.0, y = 74.0, width = 34.0, height = 16.0, rx = 2.0)
    private val stepOn = PoseFrame(
        head = head(40, 16), torso = p(40, 24, 40, 54),
        nearArm = p(40, 28, 46, 42, 48, 54), farArm = p(40, 28, 34, 42, 32, 54),
        nearLeg = p(40, 54, 54, 62, 56, 74, 62, 74), farLeg = p(40, 54, 38, 72, 36, 90, 42, 90),
        props = listOf(box),
    )
    private val stepUp = PoseFrame(
        head = head(60, 12), torso = p(60, 20, 60, 44),
        nearArm = p(60, 23, 55, 34, 56, 44), farArm = p(60, 23, 65, 34, 64, 44),
        nearLeg = p(60, 44, 58, 60, 58, 74, 64, 74), farLeg = p(60, 44, 66, 60, 70, 72, 74, 74),
        props = listOf(box),
    )

    /** Two frames of an invented step onto a box, for the home preview's demo step-up. */
    val stepUpFrames: List<PoseFrame> = listOf(stepOn, stepUp)

    /** Label -> frames, covering one and two frames, every prop style and the top-down caption. */
    val all: List<Pair<String, List<PoseFrame>>> = listOf(
        "Two frames" to listOf(stand, reach),
        "One frame, weight" to listOf(lunge),
        "Props, band, arrow" to listOf(bench),
        "Top-down, two frames" to listOf(topDown, topDownWide),
    )
}
