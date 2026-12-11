/*
 * Copyright (c) 2026 NetFoundry. All rights reserved.
 */

package org.openziti.mobile

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.lifecycle.ProcessLifecycleOwner
import org.openziti.mobile.model.Identity
import org.openziti.mobile.model.TunnelModel
import timber.log.Timber as Log

/**
 * Posts a notification for each identity that needs the user to sign in again (external login, TOTP code, TOTP setup)
 * once the app has been in the background for [BACKGROUND_GRACE_MS], and removes it once the identity needs nothing.
 * Tapping it opens that identity.
 */
class SignInNotifier(
    private val context: Context,
    private val model: TunnelModel,
    /** whether the VPN is on: with it off the services are not in use, and a backgrounded app gets frozen */
    private val tunnelUp: () -> Boolean,
) {
    private val tracker = SignInTracker()
    private val notifications = NotificationManagerCompat.from(context)
    private val watched = mutableMapOf<Identity, Observer<Identity.AuthState>>()
    private val main = Handler(Looper.getMainLooper())
    private val graceOver = Runnable { perform(tracker.graceOver(tunnelUp())) }

    /** Call on the main thread, once. */
    fun start() {
        // a notification left by a process that died says nothing about this one
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .filter { it.id == NOTIFICATION_ID }
            .forEach { notifications.cancel(it.tag, it.id) }

        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.sign_in_channel_name),
                NotificationManager.IMPORTANCE_HIGH).apply {
                description = context.getString(R.string.sign_in_channel_description)
            })

        model.identities().observeForever { list -> watch(list) }

        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                main.removeCallbacks(graceOver)
                perform(tracker.setForeground(true))
            }

            override fun onStop(owner: LifecycleOwner) {
                perform(tracker.setForeground(false))
                main.removeCallbacks(graceOver)
                main.postDelayed(graceOver, BACKGROUND_GRACE_MS)
            }
        })
    }

    private fun watch(identities: List<Identity>) {
        // removed first: an identity replaced under the same id must not lose the new one's state
        (watched.keys - identities.toSet()).forEach { gone ->
            watched.remove(gone)?.let { gone.authState().removeObserver(it) }
            perform(tracker.remove(gone.id))
        }
        for (identity in identities) {
            if (identity in watched) continue
            val observer = Observer<Identity.AuthState> {
                perform(tracker.update(identity.id, it.signInPrompt()))
            }
            watched[identity] = observer
            identity.authState().observeForever(observer)
        }
    }

    private fun perform(actions: List<SignInAction>) {
        for (action in actions) when (action) {
            is SignInAction.Cancel -> notifications.cancel(action.id, NOTIFICATION_ID)
            is SignInAction.Post -> post(action.id, action.prompt)
        }
    }

    @SuppressLint("MissingPermission") // checked with areNotificationsEnabled()
    private fun post(id: String, prompt: SignInPrompt) {
        if (!notifications.areNotificationsEnabled()) {
            Log.i("identity[$id] needs $prompt, notifications are off")
            tracker.dropped(id)
            return
        }
        val identity = model.identity(id)
        val title = identity?.name()?.value?.takeUnless { it.isBlank() || it == id } ?: identity?.zitiID ?: id
        val text = context.getString(when (prompt) {
            SignInPrompt.LOGIN -> R.string.sign_in_login
            SignInPrompt.TOTP_CODE -> R.string.sign_in_totp_code
            SignInPrompt.TOTP_SETUP -> R.string.sign_in_totp_setup
        })
        val open = PendingIntent.getActivity(context, id.hashCode(),
            Intent(context, ZitiMobileEdgeActivity::class.java)
                .putExtra(EXTRA_IDENTITY, id)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        notifications.notify(id, NOTIFICATION_ID,
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.z)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .setAutoCancel(false)
                .build())
    }

    companion object {
        const val CHANNEL_ID = "sign-in-required"
        /** the VPN service's foreground notification is 1 */
        const val NOTIFICATION_ID = 2
        const val EXTRA_IDENTITY = "org.openziti.mobile.extra.SIGN_IN_IDENTITY"
        /** time in the background before notifying: enough to sign in through a browser or read an authenticator app */
        const val BACKGROUND_GRACE_MS = 60_000L
    }
}
