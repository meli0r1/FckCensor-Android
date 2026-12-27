package ru.fcensor.android.test

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.annotation.OptIn as Media3OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.scheduler.Requirements
import ru.fcensor.android.data.realDownloadFraction
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Called on a worker by the platform instrumentation runner, without HTTP or application downloads. */
@Media3OptIn(markerClass = [UnstableApi::class])
class OfflineVerification(private val instrumentation: Instrumentation) {
    private lateinit var manager: DownloadManager
    private lateinit var cache: SimpleCache
    private lateinit var database: StandaloneDatabaseProvider
    private lateinit var executor: ExecutorService
    private var directory: File? = null
    private var deadline = 0L
    private val fixtures = ConcurrentHashMap<String, Fixture>()
    private val passed = mutableListOf<String>()
    private val failures = mutableListOf<String>()

    fun run() {
        val started = SystemClock.elapsedRealtime()
        deadline = started + 45_000
        try {
            val root = File(instrumentation.targetContext.cacheDir, "offline-verification-${UUID.randomUUID()}")
            check(root.mkdir()) { "Cannot create isolated fixture directory" }
            directory = root
            createManager(root)

            runCase("known size reports real 10/59 percent and resumes cached range") {
                val fixture = fixture("known", 100 * 1024, knownLength = true)
                val firstGate = fixture.gateAt(10 * 1024)
                val secondGate = fixture.gateAt(59 * 1024)
                val request = request(fixture)
                main { manager.addDownload(request) }
                val ten = awaitDownload("known ten percent", fixture.id) { it.bytesDownloaded >= 10 * 1024 }
                check(ten.contentLength == fixture.bytes.size.toLong()) { "Known content length missing" }
                assertProgress(ten, .10f)

                main { manager.setStopReason(fixture.id, 1) }
                awaitDownload("individual stop reason", fixture.id) { it.state == Download.STATE_STOPPED && it.stopReason == 1 }
                await("partial cache flushed", 4_000) { fixture.closes.get() > 0 && cache.getCachedBytes(fixture.id, 0, Long.MAX_VALUE) > 0 }
                val pausedBytes = snapshot(fixture.id)!!.bytesDownloaded
                sleep(400)
                check(snapshot(fixture.id)?.state == Download.STATE_STOPPED) { "Paused download restarted" }
                check(snapshot(fixture.id)?.bytesDownloaded == pausedBytes) { "Paused download kept transferring bytes" }

                firstGate.countDown()
                main { manager.setStopReason(fixture.id, Download.STOP_REASON_NONE) }
                await("range resume offset", 4_000) { fixture.opens.any { it > 0 } }
                val fiftyNine = awaitDownload("known fifty-nine percent", fixture.id) { it.bytesDownloaded >= 59 * 1024 }
                assertProgress(fiftyNine, .59f)
                secondGate.countDown()
                awaitDownload("known completed", fixture.id) { it.state == Download.STATE_COMPLETED }
                verifyCachedBytes(fixture)
            }

            runCase("unknown size remains indeterminate until actual EOF") {
                val fixture = fixture("unknown", 48 * 1024, knownLength = false)
                val gate = fixture.gateAt(16 * 1024)
                main { manager.addDownload(request(fixture)) }
                val partial = awaitDownload("unknown partial bytes", fixture.id) { it.bytesDownloaded >= 16 * 1024 }
                check(partial.state == Download.STATE_DOWNLOADING) { "Unknown transfer finished before EOF gate" }
                check(partial.contentLength == C.LENGTH_UNSET.toLong()) { "Unknown source invented content length" }
                check(partial.percentDownloaded == C.PERCENTAGE_UNSET.toFloat()) { "Unknown source invented percentage" }
                check(realDownloadFraction(partial.bytesDownloaded, null) == null) { "UI helper invented unknown progress" }
                gate.countDown()
                val complete = awaitDownload("unknown completed", fixture.id) { it.state == Download.STATE_COMPLETED }
                check(realDownloadFraction(complete.bytesDownloaded, complete.contentLength, completed = true) == 1f)
                verifyCachedBytes(fixture)
            }

            runCase("failed transfer can retry and complete byte for byte") {
                val fixture = fixture("retry", 64 * 1024, knownLength = true, failures = 1)
                val request = request(fixture)
                main { manager.addDownload(request) }
                val failed = awaitDownload("injected read failure", fixture.id) { it.state == Download.STATE_FAILED }
                check(failed.failureReason != Download.FAILURE_REASON_NONE) { "Failed state did not retain failure reason" }
                check(fixture.injectedFailures.get() == 1) { "Injected failure was not exercised" }
                main { manager.addDownload(request) }
                awaitDownload("retry completed", fixture.id) { it.state == Download.STATE_COMPLETED }
                check(fixture.opens.size >= 2 && fixture.opens.any { it > 0 }) { "Retry did not reuse its cached range" }
                verifyCachedBytes(fixture)
            }

            runCase("cancelling an active transfer removes its index row and cache") {
                val fixture = fixture("cancel", 128 * 1024, knownLength = true)
                fixture.gateAt(16 * 1024)
                main { manager.addDownload(request(fixture)) }
                awaitDownload("cancel fixture partial bytes", fixture.id) { it.bytesDownloaded >= 16 * 1024 }
                main { manager.removeDownload(fixture.id) }
                await("cancel removed index and bytes", 8_000) {
                    main { manager.downloadIndex.getDownload(fixture.id) == null && manager.currentDownloads.none { it.request.id == fixture.id } } &&
                        cache.getCachedBytes(fixture.id, 0, Long.MAX_VALUE) == 0L
                }
                check(cache.getCachedSpans(fixture.id).isEmpty()) { "Cancelled transfer left cache spans" }
            }

            runCase("removing completed transfer releases its cached bytes") {
                val fixture = checkNotNull(fixtures["known"])
                check(cache.isCached(fixture.id, 0, fixture.bytes.size.toLong())) { "Completed fixture cache missing before removal" }
                main { manager.removeDownload(fixture.id) }
                await("completed row removed", 8_000) {
                    main { manager.downloadIndex.getDownload(fixture.id) == null } && cache.getCachedBytes(fixture.id, 0, Long.MAX_VALUE) == 0L
                }
            }
        } catch (error: Throwable) {
            failures += "setup: ${describe(error)}"
        } finally {
            fixtures.values.forEach(Fixture::releaseGates)
            try {
                main {
                    if (::manager.isInitialized) manager.release()
                    if (::cache.isInitialized) cache.release()
                    if (::database.isInitialized) database.close()
                }
                if (::executor.isInitialized) { executor.shutdownNow(); executor.awaitTermination(3, TimeUnit.SECONDS) }
            } catch (error: Throwable) { failures += "release: ${describe(error)}" }
            try {
                directory?.let { root ->
                    check(root.parentFile?.canonicalFile == instrumentation.targetContext.cacheDir.canonicalFile)
                    check(root.name.startsWith("offline-verification-"))
                    check(root.deleteRecursively()) { "Cannot remove isolated fixture files" }
                }
            } catch (error: Throwable) { failures += "cleanup: ${describe(error)}" }
            val summary = "${passed.size} passed, ${failures.size} failed, ${SystemClock.elapsedRealtime() - started}ms; native isolated DownloadManager, synthetic bytes, no network"
            instrumentation.finish(if (failures.isEmpty()) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
                putInt("passed", passed.size)
                putInt("failed", failures.size)
                putString("summary", summary)
                putString("failures", failures.joinToString("\n"))
                putString("stream", "\n$summary\n" + passed.joinToString("\n") { "PASS $it" } +
                    if (failures.isEmpty()) "\n" else failures.joinToString("\n", "\n", "\n") { "FAIL $it" })
            })
        }
    }

    private fun createManager(root: File) {
        main {
            val isolated = IsolatedDatabaseContext(instrumentation.targetContext, File(root, "database"))
            database = StandaloneDatabaseProvider(isolated)
            cache = SimpleCache(File(root, "media"), NoOpCacheEvictor(), database)
            executor = Executors.newFixedThreadPool(2)
            manager = DownloadManager(isolated, database, cache,
                DataSource.Factory { SlowFixtureSource(fixtures) }, executor).apply {
                maxParallelDownloads = 1
                minRetryCount = 0
                requirements = Requirements(0)
                resumeDownloads()
            }
        }
        await("isolated manager initialized", 8_000) { main { manager.isInitialized && manager.notMetRequirements == 0 } }
    }

    private fun fixture(id: String, size: Int, knownLength: Boolean, failures: Int = 0): Fixture =
        Fixture(id, ByteArray(size) { ((it * 31 + 17) and 255).toByte() }, knownLength, failures).also { fixtures[id] = it }

    private fun request(fixture: Fixture): DownloadRequest = DownloadRequest.Builder(fixture.id, Uri.parse("fixture://${fixture.id}/bytes.wav"))
        .setMimeType("audio/wav").setCustomCacheKey(fixture.id).build()

    private fun snapshot(id: String): Download? = main {
        manager.currentDownloads.firstOrNull { it.request.id == id } ?: manager.downloadIndex.getDownload(id)
    }

    private fun awaitDownload(label: String, id: String, condition: (Download) -> Boolean): Download {
        var result: Download? = null
        await(label, 8_000) { snapshot(id)?.also { result = it }?.let(condition) == true }
        return checkNotNull(result)
    }

    private fun assertProgress(download: Download, expected: Float) {
        val fraction = checkNotNull(realDownloadFraction(download.bytesDownloaded, download.contentLength))
        check(kotlin.math.abs(fraction - expected) < .015f) { "Measured progress was $fraction, expected $expected" }
        check(kotlin.math.abs(download.percentDownloaded / 100f - fraction) < .005f) { "Media3 percentage disagreed with measured bytes" }
    }

    private fun verifyCachedBytes(fixture: Fixture) {
        check(cache.isCached(fixture.id, 0, fixture.bytes.size.toLong())) { "Completed cache range is incomplete" }
        val source = CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(null)
            .setCacheWriteDataSinkFactory(null).createDataSource()
        val output = ByteArrayOutputStream()
        try {
            source.open(DataSpec.Builder().setUri(Uri.parse("fixture://${fixture.id}/bytes.wav")).setKey(fixture.id).build())
            val buffer = ByteArray(4 * 1024)
            while (true) {
                check(SystemClock.elapsedRealtime() < deadline) { "Verification exceeded 45-second budget" }
                val count = source.read(buffer, 0, buffer.size)
                if (count == C.RESULT_END_OF_INPUT) break
                check(count > 0) { "Cache read made no progress" }
                output.write(buffer, 0, count)
            }
        } finally { source.close() }
        check(output.toByteArray().contentEquals(fixture.bytes)) { "Cached bytes differ from the original synthetic payload" }
    }

    private fun await(label: String, timeoutMs: Long, condition: () -> Boolean) {
        val until = minOf(deadline, SystemClock.elapsedRealtime() + timeoutMs.coerceAtMost(10_000))
        while (SystemClock.elapsedRealtime() < until) {
            if (condition()) return
            Thread.sleep(20)
        }
        val current = main { manager.currentDownloads.joinToString { "${it.request.id}:${it.state}:${it.bytesDownloaded}/${it.contentLength}" } }
        error("Timeout waiting for $label ($current)")
    }

    private fun sleep(ms: Long) {
        check(SystemClock.elapsedRealtime() + ms <= deadline) { "Verification exceeded 45-second budget" }
        Thread.sleep(ms)
    }

    private fun runCase(name: String, action: () -> Unit) {
        try {
            check(SystemClock.elapsedRealtime() < deadline) { "Verification exceeded 45-second budget" }
            action()
            passed += name
            instrumentation.sendStatus(0, Bundle().apply { putString("stream", "PASS $name\n") })
        } catch (error: Throwable) {
            failures += "$name: ${describe(error)}"
            instrumentation.sendStatus(0, Bundle().apply { putString("stream", "FAIL $name: ${describe(error)}\n") })
            fixtures.values.forEach(Fixture::releaseGates)
            main { manager.removeAllDownloads() }
            await("cleanup after failed case", 3_000) { main { manager.currentDownloads.isEmpty() } }
        }
    }

    private fun <T> main(action: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }

    private fun describe(error: Throwable): String = "${error.javaClass.simpleName}: ${error.message ?: "no message"}"

    private class IsolatedDatabaseContext(base: Context, private val directory: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getDatabasePath(name: String): File = File(directory.apply { mkdirs() }, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, errorHandler)
    }

    private class Fixture(val id: String, val bytes: ByteArray, val knownLength: Boolean, failures: Int) {
        val opens = CopyOnWriteArrayList<Long>()
        val closes = AtomicInteger()
        val failuresRemaining = AtomicInteger(failures)
        val injectedFailures = AtomicInteger()
        val gates = ConcurrentHashMap<Int, CountDownLatch>()
        fun gateAt(position: Int) = CountDownLatch(1).also { gates[position] = it }
        fun releaseGates() = gates.values.forEach(CountDownLatch::countDown)
    }

    private class SlowFixtureSource(private val fixtures: Map<String, Fixture>) : BaseDataSource(false) {
        private var fixture: Fixture? = null
        private var address: Uri? = null
        private var position = 0
        private var remaining = 0
        private var opened = false

        override fun open(dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            val item = fixtures[dataSpec.uri.host] ?: throw IOException("Unknown synthetic fixture")
            check(dataSpec.position in 0..item.bytes.size.toLong()) { "Invalid fixture range" }
            fixture = item
            address = dataSpec.uri
            position = dataSpec.position.toInt()
            remaining = item.bytes.size - position
            if (dataSpec.length != C.LENGTH_UNSET.toLong()) remaining = minOf(remaining.toLong(), dataSpec.length).toInt()
            item.opens += dataSpec.position
            opened = true
            transferStarted(dataSpec)
            return if (item.knownLength) remaining.toLong() else C.LENGTH_UNSET.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0) return C.RESULT_END_OF_INPUT
            val item = fixture ?: throw IOException("Fixture not open")
            try {
                item.gates[position]?.let { if (!it.await(8, TimeUnit.SECONDS)) throw IOException("Fixture gate timed out") }
                Thread.sleep(10)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Synthetic transfer interrupted")
            }
            if (position >= 8 * 1024 && item.failuresRemaining.compareAndSet(1, 0)) {
                item.injectedFailures.incrementAndGet()
                throw IOException("Injected synthetic transfer failure")
            }
            val count = minOf(length, remaining, 1_024)
            item.bytes.copyInto(buffer, offset, position, position + count)
            position += count
            remaining -= count
            bytesTransferred(count)
            return count
        }

        override fun getUri(): Uri? = address
        override fun close() {
            if (opened) {
                opened = false
                fixture?.closes?.incrementAndGet()
                transferEnded()
            }
            fixture = null
        }
    }
}
