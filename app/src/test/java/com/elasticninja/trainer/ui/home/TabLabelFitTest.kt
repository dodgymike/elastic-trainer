package com.elasticninja.trainer.ui.home

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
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

    /** Documents the assumption behind the bar's room: Material 3's internal item padding; re-measure after a BOM bump. */
    @Test fun barRoomFollowsMaterialPaddingOn360dp() {
        // 360 - 16 side - 3 x 8 gaps = 320; 80 per item; less 6 = 74.
        assertEquals(74.dp, barLabelRoom(360.dp, 4))
    }

    @Test fun railRoomLeavesTwoDpSlack() {
        assertEquals(70.dp, railLabelRoom())
    }
}
