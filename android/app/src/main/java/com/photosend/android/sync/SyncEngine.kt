package com.photosend.android.sync

import com.photosend.android.media.MediaPairingEngine
import com.photosend.android.model.ClientDeviceIdStore
import com.photosend.android.model.DEFAULT_SELECTED_FOLDERS
import com.photosend.android.model.DayOneChoice
import com.photosend.android.model.EndpointResolver
import com.photosend.android.model.InMemoryClientDeviceIdStore
import com.photosend.android.model.InMemoryLocalBaselineStore
import com.photosend.android.model.InMemoryMediaProbeCache
import com.photosend.android.model.LocalBaselineEntry
import com.photosend.android.model.LocalBaselineException
import com.photosend.android.model.LocalBaselineStore
import com.photosend.android.model.MediaCandidate
import com.photosend.android.model.MediaFileRef
import com.photosend.android.model.MediaIndexEntry
import com.photosend.android.model.MediaProbeCache
import com.photosend.android.model.MediaProbeCacheEntry
import com.photosend.android.model.MediaScanner
import com.photosend.android.model.MotionPhotoProcessor
import com.photosend.android.model.SyncCoordinator
import com.photosend.android.model.SyncPhase
import com.photosend.android.model.SyncProgress
import com.photosend.android.model.SyncResult
import com.photosend.android.model.SyncSummary
import com.photosend.android.model.Target
import com.photosend.android.model.TargetRepository
import com.photosend.android.model.TokenStore
import com.photosend.android.model.UploadCheckpoint
import com.photosend.android.model.UploadCheckpointStore
import com.photosend.android.network.DisallowedHostException
import com.photosend.android.protocol.BaselineItem
import com.photosend.android.protocol.BaselineRequest
import com.photosend.android.protocol.CommitRequest
import com.photosend.android.protocol.CommitStatus
import com.photosend.android.protocol.ErrorCode
import com.photosend.android.protocol.FingerprintCheckRequest
import com.photosend.android.protocol.MediaType
import com.photosend.android.protocol.PairRequest
import com.photosend.android.protocol.ProtocolConstants
import com.photosend.android.protocol.ProtocolValidator
import com.photosend.android.protocol.ReceiverTransport
import com.photosend.android.protocol.TransportException
import com.photosend.android.protocol.UploadPart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Core PhotoSend v0.1 sync orchestration engine implementing [SyncCoordinator].
 *
 * Fully decoupled from OkHttp, Android UI, and ContentResolver so it runs identically
 * in production and in JVM unit tests backed by MockWebServer.
 */
