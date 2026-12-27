package ru.fcensor.android.data

import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val catalogExecutor = Executors.newSingleThreadExecutor { task -> Thread(task, "catalog-refresh").apply { isDaemon = true } }

/** This public CDN request has no token source and never receives API headers. */
internal suspend fun fetchCatalog(request: CatalogRefreshRequest): ByteArray = suspendCancellableCoroutine { continuation ->
    val connection = URL(request.url).openConnection() as HttpURLConnection
    continuation.invokeOnCancellation { connection.disconnect() }
    catalogExecutor.execute {
        try {
            if (!continuation.isActive) return@execute
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.useCaches = false
            request.headers.forEach(connection::setRequestProperty)
            val status = connection.responseCode
            if (status != 200) throw ApiException("База замен не обновилась (HTTP $status). Сохранённая база остаётся доступной.", status)
            val bytes = connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (continuation.isActive) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= 64 * 1024 * 1024) { "Файл базы замен слишком большой." }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            if (continuation.isActive) continuation.resume(bytes)
        } catch (error: Exception) {
            if (continuation.isActive) continuation.resumeWithException(error)
        } finally { connection.disconnect() }
    }
}
