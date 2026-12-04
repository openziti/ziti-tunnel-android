/*
 * Copyright (c) 2025 NetFoundry. All rights reserved.
 */

package org.openziti.mobile.model

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import org.openziti.mobile.R
import org.openziti.tunnel.Dump
import org.openziti.tunnel.DumpResult
import org.openziti.tunnel.EnableMFA
import org.openziti.tunnel.Enroll
import org.openziti.tunnel.EnrollMode
import org.openziti.tunnel.Event
import org.openziti.tunnel.ExtAuthResult
import org.openziti.tunnel.ExternalAuth
import org.openziti.tunnel.GenerateMFACodes
import org.openziti.tunnel.GetMFACodes
import org.openziti.tunnel.Keychain
import org.openziti.tunnel.LoadIdentity
import org.openziti.tunnel.MfaEnrollment
import org.openziti.tunnel.MfaRecoveryCodes
import org.openziti.tunnel.OnOffCommand
import org.openziti.tunnel.RefreshIdentity
import org.openziti.tunnel.RemoveIdentity
import org.openziti.tunnel.RemoveMFA
import org.openziti.tunnel.ResultJson
import org.openziti.tunnel.SetUpstreamDNS
import org.openziti.tunnel.SubmitMFA
import org.openziti.tunnel.Tunnel
import org.openziti.tunnel.Upstream
import org.openziti.tunnel.VerifyMFA
import org.openziti.tunnel.ZitiConfig
import org.openziti.tunnel.ZitiID
import org.openziti.tunnel.toPEM
import java.io.File
import java.net.URI
import java.security.KeyStore.PrivateKeyEntry
import java.security.cert.X509Certificate
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CompletableFuture
import timber.log.Timber as Log

