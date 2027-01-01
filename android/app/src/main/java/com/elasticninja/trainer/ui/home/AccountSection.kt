package com.elasticninja.trainer.ui.home

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.annotation.StringRes
import java.lang.ref.WeakReference
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elasticninja.trainer.R
import com.elasticninja.trainer.TrainerApplication
import com.elasticninja.trainer.account.AccountAction
import com.elasticninja.trainer.account.AccountController
import com.elasticninja.trainer.account.AccountOutcome
import com.elasticninja.trainer.account.AccountState
import com.elasticninja.trainer.account.GoogleIdTokens
import com.elasticninja.trainer.account.IdTokenException
import com.elasticninja.trainer.ui.theme.TrainerColors
import com.elasticninja.trainer.upload.UploadStatus
import com.elasticninja.trainer.upload.UploadSwitch
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/** Debug previews provide a controller over a fake session here; the app uses AppContainer's. */
val LocalAccountController = staticCompositionLocalOf<AccountController?> { null }

/** Debug previews provide an in-memory upload switch here; the app uses AppContainer's. */
val LocalUploadSwitch = staticCompositionLocalOf<UploadSwitch?> { null }

/** The Settings "Account" section (D30); draws nothing unless the build has a backend and a Google client id. */
@Composable
internal fun AccountSection(host: SettingsHost) {
    val container = (LocalContext.current.applicationContext as? TrainerApplication)?.container
    val controller = LocalAccountController.current ?: container?.accountController ?: return
    val clientId = container?.backendConfig?.webClientId.orEmpty()
    val uploads = LocalUploadSwitch.current ?: container?.uploads
    AccountSectionBody(host, controller, remember(clientId) { GoogleIdTokens(clientId) }, uploads)
}

@Composable
private fun AccountSectionBody(host: SettingsHost, controller: AccountController, google: GoogleIdTokens, uploads: UploadSwitch?) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val session = controller.session
    val state by session.state.collectAsStateWithLifecycle()
    val working by controller.working.collectAsStateWithLifecycle()
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    // Results left when Sign out was pressed: they stay 30 days, which the message says (D34, D36).
    var signOutWaiting by rememberSaveable { mutableIntStateOf(0) }
    var signOutPlural by rememberSaveable { mutableIntStateOf(0) }
    val messages = AccountMessages(
        signedIn = stringResource(R.string.account_done_sign_in),
        signedOut = if (signOutWaiting > 0 && signOutPlural != 0) pluralStringResource(signOutPlural, signOutWaiting, signOutWaiting)
        else stringResource(R.string.account_done_sign_out),
        deleted = stringResource(R.string.account_done_delete),
        noGoogle = stringResource(R.string.account_no_google),
        offline = stringResource(R.string.account_offline),
        waking = stringResource(R.string.account_waking),
        busy = stringResource(R.string.account_busy),
        ended = stringResource(R.string.account_session_ended),
        failed = stringResource(R.string.account_failed),
        signInLimited = stringResource(R.string.account_sign_in_limited),
    )
    // Idempotent; the app also loads it at start, but a screen opened another way must not wait forever.
    LaunchedEffect(session) { session.load() }
    // Results outlive the screen (the action runs on the app scope), so one finished during a rotation still shows.
    // Not keyed on the result: clearing it must not cancel the snackbar that is showing it.
    val currentMessages by rememberUpdatedState(messages)
    LaunchedEffect(controller) {
        controller.result.filterNotNull().collect { r ->
            controller.consumed(r)
            currentMessages.of(r.action, r.outcome)?.let {
                host.scope.launch { host.snackbar.showSnackbar(it, withDismissAction = true, duration = SnackbarDuration.Long) }
            }
        }
    }

    HorizontalDivider(color = TrainerColors.Track)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.account_title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.account_help), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.account_help_server), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyMedium)
        when (state) {
            AccountState.Loading -> Status(stringResource(R.string.account_loading))
            AccountState.SignedOut -> ProgressButton(
                label = R.string.account_sign_in,
                busyLabel = R.string.account_signing_in,
                busy = working == AccountAction.SIGN_IN,
                enabled = working == null,
            ) {
                // Only a weak reference rides along; the Activity is used just for the account chooser step.
                val activity = WeakReference(context)
                controller.run(AccountAction.SIGN_IN) { s ->
                    s.signIn { nonce ->
                        // A screen that is gone, finishing or destroyed (rotated during the nonce request) ends as
                        // cancelled, so Credential Manager never gets a dead Activity and the button never sticks.
                        val a = activity.get()?.findActivity()?.takeUnless { it.isFinishing || it.isDestroyed }
                            ?: throw IdTokenException(IdTokenException.Kind.CANCELLED)
                        google.idToken(a, nonce)
                    }
                }
            }
            is AccountState.SignedIn -> Column {
                // No email or name: the app never keeps them (D28).
                Status(stringResource(R.string.account_signed_in))
                Text(stringResource(R.string.account_signed_in_help), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyMedium)
                uploads?.let { Spacer(Modifier.height(8.dp)); UploadControls(it) }
                Spacer(Modifier.height(8.dp))
                ProgressButton(
                    label = R.string.account_sign_out,
                    busyLabel = R.string.account_signing_out,
                    busy = working == AccountAction.SIGN_OUT,
                    enabled = working == null,
                ) {
                    val notice = signOutNotice(uploads?.status?.value)
                    signOutPlural = notice?.first ?: 0
                    signOutWaiting = notice?.second ?: 0
                    controller.run(AccountAction.SIGN_OUT) { s -> s.signOut().also { google.clearState(appContext) } }
                }
                // The destructive action on its own line, well apart from Sign out.
                Spacer(Modifier.height(16.dp))
                ProgressButton(
                    label = R.string.account_delete,
                    busyLabel = R.string.account_deleting,
                    busy = working == AccountAction.DELETE,
                    enabled = working == null,
                    color = MaterialTheme.colorScheme.error,
                ) { confirmDelete = true }
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.account_delete_title)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text(stringResource(R.string.account_delete_body)) } },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        controller.run(AccountAction.DELETE) { s ->
                            s.deleteAccount().also { if (it == AccountOutcome.Done) google.clearState(appContext) }
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.account_delete_yes)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.account_delete_no))
                }
            },
        )
    }
}

