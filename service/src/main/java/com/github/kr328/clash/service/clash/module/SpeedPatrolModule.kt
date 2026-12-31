package com.github.kr328.clash.service.clash.module

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.service.ClashManager
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Periodically measures the real download throughput of the currently
 * selected node in the patrol group (auto-detected: first selectable group
 * whose name contains "落地", overridable via ServiceStore.speedPatrolGroup).
 * If throughput drops below the threshold (or the node is dead), it scans
 * the group's leaf nodes by actual download speed and switches to the
 * fastest one, mirroring the cmfa-speed-select.py script logic:
 * delay filter -> 1.5MB screening -> 8MB confirmation for the top few ->
 * switch only if clearly faster, restore original selection on failure.
 */
class SpeedPatrolModule(service: Service) : Module<Unit>(service) {
    private val store = ServiceStore(service)
    private val manager = ClashManager(service)
    private var logUri: Uri? = null

    override suspend fun run() {
        patrolLog("module started, enabled=${store.speedPatrolEnabled}")
        notifyStarted()
        // Let the profile finish loading before the first check.
        delay(INITIAL_DELAY_MS)

        while (true) {
            try {
                if (store.speedPatrolEnabled) {
                    patrolOnce()
                }
            } catch (e: Exception) {
                patrolLog("error: ${e.message}")
            }

            delay(store.speedPatrolIntervalMinutes.coerceAtLeast(5) * 60_000L)
        }
    }

    private suspend fun patrolOnce() {
        val groupName = resolveGroupName() ?: run {
            patrolLog("SpeedPatrol: no patrol group found, skip")
            return
        }

        val group = manager.queryProxyGroup(groupName, ProxySort.Default)
        if (group.proxies.none { !it.isGroup }) {
            patrolLog("SpeedPatrol: group $groupName has no leaf nodes, skip")
            return
        }

        val threshold = store.speedPatrolThresholdKbps * 1024L
        val current = measureThroughput(SCREEN_BYTES, SCREEN_TIMEOUT_MS)
        patrolLog(
            "SpeedPatrol: group=$groupName now=${group.now} " +
                "speed=${current / 1024}KB/s threshold=${threshold / 1024}KB/s"
        )

        if (current >= threshold) return

        fullScan(groupName, group.now, current)
    }

    private suspend fun fullScan(groupName: String, originalNow: String, baseline: Long) {
        patrolLog("SpeedPatrol: below threshold, full scan of $groupName")

        // Delay filter first: health-check the whole group, keep alive leaves.
        withTimeoutOrNull(HEALTH_CHECK_TIMEOUT_MS) {
            manager.healthCheck(groupName)
        }

        // Follow the country of the current selection: JP自动/JP住宅-x
        // scans only JP住宅 leaves, KR likewise. Unknown selection scans all.
        val prefix = when {
            "JP" in originalNow -> "JP住宅"
            "KR" in originalNow -> "KR住宅"
            else -> null
        }
        patrolLog("candidate prefix: ${prefix ?: "all"} (now=$originalNow)")

        val alive = manager.queryProxyGroup(groupName, ProxySort.Default)
            .proxies
            .filter { !it.isGroup && it.delay in 1..MAX_DELAY_MS }
            .filter { prefix == null || it.name.startsWith(prefix) }
            .take(MAX_CANDIDATES)

        if (alive.isEmpty()) {
            patrolLog("SpeedPatrol: no alive candidates, keep $originalNow")
            return
        }

        var traffic = 0L
        val screened = mutableListOf<Pair<String, Long>>()

        for (candidate in alive) {
            if (traffic >= TRAFFIC_CAP_BYTES) break
            if (!manager.patchSelector(groupName, candidate.name)) continue

            delay(SWITCH_SETTLE_MS)
            val speed = measureThroughput(SCREEN_BYTES, SCREEN_TIMEOUT_MS)
            traffic += SCREEN_BYTES
            patrolLog("SpeedPatrol: screen ${candidate.name} delay=${candidate.delay}ms speed=${speed / 1024}KB/s")

            if (speed > 0) screened.add(candidate.name to speed)
        }

        val finalists = screened.sortedByDescending { it.second }.take(CONFIRM_TOP)
        var bestName: String? = null
        var bestSpeed = 0L

        for ((name, _) in finalists) {
            if (traffic >= TRAFFIC_CAP_BYTES) break
            if (!manager.patchSelector(groupName, name)) continue

            delay(SWITCH_SETTLE_MS)
            val speed = measureThroughput(CONFIRM_BYTES, CONFIRM_TIMEOUT_MS)
            traffic += CONFIRM_BYTES
            patrolLog("SpeedPatrol: confirm $name speed=${speed / 1024}KB/s")

            if (speed > bestSpeed) {
                bestSpeed = speed
                bestName = name
            }
        }

        // Switch only when clearly faster than the (slow) baseline; a dead
        // baseline (0) accepts any working node.
        val accept = bestName != null &&
            (baseline <= 0 || bestSpeed >= baseline * 3 / 2)

        if (accept) {
            manager.patchSelector(groupName, bestName!!)
            patrolLog("SpeedPatrol: switched $groupName -> $bestName (${bestSpeed / 1024}KB/s), traffic=${traffic / 1024}KB")
        } else {
            manager.patchSelector(groupName, originalNow)
            patrolLog("SpeedPatrol: no better node, restored $originalNow, traffic=${traffic / 1024}KB")
        }
    }

