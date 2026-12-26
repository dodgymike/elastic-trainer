package com.elasticninja.trainer.ui.home

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The bar and rail label rules (D23 part two): decided by measured widths and heights, not by font scale. */
class TabLabelFitTest {
    @Test fun oneLineWhileEveryLabelFits() {
        assertFalse(tabLabelsNeedTwoLines(listOf(150, 180, 200, 140), 200f))
    }

    @Test fun oneLabelTooWideMakesAllTwoLines() {
        // The 1.3 font, 360dp case: one long label is cut mid-word on one line.
        assertTrue(tabLabelsNeedTwoLines(listOf(150, 180, 201, 140), 200f))
    }

    @Test fun noRoomMeasuredYetKeepsOneLine() {
        assertFalse(tabLabelsNeedTwoLines(listOf(150, 180), 0f))
        assertFalse(tabLabelsNeedTwoLines(emptyList(), 200f))
    }

    @Test fun railHidesLabelsOnlyWhenTallerThanItsRoom() {
        assertFalse(railHidesLabels(fullPx = 900, roomPx = 900))
        assertTrue(railHidesLabels(fullPx = 901, roomPx = 900))
    }

    @Test fun railKeepsLabelsBeforeBothAreMeasured() {
        assertFalse(railHidesLabels(fullPx = 0, roomPx = 900))
        assertFalse(railHidesLabels(fullPx = 1200, roomPx = 0))
    }
}
