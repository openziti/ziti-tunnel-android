/*
 * Copyright (c) 2026 NetFoundry. All rights reserved.
 */

package org.openziti.mobile

import org.openziti.mobile.model.Identity

/** What an identity needs from the user before it can work again. */
enum class SignInPrompt { LOGIN, TOTP_CODE, TOTP_SETUP }

/** The prompt this state waits for, or null when it needs nothing from the user. */
fun Identity.AuthState.signInPrompt(): SignInPrompt? = when (this) {
    is Identity.AuthJWT -> SignInPrompt.LOGIN
    Identity.AuthTOTP -> SignInPrompt.TOTP_CODE
    Identity.EnrollTOTP -> SignInPrompt.TOTP_SETUP
    else -> null
}

sealed interface SignInAction {
    data class Post(val id: String, val prompt: SignInPrompt) : SignInAction
    data class Cancel(val id: String) : SignInAction
}

/**
 * Decides which sign-in notifications to show: one per identity that needs the user, posted only while the VPN is on and
 * the app has been in the background for a while, and cancelled once the identity needs nothing. The wait leaves the user
 * alone while they are in a browser or an authenticator app to sign in: the app is in the background then too. Not
 * thread-safe: call it from one thread.
 */
class SignInTracker {
    private enum class Visibility { FOREGROUND, LEAVING, BACKGROUND }

    private val needed = mutableMapOf<String, SignInPrompt>()
    private val posted = mutableMapOf<String, SignInPrompt>()
    // a process started without a screen, as by the always-on VPN at boot, is in the background from the start
    private var visibility = Visibility.BACKGROUND
    private var tunnelUp = false

    fun update(id: String, prompt: SignInPrompt?): List<SignInAction> {
        if (prompt == null) {
            needed.remove(id)
            return cancel(id)
        }
        needed[id] = prompt
        return if (showing()) post(id) else emptyList()
    }

    fun remove(id: String): List<SignInAction> {
        needed.remove(id)
        return cancel(id)
    }

    /** The notification for [id] could not be shown (notifications off): try again the next time the app goes to the background. */
    fun dropped(id: String) {
        posted.remove(id)
    }

    /** The app went to the background (true: came back): nothing is posted until [graceOver]. */
    fun setForeground(foreground: Boolean): List<SignInAction> {
        visibility = if (foreground) Visibility.FOREGROUND else Visibility.LEAVING
        return emptyList()
    }

    /**
     * The VPN went on (true) or off. With it off the services are not in use, and the app may be frozen: what is shown is
     * taken down, and posted again once the VPN is back on with the app in the background.
     */
    fun setTunnelUp(up: Boolean): List<SignInAction> {
        if (up == tunnelUp) return emptyList()
        tunnelUp = up
        return if (up) postNeeded() else posted.keys.toList().flatMap(::cancel)
    }

    /**
     * The app has stayed in the background since the last [setForeground] (false): post what is needed, if the VPN is on.
     * A timer that came due while the app was frozen fires as it is reopened: the VPN is off then, so nothing alerts.
     */
    fun graceOver(): List<SignInAction> {
        if (visibility != Visibility.LEAVING) return emptyList()
        visibility = Visibility.BACKGROUND
        return postNeeded()
    }

    private fun showing() = visibility == Visibility.BACKGROUND && tunnelUp

    private fun postNeeded(): List<SignInAction> =
        if (showing()) needed.keys.toList().flatMap(::post) else emptyList()

    private fun post(id: String): List<SignInAction> {
        val prompt = needed[id] ?: return emptyList()
        if (posted[id] == prompt) return emptyList()
        posted[id] = prompt
        return listOf(SignInAction.Post(id, prompt))
    }

    private fun cancel(id: String): List<SignInAction> =
        if (posted.remove(id) != null) listOf(SignInAction.Cancel(id)) else emptyList()
}