/**
 * The sign-out notice's plural and count, or null with nothing left on the phone. Held ones stay 30 days too. With
 * storage-full results (D36) signing in again would not send them, so the notice drops "To send them, sign in again".
 */
internal fun signOutNotice(status: UploadStatus?): Pair<Int, Int>? {
    if (status == null) return null
    val count = status.waiting + status.held + status.storageFull
    if (count == 0) return null
    val plural = if (status.storageFull > 0) R.plurals.account_done_sign_out_kept else R.plurals.account_done_sign_out_waiting
    return plural to count
}

/** The "Upload my results" switch (D34), its help, and how many results are waiting. */
@Composable
private fun UploadControls(uploads: UploadSwitch) {
    val status by uploads.status.collectAsStateWithLifecycle()
    LaunchedEffect(uploads) { uploads.refresh() }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(value = status.enabled, role = Role.Switch, onValueChange = uploads::setUploads),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.upload_switch), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.width(12.dp))
        Switch(checked = status.enabled, onCheckedChange = null)
    }
    val help = when {
        status.includesDaysDone && status.includesAfterRun -> R.string.upload_help_days_done
        status.includesAfterRun -> R.string.upload_help_after_run
        else -> R.string.upload_help
    }
    Text(stringResource(help), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyMedium)
    Spacer(Modifier.height(4.dp))
    Text(stringResource(R.string.upload_help_off), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyMedium)
    // Off with nothing waiting says nothing. While storage is full nothing more uploads, so one line counts it all.
    val line = when {
        status.storageFull > 0 -> (status.storageFull + status.waiting).let { pluralStringResource(R.plurals.upload_storage_full, it, it) }
        status.enabled && status.waiting > 0 -> pluralStringResource(R.plurals.upload_waiting, status.waiting, status.waiting)
        status.enabled -> stringResource(R.string.upload_nothing_waiting)
        status.waiting > 0 -> pluralStringResource(R.plurals.upload_not_uploaded, status.waiting, status.waiting)
        else -> null
    }
    line?.let {
        Spacer(Modifier.height(4.dp))
        Text(it, style = MaterialTheme.typography.bodyMedium)
    }
    if (status.held > 0) {
        Spacer(Modifier.height(4.dp))
        Text(pluralStringResource(R.plurals.upload_held, status.held, status.held), style = MaterialTheme.typography.bodyMedium)
    }
    if (status.daysDoneClearGivenUp) {
        Spacer(Modifier.height(4.dp))
        Text(stringResource(R.string.upload_days_done_clear_given_up), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * The one-time "Uploads now include your after-run sessions" notice (D42, D44) for an account that switched uploads on
 * under the old text. It stays until answered: back and taps outside do nothing, and until then after-run sessions are
 * not queued (training results still are).
 */
@Composable
fun AfterRunUploadNotice(uploads: UploadSwitch) {
    val status by uploads.status.collectAsStateWithLifecycle()
    if (!status.askAfterRun) return
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.upload_reask_title), Modifier.semantics { heading() }) },
        text = { ScrollingBody(R.string.upload_reask_body) },
        confirmButton = { Button(onClick = { uploads.answerAfterRun(keep = true) }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.upload_reask_keep)) } },
        dismissButton = { TextButton(onClick = { uploads.answerAfterRun(keep = false) }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.upload_reask_off)) } },
    )
}

