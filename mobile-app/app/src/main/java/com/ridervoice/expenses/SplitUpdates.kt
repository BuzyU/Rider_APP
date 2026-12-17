package com.ridervoice.expenses

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.google.firebase.auth.FirebaseAuth
import com.ridervoice.MainActivity
import com.ridervoice.R
import com.ridervoice.navigation.Routes
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SplitUpdates @Inject constructor(@ApplicationContext private val context: Context) {
    private val refresh = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val updates = refresh.asSharedFlow()
    private val seen = linkedSetOf<String>()

    // Foreground SSE and background FCM can deliver the same change in either order.
    @Synchronized
    fun receive(uid: String?, change: String?, actor: String?) {
        if (uid.isNullOrBlank() || change.isNullOrBlank() || actor.isNullOrBlank() ||
            uid != FirebaseAuth.getInstance().currentUser?.uid || !seen.add(change)) return
        if (seen.size > 100) seen.remove(seen.first())
        refresh.tryEmit(uid)
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (!manager.areNotificationsEnabled()) return
            val channel = "split_updates"
            val title = context.getString(R.string.split_title)
            manager.createNotificationChannel(NotificationChannel(channel, title, NotificationManager.IMPORTANCE_DEFAULT))
            val intent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("NAV_ROUTE", Routes.expensesPath())
            val tap = PendingIntent.getActivity(context, 41041, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val message = NotificationCompat.Builder(context, channel)
                .setSmallIcon(R.mipmap.ic_launcher).setContentTitle(title)
                .setContentText(context.getString(R.string.split_notification, actor.take(40)))
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(tap).setAutoCancel(true).build()
            manager.notify(channel, actor.hashCode(), message)
        }
    }
}
