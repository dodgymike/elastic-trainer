package com.elasticninja.trainer.account

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

enum class AccountAction { SIGN_IN, SIGN_OUT, DELETE }

data class AccountResult(val action: AccountAction, val outcome: AccountOutcome)

/**
 * Runs the Settings account actions on [scope], the application's scope, so leaving the screen or rotating the phone
 * never cancels one half way. [working] and [result] outlive the screen; the screen shows [result] once and calls
 * [consumed]. One action at a time.
 */
class AccountController(val session: AccountSession, private val scope: CoroutineScope, private val log: (String) -> Unit = {}) {
    private val _working = MutableStateFlow<AccountAction?>(null)
    val working: StateFlow<AccountAction?> = _working
    private val _result = MutableStateFlow<AccountResult?>(null)
    val result: StateFlow<AccountResult?> = _result

    /** False if another action is still running. */
    fun run(action: AccountAction, block: suspend (AccountSession) -> AccountOutcome): Boolean {
        if (!_working.compareAndSet(null, action)) return false
        scope.launch {
            try {
                val outcome = try {
                    block(session)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("account: ${action.name} failed (${e.javaClass.simpleName})")
                    AccountOutcome.Failed(null)
                }
                _result.value = AccountResult(action, outcome)
            } finally {
                _working.value = null
            }
        }
        return true
    }

    fun consumed(r: AccountResult) {
        _result.compareAndSet(r, null)
    }
}
