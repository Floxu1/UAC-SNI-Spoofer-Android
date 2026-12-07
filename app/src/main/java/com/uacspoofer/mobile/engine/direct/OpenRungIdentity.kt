// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow

internal data class OpenRungIdentityStatus(
    val present: Boolean = false,
    val fingerprint: String = "",
    val createdAt: Long = 0,
    val userId: String = "",
    val authenticatedAt: Long = 0,
    val tokenUntil: Long = 0,
    val leaseUntil: Long = 0,
    val relayCount: Int = 0,
    val countries: List<String> = emptyList(),
    val signer: String = "",
    val endpoint: String = "",
    val serverName: String = "",
)

/** Stores display metadata. Bearer tokens and relay credentials stay in the broker session. */
internal object OpenRungIdentity {
    private const val ALIAS = "uac.direct.openrung.identity.v1"
    val revision = MutableStateFlow(0L)
    @Volatile var generation = 0L
        private set
    private fun prefs(context: Context) = context.getSharedPreferences("openrung_identity_status", Context.MODE_PRIVATE)
    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun ensureCurrent(expected: Long) {
        if (generation != expected) throw IOException("OpenDirect identity was cleared")
    }

    @Synchronized fun key(context: Context, expected: Long): KeyStore.PrivateKeyEntry {
        ensureCurrent(expected)
        val store = keyStore()
        if (!store.containsAlias(ALIAS)) {
            KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply {
                initialize(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256).build())
            }.generateKeyPair()
            prefs(context).edit().clear().putLong("createdAt", System.currentTimeMillis()).apply()
            revision.value++
        }
        return store.getEntry(ALIAS, null) as KeyStore.PrivateKeyEntry
    }

    @Synchronized fun authenticated(context: Context, expected: Long, userId: String, tokenUntil: Long) {
        ensureCurrent(expected)
        prefs(context).edit().putString("userId", userId).putLong("authenticatedAt", System.currentTimeMillis())
            .putLong("tokenUntil", tokenUntil).apply()
        revision.value++
    }

    @Synchronized fun leased(context: Context, expected: Long, until: Long, relays: List<OpenRungRelay>, signer: String) {
        ensureCurrent(expected)
        prefs(context).edit().putLong("leaseUntil", until).putInt("relayCount", relays.size)
            .putStringSet("countries", relays.map { it.country }.filter(String::isNotEmpty).toSet())
            .putString("signer", signer).apply()
        revision.value++
    }

    @Synchronized fun selected(context: Context, expected: Long, relay: OpenRungRelay) {
        ensureCurrent(expected)
        prefs(context).edit().putString("endpoint", "${relay.address}:${relay.port}")
            .putString("serverName", relay.serverName).apply()
        revision.value++
    }

    @Synchronized fun read(context: Context): OpenRungIdentityStatus {
        val store = keyStore()
        val certificate = store.getCertificate(ALIAS) ?: return OpenRungIdentityStatus()
        val p = prefs(context)
        val hash = MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded)
        val fingerprint = hash.joinToString(":") { "%02X".format(it.toInt() and 255) }
        return OpenRungIdentityStatus(
            present = true,
            fingerprint = fingerprint,
            createdAt = p.getLong("createdAt", store.getCreationDate(ALIAS)?.time ?: 0),
            userId = p.getString("userId", "").orEmpty(),
            authenticatedAt = p.getLong("authenticatedAt", 0),
            tokenUntil = p.getLong("tokenUntil", 0),
            leaseUntil = p.getLong("leaseUntil", 0),
            relayCount = p.getInt("relayCount", 0),
            countries = p.getStringSet("countries", emptySet()).orEmpty().sorted(),
            signer = p.getString("signer", "").orEmpty(),
            endpoint = p.getString("endpoint", "").orEmpty(),
            serverName = p.getString("serverName", "").orEmpty(),
        )
    }

    @Synchronized fun clear(context: Context) {
        keyStore().deleteEntry(ALIAS)
        generation++
        prefs(context).edit().clear().apply()
        revision.value++
    }
}
