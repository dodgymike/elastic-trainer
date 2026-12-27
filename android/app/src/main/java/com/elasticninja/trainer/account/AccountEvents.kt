package com.elasticninja.trainer.account

/**
 * Account changes the results outbox reacts to (docs/backend-api.md section 5). Called after the local state
 * changed; implementations must be quick and must not throw.
 */
interface AccountEvents {
    fun signedIn(userId: String)
    /** Signed out here, or the backend refused the refresh token: keep this user's queued results 30 days. */
    fun signedOut(userId: String)
    /** "Delete my account and data" succeeded: purge this user's queued results now. */
    fun accountDeleted(userId: String)
    /** The backend reports the account no longer exists: purge this user's queued results now. */
    fun accountGone(userId: String)
}

/** Builds without a backend and debug previews; the app uses UploadCoordinator (D34). */
object NoAccountEvents : AccountEvents {
    override fun signedIn(userId: String) = Unit
    override fun signedOut(userId: String) = Unit
    override fun accountDeleted(userId: String) = Unit
    override fun accountGone(userId: String) = Unit
}
