/*
 * Copyright (c) 2025 NetFoundry. All rights reserved.
 */

package org.openziti.mobile.model

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asLiveData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.openziti.tunnel.ConfigEvent
import org.openziti.tunnel.ContextEvent
import org.openziti.tunnel.EnrollMode
import org.openziti.tunnel.Event
import org.openziti.tunnel.ExtAuthResult
import org.openziti.tunnel.ExtJWTEvent
import org.openziti.tunnel.JwtSigner
import org.openziti.tunnel.MFAEvent
import org.openziti.tunnel.MFAStatusEvent
import org.openziti.tunnel.MfaEnrollment
import org.openziti.tunnel.MfaOperation
import org.openziti.tunnel.MfaRecoveryCodes
import org.openziti.tunnel.RouterEvent
import org.openziti.tunnel.RouterStatus
import org.openziti.tunnel.Service
import org.openziti.tunnel.ServiceEvent
import org.openziti.tunnel.ZitiConfig
import java.net.URI
import java.time.Clock.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import timber.log.Timber as Log

class Identity(
    val id: String,
    var cfg: ZitiConfig,
    private val tunnel: TunnelModel,
    enable: Boolean = true
): ViewModel() {
    val Context.prefs: DataStore<Preferences> by preferencesDataStore(id)

    /** [canManageTotp]: the identity has a session to manage TOTP with, a full one or the partial one of a pending TOTP login */
    sealed class AuthState(val label: String, val canManageTotp: Boolean = false)
    data object AuthNone: AuthState("Initial")
    data object Authenticated: AuthState("Authenticated", canManageTotp = true)
    data class AuthJWT(val providers: List<JwtSigner>): AuthState("Login with JWT")
    /** the auth policy requires a TOTP authenticator to be set up before login can complete */
    data object EnrollTOTP: AuthState("Set up TOTP", canManageTotp = true)
    /** login needs a TOTP code */
    data object AuthTOTP: AuthState("Enter TOTP code", canManageTotp = true)

    val zitiID: String =
        with(URI(id)){
            userInfo ?: path?.removePrefix("/")
        } ?: id

    internal var lastRefresh = systemUTC().instant()
    private val authState = MutableStateFlow<AuthState>(AuthNone)
    fun authState() = authState.asLiveData()
    fun authStates(): StateFlow<AuthState> = authState

    // set while the identity was added without credentials and has not logged in yet:
    // the first external login is what enrolls it
    private val pendingEnroll = AtomicBoolean(tunnel.isEnrollPending(id))
    fun enrollPending() = pendingEnroll.get()
    internal fun hasCredentials() = cfg.id.cert != null || cfg.id.key != null

    fun name(): LiveData<String> = name
    internal val name = MutableLiveData(id)

    fun status(): LiveData<String> = status
    internal val status = MutableLiveData("Loading")

    private val controllers = MutableLiveData(cfg.controllers.toList())
    fun controllers() = controllers

    private val routers = mutableMapOf<String, RouterEvent>()
    private val rtData = MutableLiveData<Map<String, RouterEvent>>(routers)
    fun routers(): LiveData<Map<String, RouterEvent>> = rtData

    private val enabled = MutableLiveData(enable)
    fun enabled(): LiveData<Boolean> = enabled

    private val serviceMap = mutableMapOf<String, Service>()
    private val services = MutableLiveData<List<Service>>()
    fun services(): LiveData<List<Service>> = services

    private val nameObserver = Observer { newName: String? ->
        if (newName.isNullOrBlank())
            return@Observer

        runBlocking {
            with(tunnel.context()) {
                val curr = prefs.data.first()[nameKey]
                if (curr != newName) {
                    prefs.edit {
                        it[nameKey] = newName
                    }
                }
            }
        }
    }

    internal fun start() {
        Log.i("starting id[$id]")
        runCatching {
            runBlocking(Dispatchers.Main) {
                tunnel.context().prefs.data.first().asMap()[nameKey]?.toString()?.let {
                    name.postValue(it)
                }
                name.observeForever(nameObserver)
            }
        }.onFailure {
            Log.w(it, "failed to read name from prefs")
        }
    }

    override fun onCleared() {
        Log.i("onCleared id[$id/${name().value}]")
        name.removeObserver(nameObserver)
        super.onCleared()
    }

    fun refresh() {
        if (status.value == "Active") {
            Log.d("identity[$id/${name().value}] starting refresh ")
            tunnel.refreshIdentity(id).thenAcceptAsync {
                Log.d("identity[$id/${name().value}] refresh completed")
                lastRefresh = systemUTC().instant()
            }.handleAsync { _, ex ->
                ex?.let {
                    Log.w(ex, "identity[$id/$name] refresh failed")
                }
                null
            }
        }
    }

    fun useJWTSigner(signer: String?, mode: EnrollMode? = null): CompletableFuture<ExtAuthResult> =
        tunnel.useJWTSigner(id, signer, mode)

    /** Starts an enrollment; until it is verified, asking again returns the same one, so a dismissed setup can resume. */
    fun enrollMFA(): CompletableFuture<MfaEnrollment> = tunnel.enableMFA(id)

    fun verifyMFA(code: String): CompletableFuture<Unit> = tunnel.verifyMFA(id, code)

    /** Whether the identity has a TOTP enrollment, as the tunnel library tracks it; null while that is not known. */
    fun mfaEnrolled(): CompletableFuture<Boolean?> = tunnel.mfaEnrolled(id)
        .exceptionally {
            Log.w(it, "identity[$id] could not tell whether TOTP is enrolled")
            null
        }

    /** Removes the enrollment with a current [code]; an empty one cancels an enrollment that was never verified. */
    fun removeMFA(code: String): CompletableFuture<Unit> = tunnel.removeMFA(id, code)

    fun submitMFA(code: String): CompletableFuture<Unit> = tunnel.submitMFA(id, code)

    fun recoveryCodes(code: String): CompletableFuture<MfaRecoveryCodes> =
        tunnel.getMFACodes(id, code)

    fun generateRecoveryCodes(code: String): CompletableFuture<MfaRecoveryCodes> =
        tunnel.generateMFACodes(id, code)

    fun setEnabled(on: Boolean) {
        Log.i("""${if (on) "enabling" else "disabling"}[$id/${name.value}]""")

        tunnel.enableIdentity(id, on).thenAccept {
            enabled.postValue(on)
            if (on) {
                status.postValue("Enabled")
            } else {
                authState.value = AuthNone
                status.postValue("Disabled")
            }
        }
    }

    fun delete() {
        setEnabled(false)
        tunnel.context().preferencesDataStoreFile(id).delete()
        // only a keychain: key has a keystore entry to remove, a PEM key lives in the config
        tunnel.deleteIdentity(id, cfg.id.key?.takeIf { it.startsWith("keychain:") }?.removePrefix("keychain:"))
    }

    private fun updateConfig(config: ZitiConfig) {
        cfg = config
        controllers.postValue(cfg.controllers.toList())
    }

    private fun processServiceUpdate(ev: ServiceEvent) {
        for (s in ev.removedServices) {
            serviceMap.remove(s.id)
        }

        for (s in ev.addedServices) {
            serviceMap[s.id] = s
        }

        services.postValue(serviceMap.values.toList())
    }

    fun processEvent(ev: Event) {
        Log.d("identity[$id/${name.value}] received event[$ev]")
        when (ev) {
            is ContextEvent -> {
                ev.name?.let {
                    name.postValue(it)
                }
                if (ev.status == "OK") {
                    status.postValue("Active")
                    authState.value = Authenticated
                    if (pendingEnroll.getAndSet(false)) {
                        tunnel.clearEnrollPending(id)
                    }
                } else {
                    status.postValue(ev.status)
                }

                if (ev.status == "ziti context is disabled") {
                    authState.value = AuthNone
                    routers.clear()
                    rtData.postValue(routers)
                }
            }

            is ServiceEvent -> processServiceUpdate(ev)

            is ConfigEvent -> {
                updateConfig(ev.config)
                val json = Json.encodeToString(ZitiConfig.serializer(), cfg)
                tunnel.identitiesDir.resolve(id).outputStream().use { out ->
                    out.write(json.toByteArray())
                }
            }

            is ExtJWTEvent -> {
                authState.value = AuthJWT(ev.providers)
            }

            is MFAEvent -> when (ev.operation) {
                MfaOperation.ENROLLMENT_REQUIRED -> authState.value = EnrollTOTP
                MfaOperation.AUTH_CHALLENGE -> authState.value = AuthTOTP
                else -> Log.i("identity[$id/${name.value}] ignoring MFA operation[${ev.operation}]")
            }

            is MFAStatusEvent -> {
                // a login prompt is done once its code is accepted: the SDK moves on with its own event
                // (another challenge, or ContextEvent OK). A failure leaves the prompt up so the code can be retried.
                // Enrolling or entering a code while there is no prompt, as when TOTP is set up from the details
                // screen of an authenticated identity, changes nothing: no event follows to set the state again.
                val prompt = when (ev.operation) {
                    MfaOperation.AUTH_STATUS -> AuthTOTP
                    MfaOperation.ENROLLMENT_VERIFICATION -> EnrollTOTP
                    else -> null
                }
                if (ev.success && prompt != null && authState.value == prompt) {
                    authState.value = AuthNone
                }
            }

            is RouterEvent -> {
                if (ev.status == RouterStatus.REMOVED) {
                    routers.remove(ev.name)
                } else {
                    routers[ev.name] = ev
                }
                rtData.postValue(routers)
            }
        }
    }

    companion object {
        private val nameKey = stringPreferencesKey("name")
    }
}