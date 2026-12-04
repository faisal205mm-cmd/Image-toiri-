package com.example.data.api

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import retrofit2.http.Body
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

enum class GeminiErrorType {
    MISSING_API_KEY,
    INVALID_API_KEY,
    PERMISSION_DENIED,
    QUOTA_EXCEEDED,
    NOT_FOUND,
    BAD_REQUEST,
    SERVER_ERROR,
    NETWORK_ERROR,
    UNKNOWN
}

data class GeminiErrorInfo(
    val errorType: GeminiErrorType,
    val title: String,
    val message: String,
    val httpCode: Int? = null,
    val rawMessage: String? = null
)

class GeminiStreamException(
    val httpCode: Int,
    val errorBody: String
) : IOException("HTTP $httpCode")

object GeminiErrorParser {
    fun parse(throwable: Throwable): GeminiErrorInfo {
        if (throwable is HttpException || throwable is GeminiStreamException) {
            val code = if (throwable is HttpException) throwable.code() else (throwable as GeminiStreamException).httpCode
            val rawErrorBody = if (throwable is HttpException) {
                try {
                    throwable.response()?.errorBody()?.string() ?: ""
                } catch (_: Exception) {
                    ""
                }
            } else {
                (throwable as GeminiStreamException).errorBody
            }

            var serverMessage: String? = null
            try {
                if (rawErrorBody.contains("\"message\"")) {
                    val match = Regex("\"message\"\\s*:\\s*\"([^\"]+)\"").find(rawErrorBody)
                    serverMessage = match?.groupValues?.getOrNull(1)
                }
            } catch (_: Exception) {}

            return when (code) {
                400 -> {
                    if (serverMessage?.contains("API key not valid", ignoreCase = true) == true ||
                        serverMessage?.contains("API_KEY_INVALID", ignoreCase = true) == true ||
                        rawErrorBody.contains("API_KEY_INVALID", ignoreCase = true) ||
                        rawErrorBody.contains("INVALID_ARGUMENT", ignoreCase = true) && rawErrorBody.contains("key", ignoreCase = true)
                    ) {
                        GeminiErrorInfo(
                            errorType = GeminiErrorType.INVALID_API_KEY,
                            title = "Invalid API Key",
                            message = "The Gemini API key provided is invalid or malformed. Please verify your API key from Google AI Studio.",
                            httpCode = 400,
                            rawMessage = serverMessage ?: rawErrorBody
                        )
                    } else {
                        GeminiErrorInfo(
                            errorType = GeminiErrorType.BAD_REQUEST,
                            title = "Bad Request (HTTP 400)",
                            message = serverMessage ?: "Invalid parameters sent to Gemini API.",
                            httpCode = 400,
                            rawMessage = serverMessage ?: rawErrorBody
                        )
                    }
                }
                403 -> {
                    GeminiErrorInfo(
                        errorType = GeminiErrorType.PERMISSION_DENIED,
                        title = "Permission Denied (HTTP 403)",
                        message = "Access to Gemini API was denied. Ensure Generative Language API is enabled and your API key has appropriate permissions in Google AI Studio.",
                        httpCode = 403,
                        rawMessage = serverMessage ?: rawErrorBody
                    )
                }
                404 -> {
                    GeminiErrorInfo(
                        errorType = GeminiErrorType.NOT_FOUND,
                        title = "Model Not Found (HTTP 404)",
                        message = "The requested Gemini model is currently not available or endpoint moved.",
                        httpCode = 404,
                        rawMessage = serverMessage ?: rawErrorBody
                    )
                }
                429 -> {
                    GeminiErrorInfo(
                        errorType = GeminiErrorType.QUOTA_EXCEEDED,
                        title = "Rate Limit / Quota Exceeded (HTTP 429)",
                        message = serverMessage ?: "Google AI Studio rate limit reached (RESOURCE_EXHAUSTED). Free tier allows limited requests per minute.",
                        httpCode = 429,
                        rawMessage = serverMessage ?: rawErrorBody
                    )
                }
                in 500..599 -> {
                    GeminiErrorInfo(
                        errorType = GeminiErrorType.SERVER_ERROR,
                        title = "Server Error (HTTP $code)",
                        message = "Google Gemini servers are temporarily busy or unavailable. Please try again in a few moments.",
                        httpCode = code,
                        rawMessage = serverMessage ?: rawErrorBody
                    )
                }
                else -> {
                    GeminiErrorInfo(
                        errorType = GeminiErrorType.UNKNOWN,
                        title = "API Error (HTTP $code)",
                        message = serverMessage ?: "Received unexpected HTTP response from Gemini API.",
                        httpCode = code,
                        rawMessage = serverMessage ?: rawErrorBody
                    )
                }
            }
        } else if (throwable is UnknownHostException || throwable is ConnectException || throwable is SocketTimeoutException || throwable is IOException) {
            return GeminiErrorInfo(
                errorType = GeminiErrorType.NETWORK_ERROR,
                title = "Network Connection Error",
                message = "Unable to connect to Google Gemini. Please check your internet connection and try again.",
                httpCode = null,
                rawMessage = throwable.localizedMessage ?: "Network error"
            )
        } else {
            return GeminiErrorInfo(
                errorType = GeminiErrorType.UNKNOWN,
                title = "Unexpected Error",
                message = throwable.localizedMessage ?: "An unexpected error occurred while communicating with Gemini API.",
                httpCode = null,
                rawMessage = throwable.localizedMessage ?: "Unknown error"
            )
        }
    }
}

