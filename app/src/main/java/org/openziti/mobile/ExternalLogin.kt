/*
 * Copyright (c) 2025 NetFoundry. All rights reserved.
 */

package org.openziti.mobile

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.browser.auth.AuthTabIntent
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import org.openziti.mobile.model.Identity
import org.openziti.tunnel.EnrollMode
import org.openziti.tunnel.JwtSigner

/**
 * Asks which provider to log in with and, while the [identity] still has to be enrolled, how it should be
 * created. A provider with a single enroll mode uses it, a provider with none just logs in.
 */
internal fun Context.chooseLogin(
    identity: Identity,
    providers: List<JwtSigner>,
    onCancel: () -> Unit = {},
    onChosen: (provider: String?, mode: EnrollMode?) -> Unit,
) {
    pickProvider(providers, onCancel) { signer ->
        val modes = if (identity.enrollPending()) signer?.enrollModes.orEmpty() else emptyList()
        when (modes.size) {
            0 -> onChosen(signer?.name, null)
            1 -> onChosen(signer?.name, modes.single())
            else -> pickEnrollMode(modes, onCancel) { onChosen(signer?.name, it) }
        }
    }
}

private fun Context.pickProvider(providers: List<JwtSigner>, onCancel: () -> Unit, onPicked: (JwtSigner?) -> Unit) {
    if (providers.size <= 1) {
        onPicked(providers.firstOrNull())
        return
    }

    AlertDialog.Builder(this)
        .setTitle(R.string.select_external_login)
        .setIcon(android.R.drawable.ic_dialog_dialer)
        .setNegativeButton(android.R.string.cancel) { _, _ -> onCancel() }
        .setOnCancelListener { onCancel() }
        .setItems(providers.map { it.name }.toTypedArray()) { _, which -> onPicked(providers[which]) }
        .show()
}

private fun Context.pickEnrollMode(modes: List<EnrollMode>, onCancel: () -> Unit, onPicked: (EnrollMode) -> Unit) {
    AlertDialog.Builder(this)
        .setTitle(R.string.enroll_mode_title)
        .setNegativeButton(android.R.string.cancel) { _, _ -> onCancel() }
        .setOnCancelListener { onCancel() }
        .setItems(modes.map { getString(it.label) }.toTypedArray()) { _, which -> onPicked(modes[which]) }
        .show()
}

@get:StringRes
private val EnrollMode.label: Int
    get() = when (this) {
        EnrollMode.CERT -> R.string.enroll_mode_cert
        EnrollMode.TOKEN -> R.string.enroll_mode_token
        EnrollMode.NONE -> R.string.ext_login
    }

/** Starts the external login in an auth tab, [launcher] gets the result; [onFailure] runs if it cannot be started. */
internal fun Identity.login(
    context: Context,
    launcher: ActivityResultLauncher<Intent>,
    provider: String?,
    mode: EnrollMode?,
    onFailure: () -> Unit = {},
) {
    val ui = ContextCompat.getMainExecutor(context)
    useJWTSigner(provider, mode).whenCompleteAsync({ auth, ex ->
        if (ex != null) {
            Toast.makeText(context, (ex.cause ?: ex).localizedMessage, Toast.LENGTH_LONG).show()
            onFailure()
        } else {
            AuthTabIntent.Builder().build().launch(launcher, auth.url.toUri(), "ziti+auth")
        }
    }, ui)
}

internal fun AuthTabIntent.AuthResult.message() = when (resultCode) {
    AuthTabIntent.RESULT_OK -> "Authentication completed"
    // ziti auth page closes on success
    AuthTabIntent.RESULT_CANCELED -> "Authentication completed"
    AuthTabIntent.RESULT_VERIFICATION_FAILED -> "Verification failed"
    AuthTabIntent.RESULT_VERIFICATION_TIMED_OUT -> "Verification timed out"
    else -> "Unknown result code: $resultCode"
}
