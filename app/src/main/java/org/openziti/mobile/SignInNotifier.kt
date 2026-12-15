/*
 * Copyright (c) 2026 NetFoundry. All rights reserved.
 */

package org.openziti.mobile

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.asLiveData
import kotlinx.coroutines.flow.StateFlow
import org.openziti.mobile.model.Identity
import org.openziti.mobile.model.TunnelModel
import timber.log.Timber as Log
import java.util.UUID

/**
 * Posts a notification for each identity that needs the user to sign in again (external login, TOTP code, TOTP setup)
 * once the app has been in the background for [BACKGROUND_GRACE_MS], and removes it once the identity needs nothing.
 * Tapping it opens that identity.
 */
class SignInNotifier(
    private val context: Context,
    private val model: TunnelModel,
    /** whether the VPN is on: with it off the services are not in use, and a backgrounded app gets frozen */
    private val tunnelUp: StateFlow<Boolean>,
) {
    private val tracker = SignInTracker()
    private val notifications = NotificationManagerCompat.from(context)
    /** identities whose notification is up */
    private val shown = mutableSetOf<String>()
    /** identity -> stops watching it */
    private val watched = mutableMapOf<Identity, () -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val graceOver = Runnable { perform(tracker.graceOver()) }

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

        ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                intent.getStringExtra(EXTRA_IDENTITY)?.let(::removed)
            }
        }, IntentFilter(ACTION_DISMISSED).apply { addDataScheme(SCHEME) }, ContextCompat.RECEIVER_NOT_EXPORTED)

        model.identities().observeForever { list -> watch(list) }
        tunnelUp.asLiveData().observeForever { perform(tracker.setTunnelUp(it)) }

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
            watched.remove(gone)?.invoke()
            perform(tracker.remove(gone.id))
        }
        for (identity in identities) {
            if (identity in watched) continue
            // authState() makes a new LiveData on each call: the observer has to be removed from this one
            val states = identity.authState()
            val observer = Observer<Identity.AuthState> {
                perform(tracker.update(identity.id, it.signInPrompt()))
            }
            states.observeForever(observer)
            watched[identity] = { states.removeObserver(observer) }
        }
    }

    private fun perform(actions: List<SignInAction>) {
        for (action in actions) when (action) {
            is SignInAction.Cancel -> {
                notifications.cancel(action.id, NOTIFICATION_ID)
                removed(action.id)
            }
            is SignInAction.Post -> post(action.id, action.prompt)
        }
    }

    /** The notification for [id] is gone. Android keeps a summary whose group is empty: it goes with the last one. */
    private fun removed(id: String) {
        if (shown.remove(id) && shown.isEmpty()) notifications.cancel(NOTIFICATION_ID)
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
        // again each time: swiping the last notification away takes the summary with it
        postSummary()
        // the data keeps each identity's PendingIntents apart: extras and request codes do not
        val data = Uri.fromParts(SCHEME, id, null)
        val open = PendingIntent.getActivity(context, id.hashCode(),
            Intent(context, ZitiMobileEdgeActivity::class.java)
                .setData(data)
                .putExtra(EXTRA_IDENTITY, id)
                .putExtra(EXTRA_TOKEN, token)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        notifications.notify(id, NOTIFICATION_ID,
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.z)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .setDeleteIntent(PendingIntent.getBroadcast(context, id.hashCode(),
                    Intent(ACTION_DISMISSED).setPackage(context.packageName).setData(data).putExtra(EXTRA_IDENTITY, id),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                .setOnlyAlertOnce(true)
                .setGroup(GROUP)
                .setAutoCancel(false)
                .build())
        shown += id
    }

    /**
     * The summary of our own group. Without it Android bundles these notifications with the VPN's, and a tap on that
     * bundle opens the app's main screen. It has [NOTIFICATION_ID] and no tag: an identity's notification always has one.
     */
    @SuppressLint("MissingPermission") // checked with areNotificationsEnabled() by post()
    private fun postSummary() {
        notifications.notify(NOTIFICATION_ID,
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.z)
                .setGroup(GROUP)
                .setGroupSummary(true)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                .setContentIntent(PendingIntent.getActivity(context, 0,
                    Intent(context, ZitiMobileEdgeActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
                .build())
    }

    companion object {
        const val CHANNEL_ID = "sign-in-required"
        /** the VPN service's foreground notification is 1 */
        const val NOTIFICATION_ID = 2
        private const val GROUP = "sign-in-required"
        private const val SCHEME = "ziti-identity"
        /** the user swiped a notification away */
        private const val ACTION_DISMISSED = "org.openziti.mobile.action.SIGN_IN_DISMISSED"
        const val EXTRA_IDENTITY = "org.openziti.mobile.extra.SIGN_IN_IDENTITY"
        private const val EXTRA_TOKEN = "org.openziti.mobile.extra.SIGN_IN_TOKEN"
        /** time in the background before notifying: enough to sign in through a browser or read an authenticator app */
        const val BACKGROUND_GRACE_MS = 60_000L

        /**
         * Marks this process's notifications: the activity is exported, so any app can send it [EXTRA_IDENTITY]. One per
         * process is enough, as [start] removes the notifications an earlier process left.
         */
        private val token = UUID.randomUUID().toString()

        /** The identity whose sign-in notification sent [intent], or null if it did not come from one. */
        fun identityOf(intent: Intent): String? =
            intent.getStringExtra(EXTRA_IDENTITY)?.takeIf { intent.getStringExtra(EXTRA_TOKEN) == token }
    }
}
