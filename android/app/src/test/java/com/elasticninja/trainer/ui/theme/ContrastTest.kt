package com.elasticninja.trainer.ui.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContrastTest {
    private fun assertAa(name: String, fg: Color, bg: Color, min: Double = 4.5) {
        val r = Contrast.ratio(fg, bg)
        println("contrast $name = %.2f".format(r))
        assertTrue("$name is %.2f, needs $min".format(r), r >= min)
    }

    @Test fun blackOnWhiteIs21() = assertEquals(21.0, Contrast.ratio(Color.Black, Color.White), 0.01)

    @Test fun bodyTextMeetsAa() {
        assertAa("text/background", TrainerColors.Text, TrainerColors.Background)
        assertAa("text/card", TrainerColors.Text, TrainerColors.Surface)
        assertAa("text/shade", TrainerColors.Text, TrainerColors.SurfaceHigh)
        assertAa("muted/background", TrainerColors.TextMuted, TrainerColors.Background)
        assertAa("muted/card", TrainerColors.TextMuted, TrainerColors.Surface)
    }

    @Test fun buttonsMeetAa() {
        assertAa("white/accent (large bold only)", Color.White, TrainerColors.Accent, 3.0)
        assertAa("white/accentFill", Color.White, TrainerColors.AccentFill)
        assertAa("white/navy", Color.White, TrainerColors.Text)
    }

    @Test fun coloursUsedAsTextMeetLargeTextAa() {
        for ((n, c) in listOf("accent" to TrainerColors.Accent, "rest" to TrainerColors.Rest, "done" to TrainerColors.Done)) {
            assertAa("$n/background", c, TrainerColors.Background, 3.0)
            assertAa("$n/card", c, TrainerColors.Surface, 3.0)
        }
    }

    @Test fun extraContrastPairs() {
        assertAa("accentFill/dialog", TrainerColors.AccentFill, TrainerColors.Surface)
        assertAa("accentFill/background", TrainerColors.AccentFill, TrainerColors.Background)
        assertAa("muted/shade", TrainerColors.TextMuted, TrainerColors.SurfaceHigh)
        assertAa("done icon/shade", TrainerColors.Done, TrainerColors.SurfaceHigh, 3.0)
        assertAa("accent fill vs track", TrainerColors.Accent, TrainerColors.Track, 3.0)
        assertAa("outline/background", TrainerColors.Outline, TrainerColors.Background, 3.0)
    }

    @Test fun weekColoursAreVisibleOnCards() {
        for (w in 1..5) assertAa("week$w/card", WeekStyle.forWeek(w).color, TrainerColors.Surface, 3.0)
    }
}
