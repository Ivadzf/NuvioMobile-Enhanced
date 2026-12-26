package com.nuvio.app.features.addons

import co.touchlab.kermit.Logger
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.features.profiles.ProfileRepository
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString
import kotlin.time.TimeSource

private const val ADDON_PUSH_DEBOUNCE_MS = 500L

object AddonRepository {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val log = Logger.withTag("AddonRepository")
    private val stateLock = SynchronizedObject()
    private val syncMutex = Mutex()
    private val _uiState = MutableStateFlow(AddonsUiState())
    val uiState: StateFlow<AddonsUiState> = _uiState.asStateFlow()

    private var initialized = false
    private var sync = AddonSync(1, null)
    private val activeRefreshJobs = AddonRefreshJobs()
    private var pushJob: Job? = null

    fun initialize() = synchronized(stateLock) {
        loadLocalAddons()
    }

    private fun loadLocalAddons() {
        val profileId = resolveEffectiveProfileId(ProfileRepository.activeProfileId)
        selectSync(profileId)
        if (initialized) return
        AddonHealthRepository.load(profileId)
        val storedUrls = dedupeManifestUrls(AddonStorage.loadInstalledAddonUrls(profileId))
        val enabled = AddonStorage.loadAddonEnabledStates(profileId)
            .mapKeys { (url, _) -> ensureManifestSuffix(url) }
        log.d { "initialize() — local addon count: ${storedUrls.size} for profile $profileId" }
        InAppLogger.info("Addons/Repository", "initialize profile=$profileId localAddons=${storedUrls.size}")
        applyRows(storedUrls.map { AddonRow(it, enabled = enabled[it] ?: true) })
    }

    fun onProfileChanged(profileId: Int) = synchronized(stateLock) {
        val effectiveProfileId = resolveEffectiveProfileId(profileId)
        if (effectiveProfileId != sync.profileId) {
            InAppLogger.info(
                "Addons/Repository",
                "profile changed requested=$profileId effective=$effectiveProfileId previous=${sync.profileId}",
            )
        }
        selectSync(effectiveProfileId)
    }

    fun clearLocalState() = synchronized(stateLock) {
        InAppLogger.info("Addons/Repository", "clear local in-memory state")
        reset(AddonSync(1, null))
    }

    private fun reset(target: AddonSync) {
        scope.coroutineContext.cancelChildren()
        pushJob = null
        activeRefreshJobs.cancelAll()
        sync = target
        initialized = false
        AddonHealthRepository.clearInMemory()
        _uiState.value = AddonsUiState()
        _pendingTrackingConsent.value = null
    }

    private fun selectSync(profileId: Int) {
        val account = currentAddonAccount()
        if (sync.profileId != profileId || sync.account != account) {
            reset(AddonSync(profileId, account))
        }
    }

    private fun isCurrent(target: AddonSync): Boolean =
        target === sync && target.account == currentAddonAccount() &&
            target.profileId == resolveEffectiveProfileId(ProfileRepository.activeProfileId)

    suspend fun pullFromServer(profileId: Int) {
        val target = synchronized(stateLock) {
            if (profileId != ProfileRepository.activeProfileId) return
            loadLocalAddons()
            sync
        }
        try {
            syncAddons(target, pendingOnly = false)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.e(error) { "pullFromServer() — FAILED for profile ${target.profileId}" }
            InAppLogger.error(
                "Addons/Repository",
                "pullFromServer failed profile=${target.profileId}: ${InAppLogger.throwableSummary(error)}",
            )
        }
    }

    private suspend fun syncAddons(target: AddonSync, pendingOnly: Boolean): Unit = syncMutex.withLock {
        synchronized(stateLock) {
            if (!isCurrent(target) || (pendingOnly && target.pending.isEmpty())) return
        }
        val remote = target.pull()
        currentCoroutineContext().ensureActive()
        val (rows, count, seeded) = synchronized(stateLock) {
            if (!isCurrent(target)) return
            val edits = target.pending
            val localRows = localAddonRows()
            // A never-synced local list migrates into an empty server list.
            // Once synced, an empty server list wins: addons removed on
            // another device are not resurrected from the local cache.
            val seeding = remote.isEmpty() && edits.isEmpty() && !target.syncedOnce &&
                localRows.isNotEmpty()
            val merged = if (seeding) localRows else remote.applyEdits(edits)
            applyRows(merged)
            persist()
            InAppLogger.info(
                "Addons/Repository",
                "sync profile=${target.profileId} serverRows=${remote.size} " +
                    "pendingEdits=${edits.size} merged=${merged.size} seeded=$seeding",
            )
            if (!seeding) target.markSynced()
            if (isUsingPrimaryAddonsFromSecondaryProfile()) return
            if (edits.isEmpty() && !seeding) return
            if (merged == remote) {
                target.acknowledge(edits.size)
                return
            }
            Triple(merged, edits.size, seeding)
        }

        currentCoroutineContext().ensureActive()
        if (!target.push(rows)) return
        synchronized(stateLock) {
            if (isCurrent(target)) {
                target.acknowledge(count)
                if (seeded) target.markSynced()
            }
        }
    }