class SyncEngine(
    private val targetRepository: TargetRepository,
    private val tokenStore: TokenStore,
    private val checkpointStore: UploadCheckpointStore,
    private val mediaScanner: MediaScanner,
    private val motionPhotoProcessor: MotionPhotoProcessor,
    private val transport: ReceiverTransport,
    private val endpointResolver: EndpointResolver,
    private val deviceNameProvider: () -> String,
    private val chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE_BYTES,
    private val clock: () -> Instant = { Instant.now() },
    private val uuidProvider: () -> String = { UUID.randomUUID().toString() },
    private val probeCache: MediaProbeCache = InMemoryMediaProbeCache(),
    private val localBaselineStore: LocalBaselineStore = InMemoryLocalBaselineStore(),
    private val clientDeviceIdStore: ClientDeviceIdStore = InMemoryClientDeviceIdStore(uuidProvider),
) : SyncCoordinator {

    init {
        require(chunkSizeBytes > 0) { "chunkSizeBytes must be positive, got $chunkSizeBytes" }
    }

    private val _progress = MutableStateFlow<Map<String, SyncProgress>>(emptyMap())
    override val progress: StateFlow<Map<String, SyncProgress>> = _progress.asStateFlow()

    private val pairMutex = Mutex()
    private val targetMutexes = ConcurrentHashMap<String, Mutex>()

    override suspend fun pair(rawPayloadJson: String, deviceName: String): Result<Target> = pairMutex.withLock {
        var targetId: String? = null
        var matchedExisting = false
        var previousToken: String? = null
        var tokenSaved = false

        suspend fun rollbackToken() {
            val savedTargetId = targetId ?: return
            if (!tokenSaved) return
            val tokenToRestore = previousToken
            withContext(NonCancellable) {
                runCatching {
                    if (matchedExisting && tokenToRestore != null) {
                        tokenStore.saveToken(savedTargetId, tokenToRestore)
                    } else {
                        tokenStore.deleteToken(savedTargetId)
                    }
                }
            }
        }

        try {
            val payload = ProtocolValidator.parsePairingPayload(rawPayloadJson)
            val tailscaleHost = payload.tailscaleHost.trim().ifEmpty { null }
            val clientDeviceId = clientDeviceIdStore.getOrCreateClientDeviceId()
            val probeTarget = Target(
                id = PAIR_PROBE_TARGET_ID,
                name = payload.name,
                lanHost = payload.lanHost,
                tailscaleHost = tailscaleHost,
                port = payload.port,
                deviceId = clientDeviceId,
            )
            val baseUrl = endpointResolver.resolveReachableBaseUrl(probeTarget)
            val effectiveDeviceName = deviceName.trim()
                .ifEmpty { deviceNameProvider().trim() }
                .ifEmpty { DEFAULT_DEVICE_NAME }
            val pairResponse = transport.pair(
                baseUrl = baseUrl,
                request = PairRequest(
                    pairingToken = payload.pairingToken,
                    deviceId = clientDeviceId,
                    deviceName = effectiveDeviceName,
                ),
            )
            val resolvedReceiverName = pairResponse.receiverName.ifBlank { payload.name }
            val existingTargets = targetRepository.listTargets()
            val matched = findMatchingTarget(
                existingTargets = existingTargets,
                payloadLanHost = payload.lanHost,
                payloadTailscaleHost = tailscaleHost,
                payloadPort = payload.port,
                payloadName = payload.name,
                resolvedReceiverName = resolvedReceiverName,
            )
            val resolvedTargetId = matched?.id ?: uuidProvider()
            targetId = resolvedTargetId
            matchedExisting = matched != null
            if (matched != null) {
                previousToken = tokenStore.getToken(resolvedTargetId)
            }

            tokenStore.saveToken(resolvedTargetId, pairResponse.deviceToken)
            tokenSaved = true

            val target = if (matched != null) {
                matched.copy(
                    name = resolvedReceiverName,
                    lanHost = payload.lanHost,
                    tailscaleHost = tailscaleHost,
                    port = payload.port,
                    deviceId = pairResponse.deviceId,
                    lastError = null,
                )
            } else {
                Target(
                    id = resolvedTargetId,
                    name = resolvedReceiverName,
                    lanHost = payload.lanHost,
                    tailscaleHost = tailscaleHost,
                    port = payload.port,
                    deviceId = pairResponse.deviceId,
                    dayOneModeCompleted = false,
                    selectedFolders = DEFAULT_SELECTED_FOLDERS,
                    stripMotionPhotoVideo = false,
                    skipRawDng = true,
                    backgroundSyncEnabled = false,
                )
            }
            targetRepository.upsertTarget(target)
            Result.success(target)
        } catch (e: CancellationException) {
            rollbackToken()
            throw e
        } catch (e: Exception) {
            rollbackToken()
            Result.failure(e)
        }
    }

    override suspend fun applyDayOneChoice(
        targetId: String,
        choice: DayOneChoice,
        selectedFolders: Set<String>?,
    ): SyncResult {
        val mutex = mutexFor(targetId)
        if (!mutex.tryLock()) {
            return SyncResult.Failure("Sync already in progress for target")
        }
        return try {
            val target = targetRepository.getTarget(targetId)
                ?: return SyncResult.Failure("Target not found")
            val effectiveFolders = if (selectedFolders != null) {
                val normalized = selectedFolders
                    .map(MediaPairingEngine::normalizeRelativeFolder)
                    .filter { it.isNotEmpty() }
                    .toSet()
                if (normalized.isEmpty()) {
                    return SyncResult.Failure("请至少勾选 1 个同步目录")
                }
                normalized
            } else {
                target.selectedFolders
            }
            when (choice) {
                DayOneChoice.NEW_ONLY -> applyNewOnlyBaselineLocked(target, effectiveFolders)
                DayOneChoice.ALL_EXISTING -> {
                    targetRepository.updateTarget(targetId) {
                        it.copy(
                            selectedFolders = effectiveFolders,
                            dayOneModeCompleted = true,
                            lastError = null,
                        )
                    }
                    syncTargetLocked(targetId)
                }
            }
        } finally {
            mutex.unlock()
        }
    }

    override suspend fun enableFolderWithBaseline(
        targetId: String,
        relativeFolder: String,
    ): Result<Target> {
        val mutex = mutexFor(targetId)
        if (!mutex.tryLock()) {
            return Result.failure(IllegalStateException("Sync already in progress for target"))
        }
        return try {
            val target = targetRepository.getTarget(targetId)
                ?: return Result.failure(IllegalStateException("Target not found"))
            val normalizedFolder = MediaPairingEngine.normalizeRelativeFolder(relativeFolder)
            if (normalizedFolder.isEmpty()) {
                return Result.failure(IllegalArgumentException("Folder path must not be empty"))
            }
            if (!target.usesLocalBaseline) {
                return Result.failure(IllegalStateException("Target does not use a local baseline"))
            }

            val existingBaseline = loadValidatedBaselineLocked(target)
            val scanned = mediaScanner.scanIndex(setOf(normalizedFolder), skipRawDng = false)
            val merged = mergeUniqueBaselineEntries(existingBaseline, toUniqueBaselineEntries(scanned))
            localBaselineStore.save(targetId, merged)

            val updated = targetRepository.updateTarget(targetId) { current ->
                val updatedFolders = current.selectedFolders
                    .map(MediaPairingEngine::normalizeRelativeFolder)
                    .filter { it.isNotEmpty() }
                    .toSet() + normalizedFolder
                current.copy(
                    selectedFolders = updatedFolders,
                    baselineEntryCount = merged.size,
                    lastError = null,
                )
            } ?: return Result.failure(IllegalStateException("Target not found"))
            Result.success(updated)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = safeErrorMessage(e)
            recordTargetError(targetId, msg)
            Result.failure(e)
        } finally {
            mutex.unlock()
        }
    }

    override suspend fun syncTarget(targetId: String): SyncResult {
        val mutex = mutexFor(targetId)
        if (!mutex.tryLock()) {
            return SyncResult.Failure("Sync already in progress for target")
        }
        return try {
            syncTargetLocked(targetId)
        } finally {
            mutex.unlock()
        }
    }

    override suspend fun syncAllEligible(): Map<String, SyncResult> {
        val eligibleIds = targetRepository.targets.value
            .filter { it.dayOneModeCompleted }
            .map { it.id }
        val results = LinkedHashMap<String, SyncResult>(eligibleIds.size)
        for (targetId in eligibleIds) {
            results[targetId] = syncTarget(targetId)
        }
        return results
    }

    override suspend fun deleteTarget(targetId: String) {
        val mutex = mutexFor(targetId)
        mutex.withLock {
            targetRepository.deleteTarget(targetId)
            tokenStore.deleteToken(targetId)
            checkpointStore.clearForTarget(targetId)
            localBaselineStore.delete(targetId)
            _progress.update { it - targetId }
        }
    }

    private suspend fun applyNewOnlyBaselineLocked(
        target: Target,
        effectiveFolders: Set<String>,
    ): SyncResult {
        val targetId = target.id
        return try {
            setProgress(targetId, SyncPhase.SCANNING, message = "Scanning selected folders")
            // Snapshot ignores skipRawDng so existing .dng files never flood if the toggle changes later.
            val indexEntries = mediaScanner.scanIndex(effectiveFolders, skipRawDng = false)
            val baselineEntries = toUniqueBaselineEntries(indexEntries)

            setProgress(
                targetId = targetId,
                phase = SyncPhase.BASELINING,
                currentIndex = 0,
                totalCount = baselineEntries.size,
                message = "Saving local baseline",
            )
            // Persist atomically before marking Day-1 complete on Target.
            localBaselineStore.save(targetId, baselineEntries)

            val completedAt = formatNowRfc3339()
            targetRepository.updateTarget(targetId) {
                it.copy(
                    selectedFolders = effectiveFolders,
                    dayOneModeCompleted = true,
                    usesLocalBaseline = true,
                    baselineEntryCount = baselineEntries.size,
                    lastSyncAt = completedAt,
                    lastError = null,
                )
            }
            setProgress(
                targetId = targetId,
                phase = SyncPhase.COMPLETED,
                currentIndex = baselineEntries.size,
                totalCount = baselineEntries.size,
                message = "Baseline completed",
            )
            SyncResult.Success(
                SyncSummary(
                    targetId = targetId,
                    scannedCount = indexEntries.size,
                    baselineRecordedCount = baselineEntries.size,
                    endpointUsed = null,
                    completedAt = completedAt,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = safeErrorMessage(e)
            recordTargetError(targetId, msg)
            setProgress(targetId, SyncPhase.FAILED, message = msg)
            SyncResult.Failure(msg, cause = e)
        }
    }

    private fun loadValidatedBaselineLocked(target: Target): List<LocalBaselineEntry> {
        val loaded = localBaselineStore.load(target.id)
        if (target.baselineEntryCount > 0) {
            if (loaded == null) {
                throw LocalBaselineException("Local baseline file is missing")
            }
            if (loaded.size < target.baselineEntryCount) {
                throw LocalBaselineException(
                    "Local baseline is incomplete: expected at least ${target.baselineEntryCount}, found ${loaded.size}",
                )
            }
            return loaded
        }
        return loaded ?: emptyList()
    }

    private fun toUniqueBaselineEntries(entries: List<MediaIndexEntry>): List<LocalBaselineEntry> {
        val result = ArrayList<LocalBaselineEntry>(entries.size)
        val seen = HashSet<LocalBaselineEntry>(entries.size)
        for (entry in entries) {
            if (entry.sizeBytes <= 0L) continue
            val normalized = LocalBaselineEntry(
                relativeFolder = MediaPairingEngine.normalizeRelativeFolder(entry.relativeFolder),
                displayName = entry.filename.trim(),
                uriString = entry.file.uriString.trim(),
                sizeBytes = entry.sizeBytes,
                dateModifiedSeconds = entry.dateModifiedSeconds.coerceAtLeast(0L),
            )
            if (seen.add(normalized)) {
                result.add(normalized)
            }
        }
        return result
    }

    private fun mergeUniqueBaselineEntries(
        existing: List<LocalBaselineEntry>,
        added: List<LocalBaselineEntry>,
    ): List<LocalBaselineEntry> {
        val result = ArrayList<LocalBaselineEntry>(existing.size + added.size)
        val seen = HashSet<LocalBaselineEntry>(existing.size + added.size)
        for (entry in existing) {
            val normalized = entry.copy(
                relativeFolder = MediaPairingEngine.normalizeRelativeFolder(entry.relativeFolder),
                displayName = entry.displayName.trim(),
                uriString = entry.uriString.trim(),
            )
            if (seen.add(normalized)) {
                result.add(normalized)
            }
        }
        for (entry in added) {
            val normalized = entry.copy(
                relativeFolder = MediaPairingEngine.normalizeRelativeFolder(entry.relativeFolder),
                displayName = entry.displayName.trim(),
                uriString = entry.uriString.trim(),
            )
            if (seen.add(normalized)) {
                result.add(normalized)
            }
        }
        return result
    }

    private suspend fun syncTargetLocked(targetId: String): SyncResult {
        val target = targetRepository.getTarget(targetId)
            ?: return SyncResult.Failure("Target not found")

        return try {
            val token = tokenStore.getToken(targetId)
            if (token.isNullOrEmpty()) {
                val msg = "Missing device token for target"
                recordTargetError(targetId, msg)
                setProgress(targetId, SyncPhase.FAILED, message = msg)
                return SyncResult.Failure(msg)
            }

            // Fail-Closed: validate local baseline before probing network or uploading anything.
            val localBaseline = if (target.usesLocalBaseline) {
                loadValidatedBaselineLocked(target)
            } else {
                null
            }

            setProgress(targetId, SyncPhase.PROBING, message = "Connecting to receiver")
            val baseUrl = endpointResolver.resolveReachableBaseUrl(target)

            setProgress(targetId, SyncPhase.SCANNING, message = "Scanning selected folders")
            val candidates = if (localBaseline != null) {
                val indexEntries = mediaScanner.scanIndex(target.selectedFolders, target.skipRawDng)
                val remaining = MediaPairingEngine.pruneWithLocalBaseline(indexEntries, localBaseline)
                if (remaining.isEmpty()) {
                    emptyList()
                } else {
                    mediaScanner.probeAndPair(remaining, target.selectedFolders, target.skipRawDng)
                }
            } else {
                mediaScanner.scanCandidates(target.selectedFolders, target.skipRawDng)
            }
            if (candidates.isEmpty()) {
                val completedAt = formatNowRfc3339()
                targetRepository.updateTarget(targetId) {
                    it.copy(lastSyncAt = completedAt, lastSyncedCount = 0, lastError = null)
                }
                setProgress(targetId, SyncPhase.COMPLETED, currentIndex = 0, totalCount = 0)
                return SyncResult.Success(
                    SyncSummary(
                        targetId = targetId,
                        scannedCount = 0,
                        endpointUsed = baseUrl,
                        completedAt = completedAt,
                    ),
                )
            }

            setProgress(
                targetId = targetId,
                phase = SyncPhase.CHECKING,
                currentIndex = 0,
                totalCount = candidates.size,
                message = "Checking receiver ledger",
            )

            val hashedCandidates = ArrayList<HashedCandidate>(candidates.size)
            val hashesToCheck = LinkedHashSet<String>(candidates.size)
            for (candidate in candidates) {
                val originalHash = getOrComputeSha256(candidate.primary)
                hashesToCheck.add(originalHash)
                val companionHash = if (
                    target.stripMotionPhotoVideo &&
                    candidate.mediaType == MediaType.LIVE_PHOTO_PAIR
                ) {
                    candidate.companion?.let { companion ->
                        getOrComputeSha256(companion).also { hashesToCheck.add(it) }
                    }
                } else {
                    null
                }
                hashedCandidates.add(HashedCandidate(candidate, originalHash, companionHash))
            }

            val missingHashes = LinkedHashSet<String>()
            for (batch in hashesToCheck.toList().chunked(ProtocolConstants.MAX_FINGERPRINT_BATCH_SIZE)) {
                val checkResp = transport.checkFingerprints(
                    baseUrl = baseUrl,
                    token = token,
                    request = FingerprintCheckRequest(batch),
                )
                missingHashes.addAll(checkResp.missing)
            }

            val seenMissing = HashSet<String>()
            val toUpload = ArrayList<HashedCandidate>()
            val confirmedPrimaryHashes = HashSet<String>()
            var duplicateCount = 0
            for (entry in hashedCandidates) {
                if (entry.originalSha256 in missingHashes) {
                    if (seenMissing.add(entry.originalSha256)) {
                        toUpload.add(entry)
                    } else {
                        duplicateCount++
                    }
                } else {
                    confirmedPrimaryHashes.add(entry.originalSha256)
                    duplicateCount++
                }
            }

            var uploadedCount = 0
            var completedUploadCount = 0
            var failedCount = 0
            var lastItemError: Exception? = null
            val effectiveDeviceName = deviceNameProvider().trim().ifEmpty { DEFAULT_DEVICE_NAME }

            toUpload.forEachIndexed { index, entry ->
                setProgress(
                    targetId = targetId,
                    phase = SyncPhase.UPLOADING,
                    currentIndex = index,
                    totalCount = toUpload.size,
                    currentFilename = entry.candidate.primary.filename,
                )
                try {
                    val status = uploadSingleCandidate(
                        target = target,
                        baseUrl = baseUrl,
                        token = token,
                        deviceName = effectiveDeviceName,
                        entry = entry,
                        itemIndex = index,
                        totalItems = toUpload.size,
                    )
                    confirmedPrimaryHashes.add(entry.originalSha256)
                    completedUploadCount++
                    when (status) {
                        CommitStatus.IMPORTED -> uploadedCount++
                        CommitStatus.DUPLICATE -> duplicateCount++
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DisallowedHostException) {
                    throw e
                } catch (e: TransportException) {
                    if (e.httpStatus == 401 || e.errorCode == ErrorCode.UNAUTHORIZED) {
                        throw e
                    }
                    failedCount++
                    lastItemError = e
                } catch (e: Exception) {
                    failedCount++
                    lastItemError = e
                }
            }

            if (target.stripMotionPhotoVideo) {
                val pendingCompanionBaselines = ArrayList<BaselineItem>()
                val seenPairs = HashSet<Pair<String, String>>()
                for (entry in hashedCandidates) {
                    val candidate = entry.candidate
                    val compHash = entry.companionOriginalSha256 ?: continue
                    if (candidate.mediaType != MediaType.LIVE_PHOTO_PAIR) continue
                    if (entry.originalSha256 !in confirmedPrimaryHashes) continue
                    if (compHash !in missingHashes) continue
                    if (!seenPairs.add(entry.originalSha256 to compHash)) continue
                    pendingCompanionBaselines.add(
                        BaselineItem(
                            originalSha256 = entry.originalSha256,
                            companionOriginalSha256 = compHash,
                            mediaType = MediaType.LIVE_PHOTO_PAIR,
                            takenAt = candidate.takenAt,
                            filename = candidate.primary.filename,
                        ),
                    )
                }

                for (batch in pendingCompanionBaselines.chunked(ProtocolConstants.MAX_FINGERPRINT_BATCH_SIZE)) {
                    try {
                        transport.registerBaseline(
                            baseUrl = baseUrl,
                            token = token,
                            request = BaselineRequest(batch),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: DisallowedHostException) {
                        throw e
                    } catch (e: TransportException) {
                        if (e.httpStatus == 401 || e.errorCode == ErrorCode.UNAUTHORIZED) {
                            throw e
                        }
                        failedCount += batch.size
                        lastItemError = e
                    } catch (e: Exception) {
                        failedCount += batch.size
                        lastItemError = e
                    }
                }
            }

            val completedAt = formatNowRfc3339()
            val summary = SyncSummary(
                targetId = targetId,
                scannedCount = candidates.size,
                uploadedCount = uploadedCount,
                duplicateCount = duplicateCount,
                failedCount = failedCount,
                endpointUsed = baseUrl,
                completedAt = completedAt,
            )

            if (failedCount > 0) {
                val msg = lastItemError?.let(::safeErrorMessage) ?: "$failedCount item(s) failed"
                targetRepository.updateTarget(targetId) {
                    it.copy(
                        lastSyncAt = completedAt,
                        lastSyncedCount = uploadedCount,
                        lastError = msg,
                    )
                }
                setProgress(
                    targetId = targetId,
                    phase = SyncPhase.FAILED,
                    currentIndex = completedUploadCount,
                    totalCount = toUpload.size,
                    message = msg,
                )
                SyncResult.Failure(
                    message = msg,
                    cause = lastItemError,
                    partialSummary = summary,
                )
            } else {
                targetRepository.updateTarget(targetId) {
                    it.copy(
                        lastSyncAt = completedAt,
                        lastSyncedCount = uploadedCount,
                        lastError = null,
                    )
                }
                setProgress(
                    targetId = targetId,
                    phase = SyncPhase.COMPLETED,
                    currentIndex = toUpload.size,
                    totalCount = toUpload.size,
                    message = "Sync completed",
                )
                SyncResult.Success(summary)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = safeErrorMessage(e)
            recordTargetError(targetId, msg)
            setProgress(targetId, SyncPhase.FAILED, message = msg)
            SyncResult.Failure(msg, cause = e)
        }
    }

    private suspend fun uploadSingleCandidate(
        target: Target,
        baseUrl: String,
        token: String,
        deviceName: String,
        entry: HashedCandidate,
        itemIndex: Int,
        totalItems: Int,
    ): CommitStatus {
        val candidate = entry.candidate
        val isSingleImageLike = candidate.mediaType == MediaType.PHOTO ||
            candidate.mediaType == MediaType.MOTION_PHOTO

        val cachedIsMotionPhoto = if (isSingleImageLike) {
            probeCache.get(
                uriString = candidate.primary.uriString,
                sizeBytes = candidate.primary.sizeBytes,
                dateModifiedSeconds = candidate.primary.dateModifiedSeconds,
            )?.isMotionPhoto
        } else {
            null
        }

        val shouldSkipMotionProbe = when (candidate.mediaType) {
            MediaType.MOTION_PHOTO -> !target.stripMotionPhotoVideo
            MediaType.PHOTO -> cachedIsMotionPhoto == false ||
                (cachedIsMotionPhoto == true && !target.stripMotionPhotoVideo)
            else -> true
        }

        val motionResult = if (!shouldSkipMotionProbe) {
            motionPhotoProcessor.inspectAndMaybeStrip(candidate.primary, target.stripMotionPhotoVideo).also { result ->
                val probedHash = result.originalSha256
                if (probedHash != null) {
                    probeCache.update(
                        uriString = candidate.primary.uriString,
                        sizeBytes = candidate.primary.sizeBytes,
                        dateModifiedSeconds = candidate.primary.dateModifiedSeconds,
                    ) { existing ->
                        (existing ?: MediaProbeCacheEntry(
                            sizeBytes = candidate.primary.sizeBytes,
                            dateModifiedSeconds = candidate.primary.dateModifiedSeconds,
                        )).copy(
                            sha256 = probedHash,
                            isMotionPhoto = result.isMotionPhoto,
                        )
                    }
                }
            }
        } else {
            null
        }

        val effectiveMediaType: MediaType
        val originalSha256: String
        val payloadSha256: String
        val strippedStatic: Boolean
        val strippedBytes: ByteArray?

        when {
            candidate.mediaType == MediaType.LIVE_PHOTO_PAIR && target.stripMotionPhotoVideo -> {
                effectiveMediaType = MediaType.PHOTO
                originalSha256 = entry.originalSha256
                payloadSha256 = entry.originalSha256
                strippedStatic = true
                strippedBytes = null
            }
            motionResult != null && motionResult.isMotionPhoto -> {
                effectiveMediaType = MediaType.MOTION_PHOTO
                originalSha256 = motionResult.originalSha256 ?: entry.originalSha256
                if (target.stripMotionPhotoVideo && motionResult.strippedBytes != null) {
                    strippedStatic = true
                    strippedBytes = motionResult.strippedBytes
                    payloadSha256 = motionResult.payloadSha256 ?: HashUtils.sha256Hex(strippedBytes)
                } else {
                    strippedStatic = false
                    strippedBytes = null
                    payloadSha256 = originalSha256
                }
            }
            candidate.mediaType == MediaType.PHOTO &&
                cachedIsMotionPhoto == true &&
                !target.stripMotionPhotoVideo -> {
                effectiveMediaType = MediaType.MOTION_PHOTO
                originalSha256 = entry.originalSha256
                payloadSha256 = entry.originalSha256
                strippedStatic = false
                strippedBytes = null
            }
            else -> {
                effectiveMediaType = candidate.mediaType
                originalSha256 = entry.originalSha256
                payloadSha256 = entry.originalSha256
                strippedStatic = false
                strippedBytes = null
            }
        }

        val companionRef = if (effectiveMediaType == MediaType.LIVE_PHOTO_PAIR) {
            candidate.companion
                ?: throw IllegalArgumentException(
                    "live_photo_pair candidate '${candidate.primary.filename}' is missing companion video",
                )
        } else {
            null
        }
        val companionOriginalSha256 = if (companionRef != null) {
            entry.companionOriginalSha256 ?: getOrComputeSha256(companionRef)
        } else {
            null
        }
        val companionPayloadSha256 = companionOriginalSha256
        val companionFilename = companionRef?.filename

        val existingCheckpoint = checkpointStore.get(target.id, originalSha256)
        val matchingCheckpoint = existingCheckpoint?.takeIf {
            it.payloadSha256 == payloadSha256 &&
                it.strippedStatic == strippedStatic &&
                it.companionOriginalSha256 == companionOriginalSha256 &&
                it.companionPayloadSha256 == companionPayloadSha256
        }

        val uploadId: String
        var primaryReceivedBytes = 0L
        var companionReceivedBytes = 0L

        if (matchingCheckpoint != null) {
            val status = try {
                transport.getUploadStatus(baseUrl, token, matchingCheckpoint.uploadId)
            } catch (e: TransportException) {
                if (e.httpStatus == 404 || e.errorCode == ErrorCode.NOT_FOUND) {
                    null
                } else {
                    throw e
                }
            }
            if (status != null) {
                uploadId = status.uploadId
                primaryReceivedBytes = status.primaryReceivedBytes
                companionReceivedBytes = status.companionReceivedBytes
            } else {
                uploadId = uuidProvider()
                checkpointStore.save(
                    target.id,
                    UploadCheckpoint(
                        uploadId = uploadId,
                        originalSha256 = originalSha256,
                        payloadSha256 = payloadSha256,
                        companionOriginalSha256 = companionOriginalSha256,
                        companionPayloadSha256 = companionPayloadSha256,
                        strippedStatic = strippedStatic,
                    ),
                )
            }
        } else {
            uploadId = uuidProvider()
            checkpointStore.save(
                target.id,
                UploadCheckpoint(
                    uploadId = uploadId,
                    originalSha256 = originalSha256,
                    payloadSha256 = payloadSha256,
                    companionOriginalSha256 = companionOriginalSha256,
                    companionPayloadSha256 = companionPayloadSha256,
                    strippedStatic = strippedStatic,
                ),
            )
        }

        val primaryTotalBytes = strippedBytes?.size?.toLong() ?: candidate.primary.sizeBytes
        val openPrimary: () -> InputStream = if (strippedBytes != null) {
            { ByteArrayInputStream(strippedBytes) }
        } else {
            candidate.primary.openInputStream
        }

        uploadPartWithResume(
            targetId = target.id,
            baseUrl = baseUrl,
            token = token,
            uploadId = uploadId,
            part = UploadPart.PRIMARY,
            initialOffset = primaryReceivedBytes,
            totalBytes = primaryTotalBytes,
            filename = candidate.primary.filename,
            itemIndex = itemIndex,
            totalItems = totalItems,
            openStream = openPrimary,
        )

        if (companionRef != null) {
            uploadPartWithResume(
                targetId = target.id,
                baseUrl = baseUrl,
                token = token,
                uploadId = uploadId,
                part = UploadPart.COMPANION,
                initialOffset = companionReceivedBytes,
                totalBytes = companionRef.sizeBytes,
                filename = companionRef.filename,
                itemIndex = itemIndex,
                totalItems = totalItems,
                openStream = companionRef.openInputStream,
            )
        }

        val commitRequest = CommitRequest(
            mediaType = effectiveMediaType,
            filename = candidate.primary.filename,
            originalSha256 = originalSha256,
            payloadSha256 = payloadSha256,
            companionFilename = companionFilename,
            companionOriginalSha256 = companionOriginalSha256,
            companionPayloadSha256 = companionPayloadSha256,
            takenAt = candidate.takenAt,
            gps = candidate.gps,
            deviceName = deviceName,
            strippedStatic = strippedStatic,
        )

        val commitResponse = try {
            transport.commitUpload(baseUrl, token, uploadId, commitRequest)
        } catch (e: TransportException) {
            if (e.httpStatus == 422 || e.errorCode == ErrorCode.CHECKSUM_MISMATCH) {
                // Drop stale checkpoint so the next sync retries from offset 0.
                checkpointStore.remove(target.id, originalSha256)
            }
            throw e
        }

        checkpointStore.remove(target.id, originalSha256)
        return commitResponse.status
    }

    private suspend fun uploadPartWithResume(
        targetId: String,
        baseUrl: String,
        token: String,
        uploadId: String,
        part: UploadPart,
        initialOffset: Long,
        totalBytes: Long,
        filename: String,
        itemIndex: Int,
        totalItems: Int,
        openStream: () -> InputStream,
    ) {
        require(initialOffset >= 0L) { "initialOffset must be non-negative" }
        val buffer = ByteArray(chunkSizeBytes)
        var offset = initialOffset
        var mismatchRetries = 0
        var sentAnyChunk = false
        var stream: InputStream? = openStream()
        try {
            if (offset > 0L) {
                skipFully(stream!!, offset)
            }
            while (true) {
                val read = readUpTo(stream!!, buffer, chunkSizeBytes)
                if (read == 0) {
                    if (offset == 0L && totalBytes == 0L && !sentAnyChunk) {
                        transport.uploadChunk(
                            baseUrl = baseUrl,
                            token = token,
                            uploadId = uploadId,
                            part = part,
                            offset = 0L,
                            bytes = ByteArray(0),
                            length = 0,
                        )
                    }
                    break
                }

                try {
                    val response = transport.uploadChunk(
                        baseUrl = baseUrl,
                        token = token,
                        uploadId = uploadId,
                        part = part,
                        offset = offset,
                        bytes = buffer,
                        length = read,
                    )
                    sentAnyChunk = true
                    val expectedOffset = offset + read.toLong()
                    offset = response.receivedBytes
                    if (offset != expectedOffset) {
                        stream.close()
                        stream = openStream()
                        if (offset > 0L) {
                            skipFully(stream, offset)
                        }
                    }
                    setProgress(
                        targetId = targetId,
                        phase = SyncPhase.UPLOADING,
                        currentIndex = itemIndex,
                        totalCount = totalItems,
                        currentFilename = filename,
                        bytesSent = offset,
                        bytesTotal = totalBytes,
                    )
                } catch (e: TransportException) {
                    if (e.httpStatus != 409 || e.errorCode != ErrorCode.OFFSET_MISMATCH) {
                        throw e
                    }
                    mismatchRetries++
                    if (mismatchRetries > MAX_OFFSET_MISMATCH_RETRIES) {
                        throw e
                    }
                    val serverOffset = e.receivedBytes ?: throw e
                    if (serverOffset < 0L) {
                        throw e
                    }
                    stream.close()
                    stream = openStream()
                    if (serverOffset > 0L) {
                        skipFully(stream, serverOffset)
                    }
                    offset = serverOffset
                    sentAnyChunk = serverOffset > 0L
                }
            }
        } finally {
            stream?.close()
        }
    }

    private fun readUpTo(stream: InputStream, buffer: ByteArray, maxBytes: Int): Int {
        var totalRead = 0
        while (totalRead < maxBytes) {
            val read = stream.read(buffer, totalRead, maxBytes - totalRead)
            if (read <= 0) break
            totalRead += read
        }
        return totalRead
    }

    private fun skipFully(stream: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val scratch = ByteArray(SKIP_SCRATCH_SIZE_BYTES)
        while (remaining > 0L) {
            val skipped = stream.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val toRead = minOf(remaining, scratch.size.toLong()).toInt()
                val read = stream.read(scratch, 0, toRead)
                if (read <= 0) {
                    break
                }
                remaining -= read.toLong()
            }
        }
    }

    private fun findMatchingTarget(
        existingTargets: List<Target>,
        payloadLanHost: String,
        payloadTailscaleHost: String?,
        payloadPort: Int,
        payloadName: String,
        resolvedReceiverName: String,
    ): Target? {
        val normPayloadLan = normalizeForMatch(payloadLanHost)
        val normPayloadTs = normalizeForMatch(payloadTailscaleHost)
        val normPayloadName = normalizeForMatch(payloadName)
        val normResolvedName = normalizeForMatch(resolvedReceiverName)

        fun hasSameHost(existing: Target): Boolean {
            val normExistingLan = normalizeForMatch(existing.lanHost)
            val normExistingTs = normalizeForMatch(existing.tailscaleHost)
            val sameLan = normExistingLan != null && normExistingLan == normPayloadLan
            val sameTs = normExistingTs != null && normPayloadTs != null && normExistingTs == normPayloadTs
            return sameLan || sameTs
        }

        val byHostAndPort = existingTargets.firstOrNull { existing ->
            hasSameHost(existing) && existing.port == payloadPort
        }
        if (byHostAndPort != null) return byHostAndPort

        return existingTargets.firstOrNull { existing ->
            if (!hasSameHost(existing)) return@firstOrNull false
            val normExistingName = normalizeForMatch(existing.name) ?: return@firstOrNull false
            normExistingName == normResolvedName || normExistingName == normPayloadName
        }
    }

    private fun normalizeForMatch(value: String?): String? {
        return value?.trim()?.takeIf { it.isNotEmpty() }?.lowercase(Locale.ROOT)
    }

    private fun mutexFor(targetId: String): Mutex {
        return targetMutexes.computeIfAbsent(targetId) { Mutex() }
    }

    private suspend fun recordTargetError(targetId: String, message: String) {
        targetRepository.updateTarget(targetId) { it.copy(lastError = message) }
    }

    private fun setProgress(
        targetId: String,
        phase: SyncPhase,
        currentIndex: Int = 0,
        totalCount: Int = 0,
        currentFilename: String? = null,
        bytesSent: Long = 0L,
        bytesTotal: Long = 0L,
        message: String? = null,
    ) {
        _progress.update { current ->
            current + (
                targetId to SyncProgress(
                    targetId = targetId,
                    phase = phase,
                    currentIndex = currentIndex,
                    totalCount = totalCount,
                    currentFilename = currentFilename,
                    bytesSent = bytesSent,
                    bytesTotal = bytesTotal,
                    message = message,
                )
            )
        }
    }

    private fun formatNowRfc3339(): String {
        return RFC3339_UTC_FORMATTER.format(clock().atOffset(ZoneOffset.UTC))
    }

    private fun safeErrorMessage(error: Throwable): String {
        val message = error.message?.trim()
        return if (!message.isNullOrEmpty()) {
            message
        } else {
            error::class.java.simpleName ?: "Unknown error"
        }
    }

    private fun getOrComputeSha256(file: MediaFileRef): String {
        val cached = probeCache.get(
            uriString = file.uriString,
            sizeBytes = file.sizeBytes,
            dateModifiedSeconds = file.dateModifiedSeconds,
        )?.sha256
        if (cached != null) {
            return cached
        }
        val computed = file.openInputStream().use { HashUtils.sha256Hex(it) }
        probeCache.update(
            uriString = file.uriString,
            sizeBytes = file.sizeBytes,
            dateModifiedSeconds = file.dateModifiedSeconds,
        ) { existing ->
            (existing ?: MediaProbeCacheEntry(
                sizeBytes = file.sizeBytes,
                dateModifiedSeconds = file.dateModifiedSeconds,
            )).copy(sha256 = computed)
        }
        return computed
    }

    private data class HashedCandidate(
        val candidate: MediaCandidate,
        val originalSha256: String,
        val companionOriginalSha256: String? = null,
    )

    companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES = 2 * 1024 * 1024
        const val MAX_OFFSET_MISMATCH_RETRIES = 5
        private const val SKIP_SCRATCH_SIZE_BYTES = 16 * 1024
        private const val DEFAULT_DEVICE_NAME = "Android"
        private const val PAIR_PROBE_TARGET_ID = "pair-probe"
        private val RFC3339_UTC_FORMATTER: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME
    }
}
