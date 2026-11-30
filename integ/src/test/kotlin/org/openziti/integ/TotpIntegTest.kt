/*
 * Copyright (c) 2026 NetFoundry. All rights reserved.
 */

package org.openziti.integ

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/**
 * TOTP enrollment, code submission and recovery codes, with identities on an auth policy that requires TOTP.
 * Needs a ziti CLI and one attached device/emulator: run through `./gradlew :integ:integrationTest`.
 */
@Tag("integration")
@ExtendWith(IntegExtension::class)
class TotpIntegTest {

    @Test
    fun enrollsTotpAndAuthenticates(env: IntegEnv) = run(env, "enrollsTotpAndAuthenticates", "totp-enroll")

    @Test
    fun submitsTotpCodeAtLogin(env: IntegEnv) = run(env, "submitsTotpCodeAtLogin", "totp-submit")

    @Test
    fun readsAndReplacesRecoveryCodes(env: IntegEnv) = run(env, "readsAndReplacesRecoveryCodes", "totp-recovery")

    @Test
    fun asksToEnrollAgainAfterRemovalWhenRequired(env: IntegEnv) =
        run(env, "asksToEnrollAgainAfterRemovalWhenRequired", "totp-reenroll")

    // policy = null: the default auth policy, which does not require TOTP, so enrolling is the identity's own choice
    @Test
    fun enrollsTotpWhenNotRequired(env: IntegEnv) = run(env, "enrollsTotpWhenNotRequired", "totp-optin", policy = null)

    @Test
    fun removesTotp(env: IntegEnv) = run(env, "removesTotp", "totp-remove", policy = null)

    @Test
    fun cancelsUnfinishedEnrollment(env: IntegEnv) = run(env, "cancelsUnfinishedEnrollment", "totp-cancel", policy = null)

    @Test
    fun resumesUnfinishedEnrollment(env: IntegEnv) = run(env, "resumesUnfinishedEnrollment", "totp-resume", policy = null)

    /** Every device test gets an identity of its own: an enrollment JWT is good once. */
    private fun run(env: IntegEnv, method: String, identity: String, policy: String? = Model.TOTP_POLICY) {
        env.device.clearPackage(TEST_PACKAGE)
        val jwt = env.model.newClientJwt(identity, policy)

        env.runner.runOrFail(
            "org.openziti.tunnel.integ.TotpTest",
            method,
            mapOf("jwt" to jwt, "service" to Model.SERVICE),
            env.outDir.resolve(identity),
        )
    }
}