    private fun localAddonRows(): List<AddonRow> =
        _uiState.value.addons.distinctBy { it.manifestUrl }.map { addon ->
            AddonRow(
                url = addon.manifestUrl,
                name = addon.userSetName?.takeIf { it.isNotBlank() } ?: addon.manifest?.name ?: "",
                enabled = addon.enabled,
            )
        }

    private fun applyRows(rows: List<AddonRow>) {
        val unique = rows.distinctBy(AddonRow::manifestUrl)
        _uiState.update { current ->
            val existing = current.addons.associateBy(ManagedAddon::manifestUrl)
            val addons = unique.map { row ->
                val manifest = existing[row.manifestUrl]?.manifest
                ManagedAddon(
                    manifestUrl = row.manifestUrl,
                    manifest = manifest,
                    userSetName = row.name?.takeIf { it.isNotBlank() },
                    enabled = row.enabled,
                    isRefreshing = row.enabled && manifest == null,
                )
            }
            AddonsUiState(addons)
        }
        initialized = true
        _uiState.value.addons.filter { it.enabled && it.manifest == null }.forEach {
            refreshAddon(it.manifestUrl)
        }
    }

    suspend fun awaitManifestsLoaded() {
        if (_uiState.value.addons.isEmpty()) return
        uiState.first { state ->
            state.addons.isEmpty() ||
                state.addons.any { it.manifest != null } ||
                state.addons.none { it.isRefreshing }
        }
    }

    private val _pendingTrackingConsent = MutableStateFlow<AddonManifest?>(null)
    val pendingTrackingConsent: StateFlow<AddonManifest?> = _pendingTrackingConsent.asStateFlow()

    fun requestTrackingConsent(manifest: AddonManifest) {
        _pendingTrackingConsent.value = manifest
    }

    fun dismissTrackingConsent() {
        _pendingTrackingConsent.value = null
    }

    suspend fun installWithTrackingConsent(manifest: AddonManifest): AddAddonResult {
        _pendingTrackingConsent.value = null
        val target = synchronized(stateLock) {
            loadLocalAddons()
            sync
        }
        return installManifest(target, manifest)
    }