    private fun resolveGroupName(): String? {
        val configured = store.speedPatrolGroup
        val names = manager.queryProxyGroupNames(true)

        if (configured.isNotBlank()) {
            return configured.takeIf { it in names }
        }

        return names.firstOrNull { "落地" in it }
    }

    /**
     * Downloads [bytes] through the local mixed port and returns bytes/sec,
     * or 0 on any failure. Runs on IO; bounded by [timeoutMs] wall clock.
     */
    private suspend fun measureThroughput(bytes: Int, timeoutMs: Long): Long {
        // Warm up first: after switching nodes the OpenVPN handshake is
        // cold and would dominate a short download. Discard a small
        // download, then measure on the warm connection.
        downloadBytes(WARMUP_BYTES, timeoutMs)
        return downloadBytes(bytes, timeoutMs)
    }

    private suspend fun downloadBytes(bytes: Int, timeoutMs: Long): Long {
        val port = Clash.queryOverride(Clash.OverrideSlot.Persist).mixedPort
            ?: store.speedPatrolMixedPort

        return withContext(Dispatchers.IO) {
            val started = System.nanoTime()
            var connection: HttpURLConnection? = null

            try {
                val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
                connection = (URL("$SPEED_URL?bytes=$bytes").openConnection(proxy)
                    as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = timeoutMs.toInt()
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "SpeedPatrol/1.0")
                }

                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    return@withContext 0L
                }

                var received = 0L
                val buffer = ByteArray(64 * 1024)

                connection.inputStream.use { input ->
                    while (received < bytes) {
                        if ((System.nanoTime() - started) / 1_000_000 > timeoutMs) break

                        val read = input.read(buffer)
                        if (read < 0) break
                        received += read
                    }
                }

                val elapsedMs = (System.nanoTime() - started) / 1_000_000
                if (received < bytes / 4 || elapsedMs <= 0) {
                    0L
                } else {
                    received * 1000 / elapsedMs
                }
            } catch (e: Exception) {
                Log.w("SpeedPatrol: measure failed: ${e.message}")
                0L
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun patrolLog(message: String) {
        Log.i("SpeedPatrol: $message")
        if (!store.speedPatrolLogEnabled) return
        try {
            val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            appendToDownloadLog("$time $message\n")
        } catch (e: Exception) {
            Log.w("SpeedPatrol: write log failed: ${e.message}")
        }
    }

    // Append to Download/speed-patrol.log via MediaStore so the log is
    // visible in any file manager without storage permissions.
    private fun appendToDownloadLog(text: String) {
        val resolver = service.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        var uri: Uri? = logUri

        resolver.query(
            collection,
            arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.Downloads.DISPLAY_NAME} = ?",
            arrayOf("speed-patrol.log"),
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(0)
                uri = ContentUris.withAppendedId(collection, id)
            }
        }

        if (uri == null) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "speed-patrol.log")
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            uri = resolver.insert(collection, values)
        }

        uri?.let {
            logUri = it
            resolver.openOutputStream(it, "wa")?.use { output ->
                output.write(text.toByteArray())
            }
        }
    }

    private fun notifyStarted() {
        try {
            val manager = service.getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                "speed_patrol", "Speed Patrol", NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)

            val notification = Notification.Builder(service, "speed_patrol")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("SpeedPatrol")
                .setContentText("巡检已启动，每小时测速")
                .setAutoCancel(true)
                .build()

            manager.notify(0x5eed, notification)
        } catch (e: Exception) {
            Log.w("SpeedPatrol: notify failed: ${e.message}")
        }
    }

    companion object {
        private const val SPEED_URL = "https://speed.cloudflare.com/__down"
        private const val INITIAL_DELAY_MS = 60_000L
        private const val SWITCH_SETTLE_MS = 3_000L
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val HEALTH_CHECK_TIMEOUT_MS = 60_000L
        private const val MAX_DELAY_MS = 3_000
        private const val MAX_CANDIDATES = 24
        private const val WARMUP_BYTES = 256_000
        private const val SCREEN_BYTES = 1_500_000
        private const val SCREEN_TIMEOUT_MS = 8_000L
        private const val CONFIRM_BYTES = 8_000_000
        private const val CONFIRM_TIMEOUT_MS = 12_000L
        private const val CONFIRM_TOP = 3
        private const val TRAFFIC_CAP_BYTES = 80_000_000L
    }
}
