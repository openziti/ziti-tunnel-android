/*
 * Copyright (c) 2026 NetFoundry. All rights reserved.
 */

package org.openziti.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.openziti.mobile.SignInAction.Cancel
import org.openziti.mobile.SignInAction.Post
import org.openziti.mobile.SignInPrompt.LOGIN
import org.openziti.mobile.SignInPrompt.TOTP_CODE
import org.openziti.mobile.SignInPrompt.TOTP_SETUP
import org.openziti.mobile.model.Identity

class SignInTrackerTest {
    private val tracker = SignInTracker().apply { setTunnelUp(true) }

    @Test
    fun postsInBackground() {
        assertEquals(listOf(Post("a", TOTP_CODE)), tracker.update("a", TOTP_CODE))
    }

    @Test
    fun samePromptIsNotPostedAgain() {
        tracker.update("a", TOTP_CODE)
        assertEquals(emptyList<SignInAction>(), tracker.update("a", TOTP_CODE))
    }

    @Test
    fun promptChangeInBackgroundReposts() {
        tracker.update("a", TOTP_SETUP)
        assertEquals(listOf(Post("a", TOTP_CODE)), tracker.update("a", TOTP_CODE))
    }

    @Test
    fun clearedStateCancels() {
        tracker.update("a", LOGIN)
        assertEquals(listOf(Cancel("a")), tracker.update("a", null))
    }

    @Test
    fun clearingWhatWasNeverPostedDoesNothing() {
        assertEquals(emptyList<SignInAction>(), tracker.update("a", null))
    }

    @Test
    fun foregroundHoldsUntilBackground() {
        assertEquals(emptyList<SignInAction>(), tracker.setForeground(true))
        assertEquals(emptyList<SignInAction>(), tracker.update("a", LOGIN))
        assertEquals(emptyList<SignInAction>(), tracker.setForeground(false))
        assertEquals(listOf(Post("a", LOGIN)), tracker.graceOver())
    }

    @Test
    fun updateWithinGraceWaits() {
        tracker.setForeground(true)
        tracker.setForeground(false)
        assertEquals(emptyList<SignInAction>(), tracker.update("a", TOTP_CODE))
        assertEquals(listOf(Post("a", TOTP_CODE)), tracker.graceOver())
    }

    @Test
    fun returningWithinGracePostsNothing() {
        tracker.setForeground(true)
        tracker.update("a", LOGIN)
        tracker.setForeground(false)
        tracker.setForeground(true)
        assertEquals(emptyList<SignInAction>(), tracker.graceOver())
    }

    @Test
    fun graceOverWithTunnelDownPostsNothing() {
        tracker.setTunnelUp(false)
        tracker.setForeground(true)
        tracker.update("a", LOGIN)
        tracker.setForeground(false)
        assertEquals(emptyList<SignInAction>(), tracker.graceOver())
        assertEquals(emptyList<SignInAction>(), tracker.update("a", TOTP_CODE))
    }

    @Test
    fun tunnelUpInBackgroundPostsWhatIsNeeded() {
        tracker.setTunnelUp(false)
        tracker.setForeground(true)
        tracker.update("a", LOGIN)
        tracker.setForeground(false)
        tracker.graceOver()
        assertEquals(listOf(Post("a", LOGIN)), tracker.setTunnelUp(true))
    }

    @Test
    fun tunnelUpWithinGraceWaits() {
        tracker.setTunnelUp(false)
        tracker.setForeground(true)
        tracker.update("a", LOGIN)
        tracker.setForeground(false)
        assertEquals(emptyList<SignInAction>(), tracker.setTunnelUp(true))
        assertEquals(listOf(Post("a", LOGIN)), tracker.graceOver())
    }

    @Test
    fun tunnelUpInForegroundPostsNothing() {
        tracker.setTunnelUp(false)
        tracker.update("a", LOGIN)
        tracker.setForeground(true)
        assertEquals(emptyList<SignInAction>(), tracker.setTunnelUp(true))
    }

    @Test
    fun updateWithTunnelDownWaitsForIt() {
        tracker.setTunnelUp(false)
        assertEquals(emptyList<SignInAction>(), tracker.update("a", LOGIN))
        assertEquals(listOf(Post("a", LOGIN)), tracker.setTunnelUp(true))
    }

    @Test
    fun tunnelDownCancelsPosted() {
        tracker.update("a", LOGIN)
        assertEquals(listOf(Cancel("a")), tracker.setTunnelUp(false))
    }

    @Test
    fun updateAfterGracePostsAtOnce() {
        tracker.setForeground(true)
        tracker.setForeground(false)
        tracker.graceOver()
        assertEquals(listOf(Post("a", LOGIN)), tracker.update("a", LOGIN))
    }

    @Test
    fun clearedWhileForegroundIsNeverPosted() {
        tracker.setForeground(true)
        tracker.update("a", LOGIN)
        assertEquals(emptyList<SignInAction>(), tracker.update("a", null))
        tracker.setForeground(false)
        assertEquals(emptyList<SignInAction>(), tracker.graceOver())
    }

    @Test
    fun postedOneCancelsInForeground() {
        tracker.update("a", LOGIN)
        tracker.setForeground(true)
        assertEquals(listOf(Cancel("a")), tracker.update("a", null))
    }

    @Test
    fun promptChangeInForegroundWaits() {
        tracker.update("a", TOTP_SETUP)
        tracker.setForeground(true)
        assertEquals(emptyList<SignInAction>(), tracker.update("a", TOTP_CODE))
        tracker.setForeground(false)
        assertEquals(listOf(Post("a", TOTP_CODE)), tracker.graceOver())
    }

    @Test
    fun backgroundDoesNotRepostWhatIsUp() {
        tracker.update("a", LOGIN)
        tracker.setForeground(true)
        tracker.setForeground(false)
        assertEquals(emptyList<SignInAction>(), tracker.graceOver())
    }

    @Test
    fun removeCancelsPosted() {
        tracker.update("a", LOGIN)
        assertEquals(listOf(Cancel("a")), tracker.remove("a"))
        assertEquals(emptyList<SignInAction>(), tracker.remove("b"))
    }

    @Test
    fun removeForgetsPending() {
        tracker.setForeground(true)
        tracker.update("a", LOGIN)
        assertEquals(emptyList<SignInAction>(), tracker.remove("a"))
        tracker.setForeground(false)
        assertEquals(emptyList<SignInAction>(), tracker.graceOver())
    }

    @Test
    fun twoIdentitiesPostSeparately() {
        tracker.setForeground(true)
        tracker.update("a", LOGIN)
        tracker.update("b", TOTP_CODE)
        tracker.setForeground(false)
        assertEquals(setOf(Post("a", LOGIN), Post("b", TOTP_CODE)), tracker.graceOver().toSet())
    }

    @Test
    fun droppedPostIsRetriedOnNextBackground() {
        tracker.update("a", LOGIN)
        tracker.dropped("a")
        tracker.setForeground(true)
        tracker.setForeground(false)
        assertEquals(listOf(Post("a", LOGIN)), tracker.graceOver())
    }

    @Test
    fun authStatesMapToPrompts() {
        assertEquals(LOGIN, Identity.AuthJWT(emptyList()).signInPrompt())
        assertEquals(TOTP_CODE, Identity.AuthTOTP.signInPrompt())
        assertEquals(TOTP_SETUP, Identity.EnrollTOTP.signInPrompt())
        assertNull(Identity.Authenticated.signInPrompt())
        assertNull(Identity.AuthNone.signInPrompt())
    }
}