class TunnelModel(
    val tunnel: Tunnel,
    val context: () -> Context
): ViewModel() {
    val Context.prefs: DataStore<Preferences> by preferencesDataStore("tunnel")
    val identitiesDir: File = context().getDir("identities", Context.MODE_PRIVATE)

    val zitiDNS = context().prefs.data.map {
        it[NAMESERVER] ?: "100.64.0.2"
    }
    val zitiRange = context().prefs.data.map {
        it[RANGE] ?: "100.64.0.0/10"
    }

    fun setDNS(server: String?, range: String?) = runBlocking {
        context().prefs.edit { settings ->
            settings[NAMESERVER] = server ?: DEFAULT_DNS
            settings[RANGE] = range ?: DEFAULT_RANGE
        }
    }

    fun identities(): LiveData<List<Identity>> = identitiesData
    private val identitiesData = MutableLiveData<List<Identity>>()
    private val identities = mutableMapOf<String, Identity>()

    fun identity(id: String): Identity? = identities[id]

    init {
        runBlocking {
            val dns = zitiDNS.first()
            val range = zitiRange.first()
            Log.i("setting dns[$dns] and range[$range]")
            tunnel.setupDNS(dns, range)
            tunnel.start()
        }
        viewModelScope.launch {
            tunnel.events().collect { ev ->
                runCatching {
                    processEvent(ev)
                }.onFailure {
                    Log.e(it, "failed to process event[$ev]")
                }
            }
        }

        val configs = mutableMapOf<String, ZitiConfig>()

        val idFiles = identitiesDir.listFiles() ?: emptyArray()
        idFiles.forEach {
            Log.d("loading identity from file[$it]")
            val cfg = Json.decodeFromString<ZitiConfig>(it.readText())
            configs[cfg.identifier] = cfg
        }

        val loadedKeys = configs.mapNotNull { it.value.id.key?.removePrefix("keychain:") }

        val aliases = Keychain.store.aliases().toList().filter { !loadedKeys.contains(it) }

        for (alias in aliases) {
            loadConfigFromKeyStore(alias)?.let { cfg ->
                val uri = URI(alias)
                val id = uri.userInfo ?: uri.path.removePrefix("/")
                if (configs.containsKey(id)) {
                    // e.g. enroll-to-cert generated the key but never got the certificate
                    Log.w("keychain[$alias] belongs to identity[$id] that is already configured, skipping")
                    return@let
                }
                Log.i("migrating identity from keychain[$alias]")
                val json = Json.encodeToString(ZitiConfig.serializer(), cfg)
                identitiesDir.resolve(cfg.identifier).outputStream().use {
                    it.write(json.toByteArray())
                }
                configs[id] = cfg
            }
        }

        for (it in configs) {
            loadIdentity(it.key, it.value)
        }
    }

    private fun loadConfigFromKeyStore(alias: String): ZitiConfig? {
        if (!Keychain.store.containsAlias(alias)) return null
        if (!alias.startsWith("ziti://")) return null

        val entry = Keychain.store.getEntry(alias, null)
        if (entry !is PrivateKeyEntry) return null

        val uri = URI(alias)
        val ctrl = "https://${uri.host}:${uri.port}"
        val id = uri.userInfo ?: uri.path.removePrefix("/")

        val idCerts = Keychain.store.getCertificateChain(alias)
        val pem = idCerts.map { it as X509Certificate }
            .joinToString(transform = X509Certificate::toPEM, separator = "")
        val caCerts = Keychain.store.aliases().toList().filter { it.startsWith("ziti:$id/") }
            .map { Keychain.store.getCertificate(it) as X509Certificate}
            .joinToString(transform = X509Certificate::toPEM, separator = "")

        return ZitiConfig(
            controller = ctrl,
            controllers = listOf(ctrl),
            id = ZitiID(cert = pem, key = "keychain:${alias}", ca = caCerts)
        )
    }

    private fun disabledKey(id: String) = booleanPreferencesKey("$id.disabled")

    private fun loadIdentity(id: String, cfg: ZitiConfig) {
        val disabled = runBlocking {
            context().prefs.data.map {
                it[disabledKey(id)] ?: false
            }.first()
        }
        Log.i("loading identity[$id] disabled[$disabled]")
        val idModel = Identity(id, cfg, this, !disabled)
        identities[id] = idModel
        val cmd = LoadIdentity(id, cfg, disabled)
        tunnel.processCmd(cmd).handleAsync { json: JsonElement? , ex: Throwable? ->
            idModel.start()
            if (ex != null) {
                Log.w(ex, "failed to execute")
            } else  {
                identitiesData.postValue(identities.values.toList())
                Log.d("load result[$id]: $json")
            }
        }
    }

    private fun processEvent(ev: Event) {
        Log.d("received event[$ev]")

        identities[ev.identifier]?.processEvent(ev)
            ?: Log.w("no identity for event[$ev]")
    }

    fun setUpstreamDNS(servers: List<String>): CompletableFuture<Unit> {
        val cmd = SetUpstreamDNS(servers.map { Upstream(it) })
        return tunnel.processCmd(cmd).thenApply {  }
    }

    fun enroll(jwtOrUrl: String): CompletableFuture<ZitiConfig?>  {
        val cmd = if (jwtOrUrl.startsWith("https://"))
            Enroll(url = jwtOrUrl, useKeychain = false)
        else
            Enroll(jwt = jwtOrUrl, useKeychain = true)

        val future = tunnel.processCmd(cmd).thenApply {
            Json.decodeFromJsonElement<ZitiConfig>(it!!)
        }.thenApply { cfg ->
            // no credentials: the identity is created by logging in with an external signer
            val bootstrap = cfg.id.cert == null && cfg.id.key == null
            val existing = identities[cfg.identifier]

            // once enrolled the config holds the only copy of the identity credentials
            check(!bootstrap || existing == null || !existing.hasCredentials()) {
                context().getString(R.string.enroll_identity_exists, cfg.identifier)
            }

            setEnrollPending(cfg.identifier, bootstrap && (existing?.enrollPending() ?: true))

            // added again while its login is pending: the tunneler has it loaded (it would refuse the load)
            // and has already offered the signers to the existing identity, a new one would never see them
            if (bootstrap && existing != null) return@thenApply cfg

            val cfgJson = Json.encodeToString(ZitiConfig.serializer(), cfg)
            identitiesDir.resolve(cfg.identifier).outputStream().use {
                it.write(cfgJson.toByteArray())
            }

            loadIdentity(cfg.identifier, cfg)
            cfg
        }

        future.exceptionally {
            Log.e(it, "enrollment failed")
            null
        }
        return future
    }

    private fun enrollPendingKey(id: String) = booleanPreferencesKey("$id.enrollPending")

    internal fun isEnrollPending(id: String): Boolean = runBlocking {
        context().prefs.data.map { it[enrollPendingKey(id)] ?: false }.first()
    }

    private suspend fun editEnrollPending(id: String, pending: Boolean) {
        context().prefs.edit {
            if (pending) it[enrollPendingKey(id)] = true else it.remove(enrollPendingKey(id))
        }
    }

    // blocks: the identity created right after reads the flag back
    internal fun setEnrollPending(id: String, pending: Boolean) = runBlocking {
        editEnrollPending(id, pending)
    }

    /** For event handlers, which run on the main thread. */
    internal fun clearEnrollPending(id: String) {
        viewModelScope.launch(Dispatchers.IO) { editEnrollPending(id, false) }
    }

    fun dumpIdentity(id: String): CompletableFuture<String> =
        tunnel.processCmd(Dump(id)).thenApply { json ->
            json?.let { runCatching { DumpResult.from(it).dumps[id] }.getOrNull() }
                ?: json?.toString()
                ?: "no data"
        }

    internal fun refreshIdentity(id: String) =
        tunnel.processCmd(RefreshIdentity(id)).thenAccept{}

    internal fun useJWTSigner(id: String, signer: String?, mode: EnrollMode? = null) =
        tunnel.processCmd(ExternalAuth(id, signer, mode)).thenApply {
            Json.decodeFromJsonElement<ExtAuthResult>(it!!)
        }

    internal fun enableMFA(id: String): CompletableFuture<MfaEnrollment> =
        tunnel.processCmd(EnableMFA(id)).thenApply {
            ResultJson.decodeFromJsonElement<MfaEnrollment>(it!!)
        }

    internal fun mfaEnrolled(id: String): CompletableFuture<Boolean?> = tunnel.isMfaEnrolled(id)

    internal fun removeMFA(id: String, code: String): CompletableFuture<Unit> =
        tunnel.processCmd(RemoveMFA(id, code)).thenApply {}

    internal fun verifyMFA(id: String, code: String): CompletableFuture<Unit> =
        tunnel.processCmd(VerifyMFA(id, code)).thenApply {}

    internal fun submitMFA(id: String, code: String): CompletableFuture<Unit> =
        tunnel.processCmd(SubmitMFA(id, code)).thenApply {}

    internal fun getMFACodes(id: String, code: String): CompletableFuture<MfaRecoveryCodes> =
        tunnel.processCmd(GetMFACodes(id, code)).thenApply {
            ResultJson.decodeFromJsonElement<MfaRecoveryCodes>(it!!)
        }

    internal fun generateMFACodes(id: String, code: String): CompletableFuture<MfaRecoveryCodes> =
        tunnel.processCmd(GenerateMFACodes(id, code)).thenApply {
            ResultJson.decodeFromJsonElement<MfaRecoveryCodes>(it!!)
        }

    internal fun enableIdentity(id: String, on: Boolean): CompletableFuture<Unit> {
        if (identities.contains(id)) {
            val disabledKey = disabledKey(id)
            runBlocking {
                context().prefs.edit {
                    it[disabledKey] = !on
                }
            }
            return tunnel.processCmd(OnOffCommand(id, on)).thenApply {}
        }

        return CompletableFuture.completedFuture(Unit)
    }

    internal fun deleteIdentity(identifier: String, key: String?) {
        tunnel.processCmd(RemoveIdentity(identifier)).thenApply {
            identities.remove(identifier)
            identitiesData.postValue(identities.values.toList())

            val uri = URI(identifier)
            val id = uri.userInfo ?: uri.path.removePrefix("/")

            key?.let {
                runCatching { Keychain.store.deleteEntry(key) }
                    .onFailure { Log.w(it, "failed to remove keystore entry") }
            }

            // enroll-to-cert creates the key before the certificate: a pending or failed enrollment
            // leaves it behind with no keychain: reference in the config, and the startup migration
            // would turn it back into an identity
            Keychain.store.aliases().toList().filter { it.startsWith("ziti://$id@") }.forEach {
                runCatching { Keychain.store.deleteEntry(it) }
                    .onFailure { ex -> Log.w(ex, "failed to remove keystore entry[$it]") }
            }

            runCatching {
                identitiesDir.resolve(id).delete()
            }.onFailure {
                Log.w(it, "failed to remove config")
            }

            val caCerts = Keychain.store.aliases().toList().filter { it.startsWith("ziti:$id/") }
            caCerts.forEach {
                Keychain.store.runCatching {
                    deleteEntry(it)
                }
            }

            runBlocking {
                context().prefs.edit {
                    val prefKey = disabledKey(identifier)
                    if (it.contains(prefKey))
                        it.remove(prefKey)
                    it.remove(enrollPendingKey(identifier))
                }
            }
        }
    }

    fun refreshAll() {
        val now = Clock.systemUTC().instant()
        identities.values.filter {
            Duration.between(it.lastRefresh, now) > Duration.ofMinutes(60)
        }.forEach {
            refreshIdentity(it.id)
        }
    }

    companion object {
        val NAMESERVER = stringPreferencesKey("nameserver")
        val RANGE = stringPreferencesKey("range")

        const val DEFAULT_DNS = "100.64.0.2"
        const val DEFAULT_RANGE = "100.64.0.0/10"
    }
}