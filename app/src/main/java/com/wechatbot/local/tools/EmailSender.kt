package com.wechatbot.local.tools

import com.wechatbot.local.config.EmailConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.coroutines.resume

object EmailSender {

    private val emailAddressRegex = Regex("""^[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}$""")
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build()

    fun isValidEmail(address: String): Boolean {
        return emailAddressRegex.matches(address.trim())
    }

    suspend fun sendEmail(
        config: EmailConfig,
        to: String,
        subject: String,
        bodyText: String
    ): Result<String> {
        if (!config.enabled) {
            return Result.failure(IllegalStateException("邮件工具未开启，请先在「工具箱」中开启并配置发件信息"))
        }
        if (!config.isConfigured()) {
            return Result.failure(IllegalStateException("邮件发件配置不完整，请检查 SMTP 或 Resend 设置"))
        }

        val recipient = to.trim().ifEmpty { config.defaultRecipient.trim() }
        if (!isValidEmail(recipient)) {
            return Result.failure(IllegalArgumentException("收件人邮箱格式无效: $recipient"))
        }

        val cleanSubject = subject.trim().ifEmpty { "WePiBridge 推送" }.take(200)
        val cleanBody = bodyText.trim().ifEmpty { "（无正文内容）" }

        return if (config.provider.equals(EmailConfig.PROVIDER_RESEND, ignoreCase = true)) {
            sendViaResend(config, recipient, cleanSubject, cleanBody)
        } else {
            sendViaSmtp(config, recipient, cleanSubject, cleanBody)
        }
    }

