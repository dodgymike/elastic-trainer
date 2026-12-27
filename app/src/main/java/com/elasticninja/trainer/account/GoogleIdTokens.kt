package com.elasticninja.trainer.account

import android.content.Context
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.CancellationException

/**
 * "Sign in with Google" through Credential Manager (docs/backend-api.md section 2). Only the ID token is read;
 * the credential's email, display name and photo are never read, kept or logged (D28, D30).
 */
class GoogleIdTokens(private val webClientId: String) {
    /** [activity] must be an Activity context (the account picker is shown over it). */
    suspend fun idToken(activity: Context, nonce: String): String {
        // The button flow: Google pairs a user-tapped "Sign in with Google" with this option. It always shows the
        // account chooser (no auto-select, all accounts on the phone) and binds the ID token to the server's nonce.
        val option = GetSignInWithGoogleOption.Builder(webClientId).setNonce(nonce).build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        val credential = try {
            CredentialManager.create(activity).getCredential(activity, request).credential
        } catch (e: GetCredentialCancellationException) {
            throw IdTokenException(IdTokenException.Kind.CANCELLED)
        } catch (e: NoCredentialException) {
            throw IdTokenException(IdTokenException.Kind.NO_ACCOUNT)
        } catch (e: GetCredentialException) {
            Log.w(TAG, "getCredential failed: ${e.javaClass.simpleName}")
            throw IdTokenException(IdTokenException.Kind.UNAVAILABLE)
        }
        if (credential !is CustomCredential || credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
            throw IdTokenException(IdTokenException.Kind.UNAVAILABLE)
        }
        return try {
            GoogleIdTokenCredential.createFrom(credential.data).idToken
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            throw IdTokenException(IdTokenException.Kind.UNAVAILABLE)
        }
    }

    /** After signing out, so the picker asks again next time. Failures are ignored. */
    suspend fun clearState(context: Context) {
        try {
            CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest())
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "clearCredentialState failed: ${e.javaClass.simpleName}")
        }
    }

    private companion object { const val TAG = "GoogleIdTokens" }
}
