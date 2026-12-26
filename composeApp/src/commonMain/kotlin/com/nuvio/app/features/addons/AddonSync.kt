package com.nuvio.app.features.addons

import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.network.ServerConfigurationRepository
import com.nuvio.app.core.network.SupabaseProvider
import com.nuvio.app.core.sync.putSyncOriginClientId
import com.nuvio.app.features.profiles.ProfileRepository
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.Count
import io.github.jan.supabase.postgrest.query.Order
import io.github.jan.supabase.postgrest.rpc
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

@Serializable
internal data class AddonRow(
    val url: String,
    val name: String? = null,
    val enabled: Boolean = true,
    @SerialName("sort_order") val sortOrder: Int = 0,
) {
    @Transient val manifestUrl = ensureManifestSuffix(url)
}

/**
 * One local edit waiting to be merged into the latest server list.
 * Edits are replayed in order over whatever the server returns, so an
 * install/remove/toggle/move made on this device is never lost when the
 * account list changed elsewhere in the meantime. URLs here may carry
 * addon configuration, so they must never be logged.
 */
@Serializable
internal sealed interface AddonEdit {
    @Serializable
    data class Install(val url: String, val name: String) : AddonEdit

    @Serializable
    data class Remove(val url: String) : AddonEdit

    @Serializable
    data class SetEnabled(val url: String, val enabled: Boolean) : AddonEdit

    @Serializable
    data class Move(val url: String, val anchor: String, val after: Boolean) : AddonEdit
}

internal fun List<AddonRow>.applyEdits(edits: List<AddonEdit>): List<AddonRow> {
    if (edits.isEmpty()) return this
    val rows = toMutableList()
    for (edit in edits) {
        when (edit) {
            is AddonEdit.Install -> if (rows.none { it.manifestUrl == edit.url }) {
                rows.add(AddonRow(edit.url, edit.name))
            }
            is AddonEdit.Remove -> rows.removeAll { it.manifestUrl == edit.url }
            is AddonEdit.SetEnabled -> {
                val index = rows.indexOfFirst { it.manifestUrl == edit.url }
                if (index >= 0) rows[index] = rows[index].copy(enabled = edit.enabled)
            }
            is AddonEdit.Move -> {
                val from = rows.indexOfFirst { it.manifestUrl == edit.url }
                val anchor = rows.indexOfFirst { it.manifestUrl == edit.anchor }
                if (from < 0 || anchor < 0 || from == anchor) continue
                val moving = rows.removeAt(from)
                val position = if (from < anchor) anchor - 1 else anchor
                rows.add(if (edit.after) position + 1 else position, moving)
            }
        }
    }
    return rows
}

@Serializable
internal data class AddonAccount(val userId: String, val server: String)

internal fun shouldPushAddonsToServer(authState: AuthState): Boolean =
    authState is AuthState.Authenticated && !authState.isAnonymous && authState.userId.isNotBlank()

internal fun currentAddonAccount(): AddonAccount? {
    val authenticated = AuthRepository.state.value as? AuthState.Authenticated ?: return null
    if (!shouldPushAddonsToServer(authenticated)) return null
    return AddonAccount(authenticated.userId, ServerConfigurationRepository.active.value.backendUrl)
}

@Serializable
private data class PendingEdits(
    val account: AddonAccount,
    val edits: List<AddonEdit>,
    /**
     * True once this account/profile has completed a pull. It separates a
     * never-synced local list (migrated to an empty server list) from a list
     * that was emptied on another device (never resurrected from cache).
     */
    val syncedOnce: Boolean = false,
)

private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal class AddonSync(val profileId: Int, val account: AddonAccount?) {
    private var payloadOwned = true

    var pending: List<AddonEdit> = emptyList()
        private set

    var syncedOnce: Boolean = false
        private set

    init {
        loadPending()
    }

    private fun loadPending() {
        if (account == null) return
        val payload = AddonStorage.loadPendingEdits(profileId) ?: return
        val decoded = runCatching { json.decodeFromString<PendingEdits>(payload) }.getOrNull()
        if (decoded == null || decoded.account != account) {
            // Another account's edits stay untouched until this account edits.
            payloadOwned = decoded == null
            return
        }
        pending = decoded.edits
        syncedOnce = decoded.syncedOnce
    }

    fun enqueue(edit: AddonEdit) {
        pending = pending + edit
        save()
    }

    fun acknowledge(count: Int) {
        pending = pending.drop(count)
        save()
    }

    fun markSynced() {
        if (syncedOnce || !payloadOwned) return
        syncedOnce = true
        save()
    }

    private fun save() {
        if (account == null) return
        payloadOwned = true
        val payload = if (pending.isEmpty() && !syncedOnce) {
            null
        } else {
            json.encodeToString(PendingEdits(account, pending, syncedOnce))
        }
        AddonStorage.savePendingEdits(profileId, payload)
    }

    suspend fun pull(): List<AddonRow> {
        val response = SupabaseProvider.client.postgrest.from("addons").select {
            filter { eq("profile_id", profileId) }
            order("sort_order", Order.ASCENDING)
            count(Count.EXACT)
        }
        val rows = response.decodeList<AddonRow>()
        response.countOrNull()?.let { total ->
            check(total == rows.size.toLong()) { "Incomplete add-on list for profile $profileId" }
        }
        return rows
    }

    suspend fun push(rows: List<AddonRow>): Boolean {
        val ordered = rows.mapIndexed { index, row -> row.copy(sortOrder = index) }
        val params = buildJsonObject {
            put("p_profile_id", profileId)
            put("p_addons", json.encodeToJsonElement(ordered))
            putSyncOriginClientId()
        }
        if (account == null || account != currentAddonAccount() || ProfileRepository.activeProfileId != profileId) {
            return false
        }
        SupabaseProvider.client.postgrest.rpc("sync_push_addons", params)
        return true
    }
}
