package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.R
import com.elasticninja.trainer.upload.UploadStatus
import org.junit.Assert.*
import org.junit.Test

/** Which sign-out notice is shown, and with what count (D34, D36). */
class SignOutNoticeTest {
    @Test fun storageFullResultsAreCountedAndPickTheKeptNotice() {
        assertEquals(R.plurals.account_done_sign_out_kept to 6, signOutNotice(UploadStatus(true, waiting = 2, held = 1, storageFull = 3)))
        assertEquals(R.plurals.account_done_sign_out_kept to 1, signOutNotice(UploadStatus(false, storageFull = 1)))
    }

    @Test fun withoutStorageFullItIsTheWaitingNotice() {
        assertEquals(R.plurals.account_done_sign_out_waiting to 3, signOutNotice(UploadStatus(true, waiting = 2, held = 1)))
        assertEquals(R.plurals.account_done_sign_out_waiting to 1, signOutNotice(UploadStatus(false, held = 1)))
    }

    @Test fun nothingLeftOrNoUploadsSaysThePlainNotice() {
        assertNull(signOutNotice(UploadStatus(true)))
        assertNull(signOutNotice(null))
    }
}
