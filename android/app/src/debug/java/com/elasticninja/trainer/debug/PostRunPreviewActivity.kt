package com.elasticninja.trainer.debug

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.elasticninja.trainer.TrainerApplication
import com.elasticninja.trainer.data.FileOps
import com.elasticninja.trainer.data.PainAdviceLine
import com.elasticninja.trainer.data.RealFileOps
import com.elasticninja.trainer.data.routine.RoutineLog
import com.elasticninja.trainer.data.routine.SeenFlag
import com.elasticninja.trainer.timer.TimerHub
import com.elasticninja.trainer.ui.postrun.PostRunContent
import com.elasticninja.trainer.ui.postrun.PostRunViewModel
import com.elasticninja.trainer.ui.theme.TrainerTheme
import java.io.File
import java.io.IOException

/**
 * Debug-only screenshot harness for the post-run screen (ET-70). Its log and safety flag live in cacheDir, so nothing
 * reaches the app's own records. Extras: `--es session full|short`, `--ei page N`, `--ez timer true` (starts that
 * page's timer), `--ei done N` (ticks the first N items), `--ez fresh true` (first visit: safety text open),
 * `--ez failsave true` (every save fails), `--ez stop true` (invented stop advice for today).
 */
class PostRunPreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val session = intent.getStringExtra("session") ?: "full"
        val page = intent.getIntExtra("page", -1)
        val timer = intent.getBooleanExtra("timer", false)
        val done = intent.getIntExtra("done", 0)
        val failSave = intent.getBooleanExtra("failsave", false)
        val advice = if (!intent.getBooleanExtra("stop", false)) emptyList() else
            listOf(PainAdviceLine("demo-area", 7, stop = true, heading = "Demo area: stop today", text = "Invented advice text for the preview."))
        val loaded = (application as TrainerApplication).container.postRun
        val root = File(cacheDir, "post-run-preview")
        val seen = File(root, "seen").also { if (intent.getBooleanExtra("fresh", false) && savedInstanceState == null) it.delete() }
        val ops: FileOps = if (!failSave) RealFileOps else object : FileOps by RealFileOps {
            override fun writeSynced(file: File, text: String) = throw IOException("preview: storage full")
        }
        val log = RoutineLog(File(root, "programmes"), ops, root = root)
        setContent {
            TrainerTheme {
                if (loaded == null) Text("No routine") else {
                    val vm: PostRunViewModel = viewModel(factory = viewModelFactory {
                        initializer { PostRunViewModel(loaded, session, log, System::currentTimeMillis, TimerHub.state) }
                    })
                    if (savedInstanceState == null) LaunchedEffect(Unit) {
                        vm.items.take(done).forEach { vm.setDone(it.position, true) }
                    }
                    PostRunContent(vm, keepScreenOn = true, onClose = { finish() }, safetySeen = SeenFlag(seen), initialPage = page,
                        autoStart = timer, advice = advice)
                }
            }
        }
    }
}
