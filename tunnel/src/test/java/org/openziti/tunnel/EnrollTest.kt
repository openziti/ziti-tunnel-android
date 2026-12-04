/*
 * Copyright (c) 2025 NetFoundry. All rights reserved.
 */

package org.openziti.tunnel

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnrollTest {
    private val pem = "-----BEGIN PRIVATE KEY-----\nMIGHAgEAMBMGByqGSM49\n-----END PRIVATE KEY-----\n"

    private fun config(key: String?, cert: String? = null) = ZitiConfig(
        controller = "https://ctrl.example.com:1280",
        id = ZitiID(cert = cert, key = key, ca = "ca"),
    )

    @Test
    fun identifierFromKeychainKey() {
        val cfg = config("keychain:ziti://my-id@ctrl.example.com:1280", cert = "cert")
        assertEquals("my-id", cfg.identifier)
    }

    @Test
    fun identifierFromBootstrapConfig() {
        assertEquals("ctrl_example_com", config(null).identifier)
    }

    @Test
    fun identifierFromPemKeyMatchesBootstrapIdentifier() {
        // enroll-to-cert hands back an SDK generated key as PEM; the identity must keep its id
        assertEquals(config(null).identifier, config(pem, cert = "cert").identifier)
    }

    private fun encode(cmd: ExternalAuth) = Json.parseToJsonElement(cmd.toJson()) as JsonObject

    @Test
    fun externalAuthEncodesEnrollMode() {
        val json = encode(ExternalAuth("id", "idp", EnrollMode.CERT))
        assertEquals("cert", json["EnrollMode"]?.jsonPrimitive?.content)
        assertEquals("token", encode(ExternalAuth("id", "idp", EnrollMode.TOKEN))["EnrollMode"]?.jsonPrimitive?.content)
        assertEquals("none", encode(ExternalAuth("id", "idp", EnrollMode.NONE))["EnrollMode"]?.jsonPrimitive?.content)
    }

    @Test
    fun externalAuthWithoutModeOmitsEnrollMode() {
        val json = encode(ExternalAuth("id", "idp"))
        assertFalse(json.containsKey("EnrollMode"))
        assertEquals("idp", json["Provider"]?.jsonPrimitive?.content)
    }

    @Test
    fun extJwtEventCarriesEnrollFlags() {
        val ev = EventsJson.decodeFromString<Event>(
            """{"type":"ExtJWTEvent","identifier":"id","status":"login_with_ext_signer","providers":[
                {"name":"both","issuer":"https://idp","enrollToCertEnabled":true,"enrollToTokenEnabled":true},
                {"name":"plain","issuer":"https://other"}]}"""
        ) as ExtJWTEvent

        val (both, plain) = ev.providers
        assertTrue(both.canEnrollToCert)
        assertTrue(both.canEnrollToToken)
        assertFalse(plain.canEnrollToCert)
        assertFalse(plain.canEnrollToToken)
    }

    @Test
    fun enrollModesListsWhatTheSignerOffers() {
        assertEquals(listOf(EnrollMode.CERT, EnrollMode.TOKEN),
            JwtSigner("s", canEnrollToCert = true, canEnrollToToken = true).enrollModes)
        assertEquals(listOf(EnrollMode.CERT), JwtSigner("s", canEnrollToCert = true).enrollModes)
        assertEquals(listOf(EnrollMode.TOKEN), JwtSigner("s", canEnrollToToken = true).enrollModes)
        assertEquals(emptyList<EnrollMode>(), JwtSigner("s").enrollModes)
    }
}
