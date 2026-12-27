package com.elasticninja.trainer

import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.elasticninja.trainer.ui.TrainerApp
import com.elasticninja.trainer.ui.theme.TrainerTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // The app is always light, so force dark system-bar icons whatever the system theme.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        // D16: release builds keep pain scores out of the recent-apps thumbnail.
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !debuggable) setRecentsScreenshotEnabled(false)
        val container = (application as TrainerApplication).container
        container.ensureLoaded()
        if (savedInstanceState == null) container.uploads?.appOpened()
        setContent {
            TrainerTheme { TrainerApp(container) }
        }
    }
}
