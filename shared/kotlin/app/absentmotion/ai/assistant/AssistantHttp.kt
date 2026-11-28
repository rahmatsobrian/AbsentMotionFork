package app.absentmotion.ai.assistant

import app.absentmotion.R
import app.absentmotion.i18n.AppText
import app.absentmotion.platform.MobileData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal class AssistantApiError(message: String) : IOException(message)

internal class AssistantHttpReply(val code: Int, val body: String) {
    val ok: Boolean get() = code in 200..299
}

internal object AssistantHttp {
    private const val LIMIT = 16 shl 20

    suspend fun send(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String? = null,
        readTimeoutMs: Int = 180_000,
    ): AssistantHttpReply = withContext(Dispatchers.IO) {
        MobileData.check()
        val opened = try {
            URL(url).openConnection() as? HttpURLConnection
        } catch (e: java.net.MalformedURLException) {
            null
        }
        val connection = opened ?: throw AssistantApiError(AppText.get(R.string.assistant_err_address))
        val cancel = currentCoroutineContext().job.invokeOnCompletion { if (it != null) connection.disconnect() }
        try {
            connection.requestMethod = method
            connection.connectTimeout = 20_000
            connection.readTimeout = readTimeoutMs
            connection.setRequestProperty("User-Agent", "AbsentMotion/1.0")
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (body != null) {
                connection.doOutput = true
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..399) connection.inputStream else connection.errorStream
            AssistantHttpReply(code, stream?.use { read(it) }.orEmpty())
        } catch (e: UnknownHostException) {
            throw AssistantApiError(AppText.get(R.string.assistant_err_host, url.substringAfter("://").substringBefore('/')))
        } catch (e: SocketTimeoutException) {
            throw AssistantApiError(AppText.get(R.string.assistant_err_timeout))
        } catch (e: SSLException) {
            throw AssistantApiError(AppText.get(R.string.assistant_err_tls, e.message.orEmpty()))
        } finally {
            cancel.dispose()
            connection.disconnect()
        }
    }

    private fun read(stream: InputStream): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            if (out.size() + count > LIMIT) throw AssistantApiError(AppText.get(R.string.assistant_err_large))
            out.write(buffer, 0, count)
        }
        return out.toString("UTF-8")
    }
}
