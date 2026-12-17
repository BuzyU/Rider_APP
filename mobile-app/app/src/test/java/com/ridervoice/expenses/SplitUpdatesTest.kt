package com.ridervoice.expenses

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.google.firebase.auth.FirebaseAuth
import com.ridervoice.invites.InviteEventBus
import com.ridervoice.invites.InviteStreamClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SplitUpdatesTest {
    @Test fun liveEventShowsSenderOnceAndRejectsAnotherAccount() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val notifications = context.getSystemService(NotificationManager::class.java)
        val updates = SplitUpdates(context)
        val stream = InviteStreamClient(OkHttpClient(), InviteEventBus())
        stream.splitUpdates = updates
        mockkStatic(FirebaseAuth::class)
        try {
            val auth = mockk<FirebaseAuth>(relaxed = true)
            every { FirebaseAuth.getInstance() } returns auth
            every { auth.currentUser?.uid } returns "sam"
            updates.receive("other", "change", "@wrong")
            assertEquals(0, notifications.activeNotifications.size)
            stream.dispatchSseFrame("SPLIT_UPDATED",
                """{"recipient":"sam","changeId":"change","actor":"@piyush"}""")
            updates.receive("sam", "change", "@duplicate")
            val alert = notifications.activeNotifications.single().notification
            assertTrue(alert.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("@piyush"))
            assertEquals(Notification.VISIBILITY_PRIVATE, alert.visibility)
            assertNotNull(alert.contentIntent)
        } finally {
            unmockkStatic(FirebaseAuth::class)
        }
    }
}