    suspend fun addAddon(rawUrl: String): AddAddonResult {
        val target = synchronized(stateLock) {
            loadLocalAddons()
            sync
        }
        if (isUsingPrimaryAddonsFromSecondaryProfile()) {
            InAppLogger.warn("Addons/Repository", "addAddon blocked because active profile uses primary addons")
            return AddAddonResult.Error(getString(Res.string.profile_primary_addons_required))
        }
        InAppLogger.info("Addons/Repository", "addAddon rawUrl=${InAppLogger.redactUrl(rawUrl)}")
        val manifestUrl = try {
            normalizeManifestUrl(rawUrl)
        } catch (error: IllegalArgumentException) {
            InAppLogger.warn(
                "Addons/Repository",
                "addAddon invalid url=${InAppLogger.redactUrl(rawUrl)} error=${error.message.orEmpty()}",
            )
            return AddAddonResult.Error(error.message ?: getString(Res.string.addon_invalid_url))
        }
        InAppLogger.debug("Addons/Repository", "addAddon normalized=${InAppLogger.redactUrl(manifestUrl)}")

        if (_uiState.value.addons.any { it.manifestUrl == manifestUrl }) {
            InAppLogger.warn("Addons/Repository", "addAddon duplicate url=${InAppLogger.redactUrl(manifestUrl)}")
            return AddAddonResult.Error(getString(Res.string.addon_already_installed))
        }

        val manifestStartedAt = TimeSource.Monotonic.markNow()
        var manifestFailureRecorded = false
        val manifest = try {
            withContext(Dispatchers.Default) {
                InAppLogger.info("Addons/Manifest", "GET ${InAppLogger.redactUrl(manifestUrl)} reason=add")
                val payload = fetchAddonResponseText(manifestUrl)
                InAppLogger.info("Addons/Manifest", "GET ${InAppLogger.redactUrl(manifestUrl)} ok chars=${payload.length} reason=add")
                try {
                    AddonManifestParser.parse(
                        manifestUrl = manifestUrl,
                        payload = payload,
                    )
                } catch (parseError: Throwable) {
                    manifestFailureRecorded = true
                    AddonHealthRepository.recordFailure(
                        manifestUrl = manifestUrl,
                        kind = AddonHealthKind.MANIFEST,
                        error = parseError,
                        outcome = AddonHealthOutcome.INVALID,
                        responseMs = manifestStartedAt.elapsedNow().inWholeMilliseconds,
                    )
                    throw parseError
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (!manifestFailureRecorded) {
                AddonHealthRepository.recordFailure(
                    manifestUrl = manifestUrl,
                    kind = AddonHealthKind.MANIFEST,
                    error = error,
                    responseMs = manifestStartedAt.elapsedNow().inWholeMilliseconds,
                )
            }
            InAppLogger.error("Addons/Manifest", "GET ${InAppLogger.redactUrl(manifestUrl)} failed reason=add: ${InAppLogger.throwableSummary(error)}")
            return AddAddonResult.Error(error.message ?: getString(Res.string.addon_load_manifest_failed))
        }

        if (manifest.isTrackingAddon) {
            return AddAddonResult.TrackingConsentRequired(manifest)
        }
        return installManifest(target, manifest)
    }

    private suspend fun installManifest(target: AddonSync, manifest: AddonManifest): AddAddonResult {
        val url = manifest.transportUrl
        val error = synchronized(stateLock) {
            when {
                !isCurrent(target) -> Res.string.addon_load_manifest_failed
                isUsingPrimaryAddonsFromSecondaryProfile() -> Res.string.profile_primary_addons_required
                _uiState.value.addons.any { it.manifestUrl == url } -> Res.string.addon_already_installed
                else -> {
                    AddonHealthRepository.recordSuccess(url, AddonHealthKind.MANIFEST)
                    _uiState.update { it.copy(addons = it.addons + ManagedAddon(url, manifest)) }
                    edited(AddonEdit.Install(url, manifest.name))
                    InAppLogger.info(
                        "Addons/Repository",
                        "addAddon success name=${manifest.name} url=${InAppLogger.redactUrl(url)}",
                    )
                    return AddAddonResult.Success(manifest)
                }
            }
        }
        return AddAddonResult.Error(getString(error))
    }

    fun removeAddon(manifestUrl: String): Unit = synchronized(stateLock) {
        loadLocalAddons()
        if (!canEdit() || _uiState.value.addons.none { it.manifestUrl == manifestUrl }) {
            InAppLogger.warn(
                "Addons/Repository",
                "removeAddon ignored url=${InAppLogger.redactUrl(manifestUrl)}",
            )
            return
        }
        _uiState.update { state ->
            state.copy(addons = state.addons.filterNot { it.manifestUrl == manifestUrl })
        }
        InAppLogger.info("Addons/Repository", "removeAddon url=${InAppLogger.redactUrl(manifestUrl)}")
        AddonHealthRepository.remove(manifestUrl)
        edited(AddonEdit.Remove(manifestUrl))
    }

    fun moveAddon(fromIndex: Int, toIndex: Int): Boolean = synchronized(stateLock) {
        loadLocalAddons()
        val addons = _uiState.value.addons
        if (!canEdit() || fromIndex !in addons.indices || toIndex !in addons.indices || fromIndex == toIndex) {
            InAppLogger.debug(
                "Addons/Repository",
                "moveAddon ignored from=$fromIndex to=$toIndex count=${addons.size}",
            )
            return false
        }
        val move = AddonEdit.Move(addons[fromIndex].manifestUrl, addons[toIndex].manifestUrl, fromIndex < toIndex)
        _uiState.update { state ->
            val reordered = state.addons.toMutableList()
            reordered.add(toIndex, reordered.removeAt(fromIndex))
            state.copy(addons = reordered)
        }
        edited(move)
        true
    }

    fun setAddonEnabled(manifestUrl: String, enabled: Boolean): Unit = synchronized(stateLock) {
        loadLocalAddons()
        if (!canEdit()) {
            InAppLogger.warn(
                "Addons/Repository",
                "setAddonEnabled blocked url=${InAppLogger.redactUrl(manifestUrl)}",
            )
            return
        }
        val existing = _uiState.value.addons.firstOrNull { it.manifestUrl == manifestUrl } ?: return
        if (existing.enabled == enabled) return
        _uiState.update { state ->
            state.copy(addons = state.addons.map {
                if (it.manifestUrl == manifestUrl) it.copy(enabled = enabled) else it
            })
        }
        InAppLogger.info(
            "Addons/Repository",
            "setAddonEnabled enabled=$enabled url=${InAppLogger.redactUrl(manifestUrl)}",
        )
        edited(AddonEdit.SetEnabled(manifestUrl, enabled))
        if (enabled && existing.manifest == null && !existing.isRefreshing) {
            // Ligar o addon e acao manual: fura a janela de backoff.
            refreshAddon(manifestUrl, forceRefresh = true)
        }
    }

    private fun canEdit(): Boolean = isCurrent(sync) && !isUsingPrimaryAddonsFromSecondaryProfile()

    fun refreshAll() {
        val enabledAddons = _uiState.value.addons.filter { it.enabled }.distinctBy { it.manifestUrl }
        InAppLogger.info("Addons/Repository", "refreshAll enabledCount=${enabledAddons.size}")
        enabledAddons.forEach { addon ->
            refreshAddon(
                manifestUrl = addon.manifestUrl,
                forceRefresh = true,
            )
        }
    }

    fun refreshAddon(
        manifestUrl: String,
        forceRefresh: Boolean = false,
    ) {
        if (forceRefresh) {
            // Acao manual ("testar agora"/atualizar): fura a janela.
            AddonHealthRepository.clearBackoff(manifestUrl)
        } else {
            // Manifest morto nao e re-tentado a cada abertura: erro
            // cacheado ate a janela de backoff passar.
            AddonHealthRepository.backoffFacet(manifestUrl, AddonHealthKind.MANIFEST)
                ?.let { facet ->
                    _uiState.update { current ->
                        current.copy(
                            addons = current.addons.map { addon ->
                                if (addon.manifestUrl == manifestUrl) {
                                    addon.copy(
                                        isRefreshing = false,
                                        errorMessage = facet.detail
                                            ?: facet.httpCode?.let { "HTTP $it" }
                                            ?: addon.errorMessage,
                                    )
                                } else {
                                    addon
                                }
                            },
                        )
                    }
                    return
                }
        }
        val refreshJob = scope.launch(start = CoroutineStart.LAZY) {
            val context = currentCoroutineContext()
            val job = context.job
            markRefreshing(manifestUrl, job)
            val startedAt = TimeSource.Monotonic.markNow()
            var parseFailure = false
            val result = runCatching {
                val payload = fetchAddonResponseText(
                    url = manifestUrl,
                    forceRefresh = forceRefresh,
                )
                try {
                    AddonManifestParser.parse(
                        manifestUrl = manifestUrl,
                        payload = payload,
                    )
                } catch (parseError: Throwable) {
                    parseFailure = true
                    throw parseError
                }
            }
            val responseMs = startedAt.elapsedNow().inWholeMilliseconds

            context.ensureActive()
            // Saude + log resumido: mesma falha repetida nao repete linha.
            val previousFacet = AddonHealthRepository.stateFor(manifestUrl)
                ?.facet(AddonHealthKind.MANIFEST)
            result.fold(
                onSuccess = {
                    AddonHealthRepository.recordSuccess(
                        manifestUrl = manifestUrl,
                        kind = AddonHealthKind.MANIFEST,
                        responseMs = responseMs,
                    )
                },
                onFailure = { error ->
                    if (error !is CancellationException) {
                        AddonHealthRepository.recordFailure(
                            manifestUrl = manifestUrl,
                            kind = AddonHealthKind.MANIFEST,
                            error = error,
                            outcome = if (parseFailure) AddonHealthOutcome.INVALID else null,
                            responseMs = responseMs,
                        )
                    }
                },
            )
            _uiState.update { current ->
                if (!activeRefreshJobs.isCurrent(manifestUrl, job)) return@update current
                current.copy(
                    addons = current.addons.map { addon ->
                        if (addon.manifestUrl != manifestUrl) {
                            addon
                        } else {
                            result.fold(
                                onSuccess = { manifest ->
                                    InAppLogger.info("Addons/Manifest", "refresh success name=${manifest.name} url=${InAppLogger.redactUrl(manifestUrl)}")
                                    addon.copy(
                                        manifest = manifest,
                                        isRefreshing = false,
                                        errorMessage = null,
                                    )
                                },
                                onFailure = { error ->
                                    val sameFailure = previousFacet?.isFailure == true &&
                                        previousFacet.httpCode == addonHealthHttpCode(error)
                                    if (!sameFailure) {
                                        InAppLogger.error("Addons/Manifest", "refresh failed url=${InAppLogger.redactUrl(manifestUrl)}: ${InAppLogger.throwableSummary(error)}")
                                    }
                                    addon.copy(
                                        isRefreshing = false,
                                        errorMessage = error.message ?: getString(Res.string.addon_load_manifest_failed),
                                    )
                                },
                            )
                        }
                    },
                )
            }
        }
        activeRefreshJobs.start(manifestUrl, refreshJob)
    }

    private fun edited(edit: AddonEdit) {
        persist()
        if (sync.account == null) return
        sync.enqueue(edit)
        schedulePush(sync)
    }

    internal fun retryPendingEdits(profileId: Int) = synchronized(stateLock) {
        if (profileId == sync.profileId && canEdit() && sync.pending.isNotEmpty() && pushJob == null) {
            schedulePush(sync)
        }
    }

    private fun schedulePush(target: AddonSync) {
        pushJob?.cancel()
        pushJob = scope.launch {
            delay(ADDON_PUSH_DEBOUNCE_MS)
            val job = currentCoroutineContext().job
            synchronized(stateLock) {
                if (pushJob !== job) return@launch
                pushJob = null
            }
            try {
                syncAddons(target, pendingOnly = true)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                log.e(error) { "Failed to sync add-on edits for profile ${target.profileId}" }
                InAppLogger.error(
                    "Addons/Repository",
                    "sync edits failed profile=${target.profileId}: ${InAppLogger.throwableSummary(error)}",
                )
            }
        }
    }

    private fun markRefreshing(manifestUrl: String, job: Job) {
        _uiState.update { current ->
            if (!activeRefreshJobs.isCurrent(manifestUrl, job)) return@update current
            current.copy(
                addons = current.addons.map { addon ->
                    if (addon.manifestUrl == manifestUrl) {
                        addon.copy(
                            isRefreshing = true,
                            errorMessage = null,
                        )
                    } else {
                        addon
                    }
                },
            )
        }
    }

    private fun persist() {
        val addons = _uiState.value.addons
        AddonStorage.saveInstalledAddonUrls(
            sync.profileId,
            dedupeManifestUrls(addons.map { it.manifestUrl }),
        )
        AddonStorage.saveAddonEnabledStates(
            sync.profileId,
            addons.associate { it.manifestUrl to it.enabled },
        )
    }

    private fun resolveEffectiveProfileId(profileId: Int): Int {
        val active = ProfileRepository.state.value.activeProfile
        return if (active != null && active.profileIndex != 1 && active.usesPrimaryAddons) 1 else profileId
    }

    private fun isUsingPrimaryAddonsFromSecondaryProfile(): Boolean {
        val active = ProfileRepository.state.value.activeProfile
        return active != null && active.profileIndex != 1 && active.usesPrimaryAddons
    }
}

internal class AddonRefreshJobs {
    private val active = MutableStateFlow<Map<String, Job>>(emptyMap())

    fun start(manifestUrl: String, job: Job) {
        val previous = active.getAndUpdate { jobs ->
            if (manifestUrl in jobs) jobs else jobs + (manifestUrl to job)
        }
        if (manifestUrl in previous) {
            job.cancel()
            return
        }

        job.invokeOnCompletion {
            active.update { jobs -> if (jobs[manifestUrl] === job) jobs - manifestUrl else jobs }
        }
        job.start()
    }

    fun isCurrent(manifestUrl: String, job: Job): Boolean = active.value[manifestUrl] === job

    fun cancelAll() {
        val previous = active.getAndUpdate { emptyMap() }
        previous.values.forEach(Job::cancel)
    }
}

private fun dedupeManifestUrls(urls: List<String>): List<String> =
    urls.map(::ensureManifestSuffix).distinct()

internal fun ensureManifestSuffix(url: String): String {
    val path = url.substringBefore("?").trimEnd('/')
    val query = url.substringAfter("?", "")
    val withSuffix = if (path.endsWith("/manifest.json")) path else "$path/manifest.json"
    return if (query.isEmpty()) withSuffix else "$withSuffix?$query"
}

private fun normalizeManifestUrl(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    require(trimmed.isNotEmpty()) { runBlocking { getString(Res.string.addons_error_enter_url) } }

    val normalizedScheme = when {
        trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
        trimmed.startsWith("stremio://") -> "https://${trimmed.removePrefix("stremio://")}"
        else -> "https://$trimmed"
    }

    val withoutFragment = normalizedScheme.substringBefore("#")
    val query = withoutFragment.substringAfter("?", "")
    val path = withoutFragment.substringBefore("?").trimEnd('/')
    val manifestPath = if (path.endsWith("/manifest.json")) {
        path
    } else {
        "$path/manifest.json"
    }

    return if (query.isEmpty()) manifestPath else "$manifestPath?$query"
}