interface GeminiApiService {
    @POST("v1beta/models/{model}:generateContent")
    suspend fun generateContent(
        @Path("model") model: String,
        @Query("key") apiKey: String,
        @Body request: GeminiRequest
    ): GeminiResponse
}

object GeminiClient {
    private const val BASE_URL = "https://generativelanguage.googleapis.com/"

    const val MODEL_FLASH = "gemini-2.5-flash"
    const val MODEL_PRO = "gemini-2.5-pro"
    const val MODEL_FLASH_LITE = "gemini-2.5-flash-lite"

    private val loggingInterceptor = HttpLoggingInterceptor().apply {
        level = HttpLoggingInterceptor.Level.BASIC
    }

    private val streamLoggingInterceptor = HttpLoggingInterceptor().apply {
        level = HttpLoggingInterceptor.Level.HEADERS
    }

    private val connectionPool = okhttp3.ConnectionPool(8, 5, TimeUnit.MINUTES)

    private val okHttpClient = OkHttpClient.Builder()
        .connectionPool(connectionPool)
        .retryOnConnectionFailure(true)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .addInterceptor(loggingInterceptor)
        .build()

    private val streamingHttpClient = OkHttpClient.Builder()
        .connectionPool(connectionPool)
        .retryOnConnectionFailure(true)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .addInterceptor(streamLoggingInterceptor)
        .build()

    private val moshi = Moshi.Builder()
        .add(KotlinJsonAdapterFactory())
        .build()

    private val requestAdapter = moshi.adapter(GeminiRequest::class.java)
    private val responseAdapter = moshi.adapter(GeminiResponse::class.java)

    val apiService: GeminiApiService by lazy {
        Retrofit.Builder()
            .baseUrl(BASE_URL)
            .client(okHttpClient)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(GeminiApiService::class.java)
    }

    /**
     * Streams tokens from Gemini API in real time using SSE (`alt=sse`).
     * Calls [onChunk] incrementally for each non-empty text chunk and returns the full accumulated text.
     */
    fun streamGenerateContent(
        model: String,
        apiKey: String,
        request: GeminiRequest,
        isActiveCheck: () -> Boolean = { true },
        onChunk: (String) -> Unit
    ): String {
        val jsonBody = requestAdapter.toJson(request)
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val body = jsonBody.toRequestBody(mediaType)
        val url = "${BASE_URL}v1beta/models/$model:streamGenerateContent?alt=sse&key=$apiKey"

        val httpRequest = okhttp3.Request.Builder()
            .url(url)
            .post(body)
            .addHeader("Accept", "text/event-stream")
            .build()

        val call = streamingHttpClient.newCall(httpRequest)
        val accumulated = StringBuilder()

        call.execute().use { response ->
            if (!response.isSuccessful) {
                val errBody = try {
                    response.body?.string() ?: ""
                } catch (_: Exception) {
                    ""
                }
                throw GeminiStreamException(response.code, errBody)
            }

            val responseBody = response.body ?: return ""
            responseBody.charStream().buffered().use { reader ->
                val dataBuffer = StringBuilder()
                while (isActiveCheck()) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("data:")) {
                        val payload = line.removePrefix("data:").trim()
                        if (payload == "[DONE]") break
                        if (dataBuffer.isNotEmpty()) dataBuffer.append('\n')
                        dataBuffer.append(payload)
                    } else if (line.isBlank() && dataBuffer.isNotEmpty()) {
                        val jsonPayload = dataBuffer.toString()
                        dataBuffer.setLength(0)
                        extractChunkText(jsonPayload)?.let { chunk ->
                            if (chunk.isNotEmpty()) {
                                accumulated.append(chunk)
                                onChunk(chunk)
                            }
                        }
                    }
                }
                if (!isActiveCheck()) {
                    call.cancel()
                } else if (dataBuffer.isNotEmpty()) {
                    extractChunkText(dataBuffer.toString())?.let { chunk ->
                        if (chunk.isNotEmpty()) {
                            accumulated.append(chunk)
                            onChunk(chunk)
                        }
                    }
                }
            }
        }
        return accumulated.toString()
    }

    private fun extractChunkText(jsonPayload: String): String? {
        return try {
            val parsed = responseAdapter.fromJson(jsonPayload)
            val parts = parsed?.candidates?.firstOrNull()?.content?.parts ?: return null
            buildString {
                parts.forEach { part ->
                    part.text?.let { append(it) }
                }
            }.ifEmpty { null }
        } catch (_: Exception) {
            null
        }
    }
}


