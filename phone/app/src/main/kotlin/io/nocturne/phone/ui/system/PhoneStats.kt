package io.nocturne.phone.ui.system

import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import io.nocturne.phone.data.AppContainer
import io.nocturne.phone.data.catalog.TrackHistory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * This phone's play log, rolled up. [windowMs] null means all time. Returns
 * [StatsView.empty] while there is no meta folder or no log yet.
 */
suspend fun loadPhoneStats(container: AppContainer, windowMs: Long? = null): StatsView =
    withContext(Dispatchers.IO) {
        val deviceId = container.syncPrefs.deviceId()
        val uriStr = container.syncPrefs.metaTreeUri.first() ?: return@withContext StatsView.empty()
        val log = DocumentFile.fromTreeUri(container.appContext, uriStr.toUri())
            ?.findFile("stats")
            ?.findFile("phone-$deviceId.jsonl")
            ?: return@withContext StatsView.empty()
        val lines = container.appContext.contentResolver.openInputStream(log.uri)
            ?.bufferedReader()?.use { it.readLines() }
            ?: return@withContext StatsView.empty()
        StatsAggregator.aggregate(
            lines = lines.iterator(),
            nowMs = System.currentTimeMillis(),
            windowMs = windowMs ?: StatsAggregator.WEEK_MS,
            allTime = windowMs == null,
            currentIds = TrackHistory.load(container.appContext, uriStr).currentIds,
        )
    }