    private suspend fun sendViaResend(
        config: EmailConfig,
        recipient: String,
        subject: String,
        bodyText: String
    ): Result<String> {
        val payload = JSONObject()
            .put("from", config.effectiveFromAddress())
            .put("to", JSONArray().put(recipient))
            .put("subject", subject)
            .put("text", bodyText)
            .toString()

        val request = Request.Builder()
            .url("https://api.resend.com/emails")
            .header("Authorization", "Bearer ${config.passwordOrApiKey.trim()}")
            .header("Content-Type", "application/json; charset=utf-8")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        return suspendCancellableCoroutine { continuation ->
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resume(Result.failure(IOException("Resend 发送失败: ${e.message}", e)))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        if (!continuation.isActive) return
                        val respBody = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            continuation.resume(
                                Result.failure(IOException("Resend HTTP ${resp.code}: ${respBody.take(180)}"))
                            )
                        } else {
                            continuation.resume(Result.success("已通过 Resend 发送至 $recipient"))
                        }
                    }
                }
            })
        }
    }

    private suspend fun sendViaSmtp(
        config: EmailConfig,
        recipient: String,
        subject: String,
        bodyText: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val host = config.smtpHost.trim()
        val port = config.smtpPort
        val useImplicitSsl = config.smtpUseSsl || port == 465
        val fromAddress = config.effectiveFromAddress()

        var socket: Socket? = null
        try {
            val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            socket = if (useImplicitSsl) {
                val plain = Socket()
                plain.connect(InetSocketAddress(host, port), 12_000)
                plain.soTimeout = 15_000
                (sslFactory.createSocket(plain, host, port, true) as SSLSocket).apply {
                    startHandshake()
                }
            } else {
                Socket().apply {
                    connect(InetSocketAddress(host, port), 12_000)
                    soTimeout = 15_000
                }
            }

            var reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
            var writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))

            expectSmtpCode(readSmtpResponse(reader), setOf(220), "连接 SMTP 服务器")

            sendSmtpCommand(writer, "EHLO wechatbot.local")
            expectSmtpCode(readSmtpResponse(reader), setOf(250), "EHLO")

            if (!useImplicitSsl) {
                sendSmtpCommand(writer, "STARTTLS")
                expectSmtpCode(readSmtpResponse(reader), setOf(220), "STARTTLS")
                val tlsSocket = (sslFactory.createSocket(socket, host, port, true) as SSLSocket).apply {
                    soTimeout = 15_000
                    startHandshake()
                }
                socket = tlsSocket
                reader = BufferedReader(InputStreamReader(tlsSocket.getInputStream(), StandardCharsets.UTF_8))
                writer = BufferedWriter(OutputStreamWriter(tlsSocket.getOutputStream(), StandardCharsets.UTF_8))

                sendSmtpCommand(writer, "EHLO wechatbot.local")
                expectSmtpCode(readSmtpResponse(reader), setOf(250), "TLS EHLO")
            }

            // AUTH LOGIN
            sendSmtpCommand(writer, "AUTH LOGIN")
            expectSmtpCode(readSmtpResponse(reader), setOf(334), "AUTH LOGIN")

            val userB64 = Base64.getEncoder().encodeToString(config.username.trim().toByteArray(StandardCharsets.UTF_8))
            sendSmtpCommand(writer, userB64)
            expectSmtpCode(readSmtpResponse(reader), setOf(334), "SMTP 用户名校验")

            val passB64 = Base64.getEncoder().encodeToString(config.passwordOrApiKey.trim().toByteArray(StandardCharsets.UTF_8))
            sendSmtpCommand(writer, passB64)
            expectSmtpCode(readSmtpResponse(reader), setOf(235), "SMTP 密码/授权码认证")

            sendSmtpCommand(writer, "MAIL FROM:<$fromAddress>")
            expectSmtpCode(readSmtpResponse(reader), setOf(250), "MAIL FROM")

            sendSmtpCommand(writer, "RCPT TO:<$recipient>")
            expectSmtpCode(readSmtpResponse(reader), setOf(250, 251), "RCPT TO")

            sendSmtpCommand(writer, "DATA")
            expectSmtpCode(readSmtpResponse(reader), setOf(354), "DATA")

            val mimeMessage = buildMimeMessage(fromAddress, recipient, subject, bodyText)
            writer.write(mimeMessage)
            writer.write("\r\n.\r\n")
            writer.flush()
            expectSmtpCode(readSmtpResponse(reader), setOf(250), "提交邮件内容")

            try {
                sendSmtpCommand(writer, "QUIT")
            } catch (_: Exception) {
            }

            Result.success("已通过 SMTP($host) 发送至 $recipient")
        } catch (e: Exception) {
            Result.failure(IOException("SMTP 发送失败: ${e.message ?: e.javaClass.simpleName}", e))
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    internal fun buildMimeMessage(
        from: String,
        to: String,
        subject: String,
        bodyText: String
    ): String {
        val encodedSubject = "=?UTF-8?B?${
            Base64.getEncoder().encodeToString(subject.toByteArray(StandardCharsets.UTF_8))
        }?="
        val rfcDate = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }.format(Date())
        val bodyBase64 = Base64.getMimeEncoder(76, "\r\n".toByteArray(StandardCharsets.US_ASCII))
            .encodeToString(bodyText.toByteArray(StandardCharsets.UTF_8))

        return buildString {
            append("From: <").append(from).append(">\r\n")
            append("To: <").append(to).append(">\r\n")
            append("Subject: ").append(encodedSubject).append("\r\n")
            append("Date: ").append(rfcDate).append("\r\n")
            append("MIME-Version: 1.0\r\n")
            append("Content-Type: text/plain; charset=UTF-8\r\n")
            append("Content-Transfer-Encoding: base64\r\n")
            append("\r\n")
            append(bodyBase64)
        }
    }

    private fun sendSmtpCommand(writer: BufferedWriter, command: String) {
        writer.write(command)
        writer.write("\r\n")
        writer.flush()
    }

    private fun readSmtpResponse(reader: BufferedReader): Pair<Int, String> {
        val lines = ArrayList<String>()
        var code = -1
        while (true) {
            val line = reader.readLine() ?: throw IOException("SMTP 连接提前断开")
            lines.add(line)
            if (line.length >= 3) {
                code = line.substring(0, 3).toIntOrNull() ?: code
            }
            if (line.length < 4 || line[3] == ' ') {
                break
            }
        }
        return code to lines.joinToString(" | ")
    }

    private fun expectSmtpCode(response: Pair<Int, String>, expected: Set<Int>, stage: String) {
        val (code, text) = response
        if (code !in expected) {
            throw IOException("$stage 失败 (SMTP $code: ${text.take(140)})")
        }
    }
}