/**
 * The one-time "Uploads now include which days you've done" notice (D46). Like [AfterRunUploadNotice] it stays until
 * answered, and it waits while that notice shows, so two never stack. Until answered, days done are not sent.
 */
@Composable
fun DaysDoneUploadNotice(uploads: UploadSwitch) {
    val status by uploads.status.collectAsStateWithLifecycle()
    if (!status.askDaysDone || status.askAfterRun) return
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.upload_days_done_title), Modifier.semantics { heading() }) },
        text = { ScrollingBody(R.string.upload_days_done_body) },
        confirmButton = { Button(onClick = { uploads.answerDaysDone(keep = true) }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.upload_reask_keep)) } },
        dismissButton = { TextButton(onClick = { uploads.answerDaysDone(keep = false) }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.upload_reask_off)) } },
    )
}

/** A dialog body that scrolls, so long text at large font sizes can be read before answering; a line shows more follows. */
@Composable
internal fun ScrollingBody(@StringRes text: Int) {
    val scroll = rememberScrollState()
    Column {
        Column(Modifier.weight(1f, fill = false).verticalScroll(scroll)) { Text(stringResource(text)) }
        if (scroll.canScrollForward) HorizontalDivider()
    }
}

@Composable
private fun Status(text: String) =
    Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyLarge)

/** Outlined; while [busy] its label says what is happening, with a small spinner. */
@Composable
private fun ProgressButton(label: Int, busyLabel: Int, busy: Boolean, enabled: Boolean, color: Color = Color.Unspecified, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        // The busy button is disabled but keeps its full colour, so its label and spinner stay readable.
        colors = (if (color == Color.Unspecified) MaterialTheme.colorScheme.primary else color).let { c ->
            ButtonDefaults.outlinedButtonColors(contentColor = c, disabledContentColor = if (busy) c else c.copy(alpha = 0.38f))
        },
        modifier = Modifier.heightIn(min = 48.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                Spacer(Modifier.width(8.dp))
            }
            Text(stringResource(if (busy) busyLabel else label))
        }
    }
}

/** The message after an action; null for a cancelled picker (the user knows). */
internal class AccountMessages(
    val signedIn: String, val signedOut: String, val deleted: String, val noGoogle: String,
    val offline: String, val waking: String, val busy: String, val ended: String, val failed: String,
    val signInLimited: String,
) {
    fun of(action: AccountAction, outcome: AccountOutcome): String? = when (outcome) {
        AccountOutcome.Done -> when (action) {
            AccountAction.SIGN_IN -> signedIn
            AccountAction.SIGN_OUT -> signedOut
            AccountAction.DELETE -> deleted
        }
        AccountOutcome.Cancelled -> null
        AccountOutcome.NoGoogleAccount -> noGoogle
        AccountOutcome.GoogleUnavailable -> failed
        AccountOutcome.Offline -> offline
        is AccountOutcome.RateLimited -> busy
        is AccountOutcome.ServerWaking -> waking
        AccountOutcome.SessionEnded -> ended
        is AccountOutcome.Failed -> failed
        AccountOutcome.SignInLimited -> signInLimited
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
