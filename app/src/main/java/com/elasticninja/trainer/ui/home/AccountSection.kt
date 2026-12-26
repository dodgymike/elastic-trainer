package com.elasticninja.trainer.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elasticninja.trainer.R
import com.elasticninja.trainer.TrainerApplication
import com.elasticninja.trainer.account.AccountOutcome
import com.elasticninja.trainer.account.AccountSession
import com.elasticninja.trainer.account.AccountState
import com.elasticninja.trainer.account.GoogleIdTokens
import com.elasticninja.trainer.ui.theme.TrainerColors
import kotlinx.coroutines.launch

/** The Settings "Account" section (D30); draws nothing unless the build has a backend and a Google client id. */
@Composable
internal fun AccountSection(host: SettingsHost) {
    val container = (LocalContext.current.applicationContext as? TrainerApplication)?.container ?: return
    val session = container.account ?: return
    AccountSectionBody(host, session, remember(container) { GoogleIdTokens(container.backendConfig.webClientId) })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccountSectionBody(host: SettingsHost, session: AccountSession, google: GoogleIdTokens) {
    val context = LocalContext.current
    val state by session.state.collectAsStateWithLifecycle()
    // Idempotent; the app also loads it at start, but a screen opened another way must not wait forever.
    LaunchedEffect(session) { session.load() }
    var working by remember { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    val messages = AccountMessages(
        signedIn = stringResource(R.string.account_done_sign_in),
        signedOut = stringResource(R.string.account_done_sign_out),
        deleted = stringResource(R.string.account_done_delete),
        noGoogle = stringResource(R.string.account_no_google),
        offline = stringResource(R.string.account_offline),
        busy = stringResource(R.string.account_busy),
        ended = stringResource(R.string.account_session_ended),
        failed = stringResource(R.string.account_failed),
    )

    // Runs on the host scope so leaving Settings does not cancel a half-finished call.
    fun run(done: String, action: suspend () -> AccountOutcome) {
        if (working) return
        working = true
        host.scope.launch {
            val text = try { messages.of(action(), done) } finally { working = false }
            text?.let { host.snackbar.showSnackbar(it, withDismissAction = true) }
        }
    }

    HorizontalDivider(color = TrainerColors.Track)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.account_title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.account_help), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyMedium)
        when (state) {
            AccountState.Loading -> Text(stringResource(R.string.account_loading), style = MaterialTheme.typography.bodyLarge)
            AccountState.SignedOut -> Button(
                onClick = { run(messages.signedIn) { session.signIn { nonce -> google.idToken(context, nonce) } } },
                enabled = !working,
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text(stringResource(R.string.account_sign_in)) }
            is AccountState.SignedIn -> {
                // No email or name: the app never keeps them (D28).
                Text(stringResource(R.string.account_signed_in), style = MaterialTheme.typography.bodyLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { run(messages.signedOut) { session.signOut().also { google.clearState(context) } } },
                        enabled = !working,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text(stringResource(R.string.account_sign_out)) }
                    OutlinedButton(
                        onClick = { confirmDelete = true },
                        enabled = !working,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text(stringResource(R.string.account_delete)) }
                }
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.account_delete_title)) },
            text = { Text(stringResource(R.string.account_delete_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        run(messages.deleted) { session.deleteAccount().also { if (it == AccountOutcome.Done) google.clearState(context) } }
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

/** The message after an action; null for a cancelled picker (the user knows). */
internal class AccountMessages(
    val signedIn: String, val signedOut: String, val deleted: String, val noGoogle: String,
    val offline: String, val busy: String, val ended: String, val failed: String,
) {
    fun of(outcome: AccountOutcome, done: String): String? = when (outcome) {
        AccountOutcome.Done -> done
        AccountOutcome.Cancelled -> null
        AccountOutcome.GoogleUnavailable -> noGoogle
        AccountOutcome.Offline -> offline
        is AccountOutcome.RateLimited -> busy
        AccountOutcome.SessionEnded -> ended
        is AccountOutcome.Failed -> failed
    }
}
