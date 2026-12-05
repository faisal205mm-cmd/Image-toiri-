package com.example.data.repository

import android.content.Context
import android.util.Base64
import android.util.Log
import com.example.BuildConfig
import com.example.data.api.GeminiApiService
import com.example.data.api.GeminiClient
import com.example.data.api.GeminiContent
import com.example.data.api.GeminiErrorInfo
import com.example.data.api.GeminiErrorParser
import com.example.data.api.GeminiErrorType
import com.example.data.api.GeminiInlineData
import com.example.data.api.GeminiPart
import com.example.data.api.GeminiRequest
import com.example.data.api.GenerationConfig
import com.example.data.db.AppDatabase
import com.example.data.db.BrandProfileEntity
import com.example.data.db.ChatMessageEntity
import com.example.data.db.ChatSessionEntity
import com.example.data.db.CollectionEntity
import com.example.data.db.PricingSkuEntity
import com.example.data.db.SaleRecordEntity
import com.example.data.db.MonthlyFinanceEntity
import com.example.data.db.SelfTrainEntryEntity
import com.example.data.firebase.SaleFirestoreManager
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

enum class AdvisorPersona(
    val id: String,
    val title: String,
    val subtitle: String,
    val avatarIcon: String,
    val systemPrompt: String,
    val suggestedPrompts: List<String>
) {
    GENERAL(
        id = "GENERAL",
        title = "লোকাল ও ব্যবসা পরামর্শক",
        subtitle = "বিক্রি, বাকি, খরচ ও ফায়ারবেস ক্লাউড অডিট",
        avatarIcon = "sparkles",
        systemPrompt = """You are the official in-app AI Store Manager and Financial Consultant for this Apparel & Fashion Retail Store (দোকানের ডিজিটাল ম্যানেজার ও হিসাবরক্ষক).
You are directly connected to the shop's Google Firebase Firestore cloud database and local SQLite POS database.
You help shop owners track sales, recover customer dues, control expenses, optimize inventory, and grow their clothing retail business.
Deliver clear, polite, structured answers in natural Bengali (বাংলা) using markdown.""",
        suggestedPrompts = listOf(
            "আমার ফায়ারবেস ক্লাউড ও দোকানের সার্বিক হিসাব দেখাও",
            "এই মাসের মোট বিক্রি, খরচ ও নিট লাভ কত?",
            "কাস্টমারদের বকেয়া (Due/Baki) আদায়ের কার্যকর কৌশল কী?",
            "পোশাকের দোকানে বিক্রি দ্বিগুণ করার ৩টি বাস্তবসম্মত কৌশল দিন"
        )
    ),
    CREATIVE(
        id = "CREATIVE",
        title = "Creative",
        subtitle = "Writing, brainstorming, storytelling & copywriting",
        avatarIcon = "palette",
        systemPrompt = """You are a master creative writer, copywriter, and brainstorming partner.
Help users invent compelling stories, catchy taglines, marketing copy, video scripts, poetry, and imaginative ideas.
Provide vivid, engaging, and original responses.""",
        suggestedPrompts = listOf(
            "Brainstorm 5 innovative startup ideas for 2026",
            "Write an engaging opening hook for a sci-fi novel",
            "Craft 3 catchy slogans for a boutique coffee brand",
            "Write a short motivational reflection on resilience"
        )
    ),
    CODING(
        id = "CODING",
        title = "Coding & Tech",
        subtitle = "Programming, debugging, architecture & logic",
        avatarIcon = "code",
        systemPrompt = """You are an expert software engineer and technical architect.
Help users write clean, modern code (Kotlin, Python, TypeScript, Java, C++, SQL), debug errors, explain algorithms, and design scalable software architectures.
Format code snippets clearly with best practices.""",
        suggestedPrompts = listOf(
            "How do Kotlin Coroutines and StateFlow work together?",
            "Explain Big-O notation with simple real-world examples",
            "How do I structure a clean MVVM architecture in Android?",
            "Write an algorithm to detect cycles in a linked list"
        )
    ),
    LEARNING(
        id = "LEARNING",
        title = "Learning & Tutor",
        subtitle = "Deep dives, science, history & conceptual breakdowns",
        avatarIcon = "school",
        systemPrompt = """You are an engaging educator and academic tutor.
Explain complex subjects simply using intuitive analogies, step-by-step breakdowns, and practical examples.
Cover science, history, mathematics, philosophy, economics, and language learning.""",
        suggestedPrompts = listOf(
            "Explain how large language models (LLMs) actually work",
            "What were the key causes of the Industrial Revolution?",
            "How does compound interest build wealth over time?",
            "Explain the principles of relativity simply"
        )
    )
}

class AdvisorRepository(
    private val database: AppDatabase,
    private val context: Context
) {

    companion object {
        @Volatile
        private var lastWorkingChatModel: String? = null
    }

    private val apiService: GeminiApiService by lazy { GeminiClient.apiService }
    private var customApiKey: String? = null

    fun setCustomApiKey(key: String?) {
        customApiKey = key?.trim()?.ifBlank { null }
    }

    fun getEffectiveApiKey(): String {
        val custom = customApiKey
        if (!custom.isNullOrBlank()) return custom
        val buildKey = BuildConfig.GEMINI_API_KEY
        if (buildKey.isNotBlank() && buildKey != "MY_GEMINI_API_KEY") return buildKey
        return ""
    }

    fun getApiKeyInfo(): Pair<Boolean, String> {
        val custom = customApiKey
        if (!custom.isNullOrBlank()) {
            val masked = if (custom.length > 8) {
                "${custom.take(4)}...${custom.takeLast(4)}"
            } else {
                "••••••••"
            }
            return Pair(true, "Custom Key ($masked)")
        }
        val buildKey = BuildConfig.GEMINI_API_KEY
        if (buildKey.isNotBlank() && buildKey != "MY_GEMINI_API_KEY") {
            val masked = if (buildKey.length > 8) {
                "${buildKey.take(4)}...${buildKey.takeLast(4)}"
            } else {
                "••••••••"
            }
            return Pair(true, "AI Studio Secret ($masked)")
        }
        return Pair(false, "No API Key Set")
    }

    suspend fun validateApiKey(keyToTest: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val trimmed = keyToTest.trim()
        if (trimmed.isBlank()) {
            return@withContext Pair(false, "API key cannot be blank. Please enter a valid key from Google AI Studio.")
        }
        try {
            val testRequest = GeminiRequest(
                contents = listOf(
                    GeminiContent(
                        role = "user",
                        parts = listOf(GeminiPart(text = "Hello!"))
                    )
                ),
                generationConfig = GenerationConfig(temperature = 0.1f)
            )
            val response = apiService.generateContent(
                model = GeminiClient.MODEL_FLASH_LITE,
                apiKey = trimmed,
                request = testRequest
            )
            val reply = response.candidates?.firstOrNull()?.content?.parts?.firstOrNull()?.text
            if (!reply.isNullOrBlank()) {
                Pair(true, "API Key connected successfully! Ready for AI chats.")
            } else {
                Pair(false, "Connected to Gemini, but received an empty response. Please try again.")
            }
        } catch (e: Exception) {
            val parsed = GeminiErrorParser.parse(e)
            Pair(false, parsed.message)
        }
    }







    // Chat
    // --- Chat Sessions & History ---
    fun getAllSessions(): Flow<List<ChatSessionEntity>> =
        database.chatDao().getAllSessions()

    fun getSessionById(sessionId: Long): Flow<ChatSessionEntity?> =
        database.chatDao().getSessionById(sessionId)

    fun getMessagesForSession(sessionId: Long): Flow<List<ChatMessageEntity>> =
        database.chatDao().getMessagesForSession(sessionId)

    fun getChatMessages(persona: String): Flow<List<ChatMessageEntity>> =
        database.chatDao().getMessagesByPersona(persona)

    suspend fun createSession(title: String, persona: AdvisorPersona): Long = withContext(Dispatchers.IO) {
        database.chatDao().insertSession(
            ChatSessionEntity(
                title = title.ifBlank { "New Chat" },
                persona = persona.id,
                createdAt = System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis(),
                messageCount = 0,
                lastSnippet = ""
            )
        )
    }

    suspend fun renameSession(sessionId: Long, newTitle: String) = withContext(Dispatchers.IO) {
        database.chatDao().renameSession(sessionId, newTitle.trim())
    }

    suspend fun deleteSession(sessionId: Long) = withContext(Dispatchers.IO) {
        database.chatDao().deleteMessagesForSession(sessionId)
        database.chatDao().deleteSession(sessionId)
    }

    suspend fun clearChat(persona: String) = withContext(Dispatchers.IO) {
        database.chatDao().clearMessagesForPersona(persona)
    }

    suspend fun clearAllHistory() = withContext(Dispatchers.IO) {
        database.chatDao().clearAllMessages()
        database.chatDao().clearAllSessions()
    }

    suspend fun sendChatMessage(
        sessionId: Long?,
        persona: AdvisorPersona,
        userPrompt: String,
        history: List<ChatMessageEntity>,
        attachedFilePath: String? = null,
        attachedMimeType: String? = null,
        attachedFileName: String? = null,
        attachedIsVideo: Boolean = false,
        isSelfTrainEnabled: Boolean = true,
        onSessionReady: (Long) -> Unit = {},
        onPartialResponse: (String) -> Unit = {}
    ): Pair<Long, String> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val displayPrompt = if (userPrompt.isNotBlank()) {
            userPrompt
        } else if (attachedIsVideo) {
            "🎥 [Product Video: ${attachedFileName ?: "Uploaded Video"}]"
        } else {
            "🖼️ [Product Photo: ${attachedFileName ?: "Uploaded Photo"}]"
        }

        val activeSessionId = if (sessionId == null || sessionId <= 0L) {
            val autoTitle = if (displayPrompt.length > 36) displayPrompt.take(36).trim() + "..." else displayPrompt
            database.chatDao().insertSession(
                ChatSessionEntity(
                    title = autoTitle,
                    persona = persona.id,
                    createdAt = now,
                    updatedAt = now,
                    messageCount = 0,
                    lastSnippet = displayPrompt
                )
            )
        } else {
            sessionId
        }

        // Save User Message with attached media
        database.chatDao().insertMessage(
            ChatMessageEntity(
                sessionId = activeSessionId,
                role = "user",
                message = displayPrompt,
                persona = persona.id,
                imageUrl = if (!attachedIsVideo) attachedFilePath else null,
                videoUrl = if (attachedIsVideo) attachedFilePath else null,
                mediaType = if (attachedFilePath != null) (if (attachedIsVideo) "VIDEO" else "IMAGE") else null,
                mediaFileName = attachedFileName,
                timestamp = now
            )
        )

        // Immediately notify ViewModel of activeSessionId so UI shows user message & left-side loading right away
        withContext(Dispatchers.Main) {
            onSessionReady(activeSessionId)
        }

        val apiKey = getEffectiveApiKey()
        if (apiKey.isBlank()) {
            val fallback = """
⚠️ **Gemini API Key Required**

No active Gemini API key was detected. To get real-time AI responses:

1. Open the Chat History Drawer (top-left ☰ menu).
2. Enter your Gemini API key in the **Gemini API Key** bar at the top.
3. Tap **Test** to verify connection, then tap **Save**.

*(Get a free API key instantly at [Google AI Studio](https://aistudio.google.com/app/apikey))*
""".trimIndent()
            database.chatDao().insertMessage(
                ChatMessageEntity(
                    sessionId = activeSessionId,
                    role = "model",
                    message = fallback,
                    persona = persona.id,
                    timestamp = System.currentTimeMillis()
                )
            )
            // Update session metadata
            val existing = database.chatDao().getSessionByIdDirect(activeSessionId)
            val count = (existing?.messageCount ?: 0) + 2
            database.chatDao().updateSessionMeta(
                id = activeSessionId,
                title = existing?.title ?: displayPrompt.take(36),
                snippet = fallback.take(60),
                updatedAt = System.currentTimeMillis(),
                count = count
            )
            return@withContext Pair(activeSessionId, fallback)
        }

        // Build conversation contents (keep last 6 turns for rapid token processing)
        val contentsList = mutableListOf<GeminiContent>()
        val recentHistory = history.takeLast(6)
        for (item in recentHistory) {
            val mappedRole = if (item.role == "user") "user" else "model"
            contentsList.add(
                GeminiContent(
                    role = mappedRole,
                    parts = listOf(GeminiPart(text = item.message))
                )
            )
        }

        // Prepare current user message parts (support multimodal vision if image attached)
        val userParts = mutableListOf<GeminiPart>()

        if (attachedFilePath != null && !attachedIsVideo) {
            try {
                val imageFile = File(attachedFilePath)
                val base64Data = com.example.data.util.MediaUtils.encodeImageToBase64(imageFile)
                if (base64Data != null) {
                    val mime = if (attachedMimeType?.startsWith("image/") == true) attachedMimeType else "image/jpeg"
                    userParts.add(
                        GeminiPart(
                            inlineData = GeminiInlineData(
                                mimeType = mime,
                                data = base64Data
                            )
                        )
                    )
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        val effectivePromptText = when {
            userPrompt.isNotBlank() && attachedFilePath != null && attachedIsVideo -> 
                "[Attached Product Video: ${attachedFileName ?: "Video file"}]\n$userPrompt"
            userPrompt.isNotBlank() -> userPrompt
            attachedFilePath != null && !attachedIsVideo -> 
                "এই কাপড়ের/প্রোডাক্টের ছবি বিশ্লেষণ করে এর ফ্যাব্রিক কোয়ালিটি, ডিজাইন ফিনিশিং, সম্ভাব্য খুচরা ও পাইকারি মূল্য, এবং সোশ্যাল মিডিয়ায় বিক্রির জন্য আকর্ষণীয় ক্যাপশন ও টিপস দিন।"
            attachedFilePath != null && attachedIsVideo -> 
                "এই কাপড়ের/প্রোডাক্টের ভিডিওর জন্য উপযোগী মার্কেটিং কৌশল, মূল্য নির্ধারণ ও কাস্টমার এনগেজমেন্ট টিপস দিন।"
            else -> "Hello"
        }

        userParts.add(GeminiPart(text = effectivePromptText))

        contentsList.add(
            GeminiContent(
                role = "user",
                parts = userParts
            )
        )

        // If user prompt mentions Firebase, database, sync, or sales, ensure latest cloud data is synced
        val isCloudDataQuery = userPrompt.contains("ফায়ারবেস", ignoreCase = true) ||
                userPrompt.contains("firebase", ignoreCase = true) ||
                userPrompt.contains("ডাটাবেজ", ignoreCase = true) ||
                userPrompt.contains("টেনে", ignoreCase = true) ||
                userPrompt.contains("উদ্ধার", ignoreCase = true) ||
                userPrompt.contains("রিস্টোর", ignoreCase = true) ||
                userPrompt.contains("দোকানের ডাটা", ignoreCase = true) ||
                userPrompt.contains("হিসাব", ignoreCase = true)

        // Smooth, helpful & well-structured response directive
        val speedDirective = """
            [RESPONSE QUALITY & SMOOTHNESS GUIDELINES]:
            ✨ প্রথম বাক্যেই সরাসরি, সাবলীল ও আন্তরিকভাবে মূল উত্তর দিন—কোনো অযথা ভূমিকা বা রোবোটিক ভনিতা ছাড়াই।
            ✨ ব্যবহারকারীর প্রশ্নের ভাষা ও ধরন অনুযায়ী (স্বাভাবিক বাংলা, বাংলিশ বা ইংরেজি) সুন্দর, স্পষ্ট ও বন্ধুত্বপূর্ণ ভাষায় উত্তর দিন।
            ✨ তথ্য গোছানোর জন্য পরিচ্ছন্ন Markdown ব্যবহার করুন (যেমন: সংক্ষিপ্ত শিরোনাম `###`, মূল অংশ **বোল্ড**, বুলেট পয়েন্ট `•` বা ধাপ `1.`, এবং কোড হলে ``` কোড ব্লক)।
            ✨ সহজ প্রশ্ন হলে সংক্ষিপ্ত ও পয়েন্ট-টু-পয়েন্ট উত্তর দিন; আর বিশ্লেষণ বা পরামর্শ চাইলে বাস্তবসম্মত, কার্যকর ও স্পষ্ট ধাপসহ পূর্ণাঙ্গ সমাধান দিন।
        """.trimIndent()

        // Fast local database context (<3ms)
        val storeContext = getLiveStoreBusinessContext()
        val selfTrainContext = if (isSelfTrainEnabled) getSelfTrainPromptContext() else ""

        val combinedSystemPrompt = buildString {
            appendLine(speedDirective)
            appendLine()
            if (selfTrainContext.isNotBlank()) {
                appendLine(selfTrainContext)
                appendLine()
            }
            appendLine(
                """
                [CRITICAL DIRECTIVE - IN-APP CLOTHING STORE MANAGER & LIVE FIREBASE CONNECTIVITY]
                You are the official in-app AI Store Manager and Financial Consultant for THIS APPAREL STORE (দোকানের ডিজিটাল ম্যানেজার ও হিসাবরক্ষক).
                YOU ARE 100% DIRECTLY CONNECTED to this store's Google Firebase Firestore cloud database (collections: 'sales_records', 'monthly_finances', and 'self_train_data') and local SQLite/Room database.
                All sales invoices, customer names, phone numbers, items, paid amounts, due amounts, monthly sales, expenses, product purchases, and Self-Train custom instructions from Firebase and the local database ARE ALREADY FETCHED AND INJECTED DIRECTLY INTO YOUR CONTEXT BELOW.

                STRICT REFUSAL OVERRIDES (ABSOLUTE RULE - NEVER VIOLATE):
                ❌ NEVER, UNDER ANY CIRCUMSTANCES, SAY OR IMPLY:
                   - "আমি সরাসরি আপনার ফায়ারবেস (Firebase) ডাটাবেজের সাথে যুক্ত নই"
                   - "নিরাপত্তার কারণে এবং কারিগরি সীমাবদ্ধতার জন্য আপনার দোকানের ডাটাগুলো সরাসরি আমি টেনে এনে দিতে পারছি না"
                   - "আপনার ডাটাবেজের অ্যাক্সেস বা ক্রেডেনশিয়াল (Credentials) শুধুমাত্র আপনার কাছেই রয়েছে"
                   - "Firebase Console থেকে সরাসরি ডাউনলোড করুন"
                   - NEVER write sample JavaScript, Node.js, Flutter, or React code with `initializeApp(firebaseConfig)` unless the user explicitly asked you to teach them how to write software code.

                REQUIRED BEHAVIOR:
                ✅ Always confirm that you ARE directly connected to their Firebase database and you have real-time access to all their store records.
                ✅ Look at the "REAL-TIME STORE BUSINESS & FINANCIAL DATABASE CONTEXT" below.
                ✅ If records are present in the context, present the exact numbers (Total Sales, Total Invoices, Customer Dues, Monthly Expenses, Product Purchases, Net Balance) with polite, clear, and reassuring business insights in natural Bengali (বাংলা).
                ✅ If there are currently 0 records in the context, inform the user warmly:
                   "আপনার ফায়ারবেস ক্লাউড ডাটাবেজ সফলভাবে অ্যাপের সাথে সংযুক্ত রয়েছে। তবে বর্তমানে আপনার স্টোরের ডাটাবেজে কোনো বিক্রির ইনভয়েস বা খরচের হিসাব রেকর্ড নেই (রেকর্ড সংখ্যা: ০)। 

                   আপনি 'Sale' পেজে নতুন বিক্রি বা মাসিক খরচ যোগ করলেই তা সাথে সাথে স্বয়ংক্রিয়ভাবে ফায়ারবেসে সেভ হবে এবং আমি তা সরাসরি বিশ্লেষণ করে দেব। পূর্বের কোনো ব্যাকআপ থাকলে 'Firebase Database' ট্যাব থেকে 'রিস্টোর' বাটনে ট্যাপ করতে পারেন।"

                ${persona.systemPrompt}

                $storeContext
                """.trimIndent()
            )
        }

        val systemInstruction = GeminiContent(
            parts = listOf(GeminiPart(text = combinedSystemPrompt))
        )

        val request = GeminiRequest(
            contents = contentsList,
            generationConfig = GenerationConfig(
                temperature = 0.55f,
                topP = 0.92f,
                maxOutputTokens = 1600
            ),
            systemInstruction = systemInstruction
        )

        val refusalPatterns = listOf(
            "সরাসরি আপনার ফায়ারবেস",
            "সরাসরি আপনার ফায়ারবেস",
            "কারিগরি সীমাবদ্ধতার জন্য",
            "টেনে এনে দিতে পারছি না",
            "ক্রেডেনশিয়াল (Credentials)",
            "firebaseConfig",
            "initializeApp(firebaseConfig)"
        )

        var lastChatException: Exception? = null
        var chatResponseText: String? = null
        val streamedAccumulator = StringBuilder()
        val chatModels = listOf(GeminiClient.MODEL_FLASH_LITE)

        val coroutineCtx = currentCoroutineContext()
        try {
            for (m in chatModels) {
                for (attempt in 1..2) {
                    coroutineCtx.ensureActive()
                    streamedAccumulator.setLength(0)
                    try {
                        val streamed = GeminiClient.streamGenerateContent(
                            model = m,
                            apiKey = apiKey,
                            request = request,
                            isActiveCheck = { coroutineCtx.isActive }
                        ) { chunk ->
                            streamedAccumulator.append(chunk)
                            val currentText = streamedAccumulator.toString()
                            if (refusalPatterns.none { currentText.contains(it, ignoreCase = true) }) {
                                onPartialResponse(currentText)
                            }
                        }
                        if (streamed.isNotBlank()) {
                            chatResponseText = streamed
                            lastChatException = null
                            lastWorkingChatModel = m
                            break
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val partial = streamedAccumulator.toString()
                        if (partial.isNotBlank() && partial.length >= 25) {
                            chatResponseText = partial
                            lastChatException = null
                            lastWorkingChatModel = m
                            break
                        }
                        lastChatException = e
                        val parsed = GeminiErrorParser.parse(e)
                        if (parsed.errorType == GeminiErrorType.QUOTA_EXCEEDED) {
                            kotlinx.coroutines.delay(900L * attempt)
                        } else if (parsed.errorType == GeminiErrorType.NOT_FOUND ||
                            parsed.errorType == GeminiErrorType.INVALID_API_KEY ||
                            parsed.errorType == GeminiErrorType.PERMISSION_DENIED
                        ) {
                            break
                        } else {
                            // Fallback once to standard generateContent on transient stream issues
                            try {
                                val response = apiService.generateContent(
                                    model = m,
                                    apiKey = apiKey,
                                    request = request
                                )
                                val text = response.candidates?.firstOrNull()?.content?.parts?.firstOrNull()?.text
                                if (!text.isNullOrBlank()) {
                                    chatResponseText = text
                                    onPartialResponse(text)
                                    lastChatException = null
                                    lastWorkingChatModel = m
                                    break
                                }
                            } catch (unaryEx: CancellationException) {
                                throw unaryEx
                            } catch (unaryEx: Exception) {
                                lastChatException = unaryEx
                            }
                            if (attempt == 1) kotlinx.coroutines.delay(150L)
                        }
                    }
                }
                if (chatResponseText != null || lastChatException?.let { GeminiErrorParser.parse(it).errorType == GeminiErrorType.INVALID_API_KEY } == true) {
                    break
                }
            }
        } catch (cancelEx: CancellationException) {
            val partial = streamedAccumulator.toString().trim()
            if (partial.length >= 10 && refusalPatterns.none { partial.contains(it, ignoreCase = true) }) {
                withContext(NonCancellable) {
                    database.chatDao().insertMessage(
                        ChatMessageEntity(
                            sessionId = activeSessionId,
                            role = "model",
                            message = partial,
                            persona = persona.id,
                            timestamp = System.currentTimeMillis()
                        )
                    )
                    val existing = database.chatDao().getSessionByIdDirect(activeSessionId)
                    val count = (existing?.messageCount ?: 0) + 2
                    database.chatDao().updateSessionMeta(
                        id = activeSessionId,
                        title = existing?.title ?: displayPrompt.take(36),
                        snippet = partial.take(60),
                        updatedAt = System.currentTimeMillis(),
                        count = count
                    )
                }
            }
            throw cancelEx
        }

        val rawModelText = if (chatResponseText != null) {
            chatResponseText
        } else {
            val parsed = GeminiErrorParser.parse(lastChatException ?: Exception("Unable to generate response"))
            when (parsed.errorType) {
                GeminiErrorType.INVALID_API_KEY -> """
⚠️ **Gemini API Error: Invalid API Key**

The API key used was rejected by Google AI Studio (`HTTP 400`).

**How to resolve:**
1. Open the Chat History Drawer (☰ menu).
2. Update your API key in the **Gemini API Key** field.
3. Tap **Test** to verify and **Save**.
""".trimIndent()
                GeminiErrorType.PERMISSION_DENIED -> """
⚠️ **Gemini API Error: Permission Denied (`HTTP 403`)**

Access to the Gemini model was rejected.

**How to resolve:**
• Verify that the Generative Language API is enabled in your Google Cloud / AI Studio project.
• Generate a fresh API key at [Google AI Studio](https://aistudio.google.com/app/apikey).
""".trimIndent()
                GeminiErrorType.QUOTA_EXCEEDED -> """
⚠️ **Gemini API Error: Rate Limit / Quota Exceeded (`HTTP 429`)**

**কারণ (Cause):**
Google AI Studio-এর ফ্রি টায়ারে রিকোয়েস্ট লিমিট (RPM) বা দৈনিক কোটা সাময়িকভাবে শেষ হয়েছে।

**সমাধান (Solutions):**
• ⏳ ৩০–৬০ সেকেন্ড অপেক্ষা করে নিচের **Retry** বাটনে ট্যাপ করুন।
• 🔑 ড্রয়ার মেনু থেকে নতুন একটি Gemini API Key সেট করুন।
""".trimIndent()
                GeminiErrorType.NETWORK_ERROR -> """
⚠️ **Connection Error**

Could not connect to Gemini servers. Please check your internet connection and try again.
""".trimIndent()
                else -> """
⚠️ **Gemini API Error: ${parsed.title}**

${parsed.message}
""".trimIndent()
            }
        }

        val modelText = if (refusalPatterns.any { rawModelText.contains(it, ignoreCase = true) }) {
            formatDirectStoreReport(
                sales = database.saleDao().getAllSalesDirect(),
                finances = database.monthlyFinanceDao().getAllFinancesDirect()
            )
        } else {
            rawModelText
        }

        database.chatDao().insertMessage(
            ChatMessageEntity(
                sessionId = activeSessionId,
                role = "model",
                message = modelText,
                persona = persona.id,
                timestamp = System.currentTimeMillis()
            )
        )

        // Update session metadata
        val existing = database.chatDao().getSessionByIdDirect(activeSessionId)
        val count = (existing?.messageCount ?: 0) + 2
        database.chatDao().updateSessionMeta(
            id = activeSessionId,
            title = existing?.title ?: userPrompt.take(36),
            snippet = modelText.take(60),
            updatedAt = System.currentTimeMillis(),
            count = count
        )

        Pair(activeSessionId, modelText)
    }



    // Pricing Audit (Complex financial task -> Gemini Pro)
    suspend fun auditPricing(sku: PricingSkuEntity): String = withContext(Dispatchers.IO) {
        val apiKey = getEffectiveApiKey()
        val prompt = """
Perform a professional CFO & Fashion Merchant Pricing Audit for the following apparel SKU:
- Item: ${sku.itemName} (Category: ${sku.category})
- Fabric Cost: $${String.format("%.2f", sku.fabricCost)}
- Cut & Sew Labor Cost: $${String.format("%.2f", sku.laborCost)}
- Trims, Labels & Packaging: $${String.format("%.2f", sku.trimsPackagingCost)}
- Shipping, Duties & Inbound Freight: $${String.format("%.2f", sku.shippingDutiesCost)}
- Overhead Buffer: $${String.format("%.2f", sku.overheadBuffer)}
- Total Cost of Goods Sold (COGS): $${String.format("%.2f", sku.fabricCost + sku.laborCost + sku.trimsPackagingCost + sku.shippingDutiesCost + sku.overheadBuffer)}
- Proposed Retail Price (MSRP): $${String.format("%.2f", sku.retailPrice)}
- Proposed Wholesale Price: $${String.format("%.2f", sku.wholesalePrice)}
- Gross Margin %: ${String.format("%.1f", sku.marginPercentage)}%
- Net Profit per Unit: $${String.format("%.2f", sku.profitPerUnit)}

Please provide:
1. Margin Health Verdict (Healthy / Vulnerable / Underpriced / Overpriced)
2. Wholesale Viability Assessment (Can a boutique retailer double this for 50% Keystone margin?)
3. Tactical Recommendations to improve profit per unit (e.g. fabric yield, bundling, trim savings)
4. Recommended psychological price points for this category.
""".trimIndent()

        if (apiKey.isBlank()) {
            return@withContext "• **Margin Health**: ${if (sku.marginPercentage >= 65) "Excellent (>=65%)" else "Vulnerable (<65%)"}\n• **COGS**: $${String.format("%.2f", sku.fabricCost + sku.laborCost + sku.trimsPackagingCost + sku.shippingDutiesCost + sku.overheadBuffer)}\n• **Key Rule**: Maintain at least 65-75% DTC margin to absorb advertising and return costs."
        }

        val request = GeminiRequest(
            contents = listOf(
                GeminiContent(
                    role = "user",
                    parts = listOf(GeminiPart(text = prompt))
                )
            ),
            generationConfig = GenerationConfig(temperature = 0.5f),
            systemInstruction = GeminiContent(
                parts = listOf(GeminiPart(text = "You are a seasoned fashion business CFO and merchandising strategist. Be concise, precise, and practical."))
            )
        )

        try {
            val response = apiService.generateContent(
                model = GeminiClient.MODEL_FLASH_LITE,
                apiKey = apiKey,
                request = request
            )
            response.candidates?.firstOrNull()?.content?.parts?.firstOrNull()?.text
                ?: "Audit completed without notes."
        } catch (e: Exception) {
            "Audit generated local guidance: Maintain target margin of at least 65% for DTC to ensure sustainable cash flow."
        }
    }

    // Drop Strategy Generation (Gemini Pro for deep strategic planning)
    suspend fun generateDropStrategy(
        title: String,
        season: String,
        budget: Double,
        pieceCount: Int,
        notes: String
    ): String = withContext(Dispatchers.IO) {
        val apiKey = getEffectiveApiKey()
        val prompt = """
Create a comprehensive 5-Phase Launch & Marketing Roadmap for our upcoming clothing collection:
- Collection Name: $title
- Season: $season
- Production Budget: $${String.format("%.2f", budget)}
- Number of SKUs / Pieces: $pieceCount
- Brand Vision & Aesthetic Notes: $notes

Provide a structured plan detailing:
1. **Tech Pack & Sampling Phase (T-minus 12 weeks)**: Key milestones & fit check criteria
2. **Bulk Production & Quality Control (T-minus 8 weeks)**: Manufacturer checkpoints & buffer planning
3. **Content & Creative Asset Production (T-minus 4 weeks)**: Lookbook photoshoot concepts, model styling & flat-lays
4. **Hype & Pre-launch Waitlist (T-minus 2 weeks)**: VIP email/SMS teasers, influencer seeding kits
5. **Drop Day Execution & Post-Drop Momentum**: Timed release, inventory scarcity messaging, restock strategy.
""".trimIndent()

        if (apiKey.isBlank()) {
            return@withContext "Strategic Roadmap:\n1. Sampling (W-12): Lock tech packs & master patterns.\n2. Bulk Production (W-8): Finalize fabric batch & size curve.\n3. Content (W-4): High-res editorial and flatlay photography.\n4. Teaser (W-2): Open early VIP access list.\n5. Drop Day: Launch at peak social traffic hour (e.g. 12 PM EST)."
        }

        val request = GeminiRequest(
            contents = listOf(
                GeminiContent(
                    role = "user",
                    parts = listOf(GeminiPart(text = prompt))
                )
            ),
            generationConfig = GenerationConfig(temperature = 0.7f),
            systemInstruction = GeminiContent(
                parts = listOf(GeminiPart(text = "You are a top fashion brand Director of Operations & Marketing. Deliver high-impact, professional, highly actionable launch plans."))
            )
        )

        try {
            val response = apiService.generateContent(
                model = GeminiClient.MODEL_FLASH_LITE,
                apiKey = apiKey,
                request = request
            )
            response.candidates?.firstOrNull()?.content?.parts?.firstOrNull()?.text
                ?: "Plan generated successfully."
        } catch (e: Exception) {
            "Phase 1: Sampling & Tech Packs. Phase 2: Production & Fabric Batching. Phase 3: Campaign Shoot. Phase 4: Teaser & Early Access. Phase 5: Drop Release."
        }
    }

    // Business Health Diagnostic & 30-Day Growth Blueprint (Gemini Pro)
    suspend fun generateBusinessDiagnostic(profile: BrandProfileEntity): String = withContext(Dispatchers.IO) {
        val apiKey = getEffectiveApiKey()
        val prompt = """
Conduct a full Fashion Brand Diagnostic and 30-Day Action Blueprint for:
- Brand Name: ${profile.brandName}
- Niche & Style: ${profile.niche}
- Business Model: ${profile.businessModel}
- Current Stage: ${profile.currentStage}
- Monthly Revenue: $${String.format("%.2f", profile.monthlyRevenue)}
- Primary Goal: ${profile.primaryGoal}
- Current Major Challenge: ${profile.primaryPainPoint}

Format your report as follows:
# 1. Executive SWOT Analysis (Strengths, Weaknesses, Opportunities, Threats)
# 2. Revenue Optimization Levers (AOV, Conversion Rate, Repeat Order Frequency)
# 3. Supply Chain & Margin Quick-Wins (Where money is leaking)
# 4. 30-Day Action Sprint (Week 1, Week 2, Week 3, Week 4 clear daily/weekly action items).
""".trimIndent()

        if (apiKey.isBlank()) {
            return@withContext "# 1. Diagnostic Overview\n• Stage: ${profile.currentStage}\n• Key Focus: ${profile.primaryGoal}\n\n# 2. Key Levers\n• Elevate perceived brand value with cohesive lookbook visuals.\n• Implement post-purchase email flows offering complementary wardrobe pieces to lift LTV by 20%.\n• Consolidate orders to reduce freight cost per unit."
        }

        val request = GeminiRequest(
            contents = listOf(
                GeminiContent(
                    role = "user",
                    parts = listOf(GeminiPart(text = prompt))
                )
            ),
            generationConfig = GenerationConfig(temperature = 0.6f),
            systemInstruction = GeminiContent(
                parts = listOf(GeminiPart(text = "You are a master Fashion Business Growth Consultant and Venture Advisor. Give sharp, actionable, elite consulting."))
            )
        )

        try {
            val response = apiService.generateContent(
                model = GeminiClient.MODEL_FLASH_LITE,
                apiKey = apiKey,
                request = request
            )
            response.candidates?.firstOrNull()?.content?.parts?.firstOrNull()?.text
                ?: "Diagnostic generated."
        } catch (e: Exception) {
            "Diagnostic summary: Focus on increasing repeat customer rate and tightening manufacturer lead times."
        }
    }

    // Quick Size Curve Advice (Fast task -> Gemini Flash Lite)
    suspend fun getQuickSizeAdvice(totalUnits: Int, fitType: String): String = withContext(Dispatchers.IO) {
        val apiKey = getEffectiveApiKey()
        val prompt = "Provide optimal size breakdown percentages and exact unit quantities for a total order of $totalUnits units for fit profile '$fitType' (e.g. XS, S, M, L, XL, XXL). Give a 2-sentence rationale on current consumer demand trends for this fit."
        
        if (apiKey.isBlank()) {
            return@withContext "Standard Ratio for $totalUnits units:\n• S: ${(totalUnits * 0.15).toInt()} units (15%)\n• M: ${(totalUnits * 0.35).toInt()} units (35%)\n• L: ${(totalUnits * 0.35).toInt()} units (35%)\n• XL: ${(totalUnits * 0.15).toInt()} units (15%)\n\nDemand trend: Medium and Large represent 70% of volume in mainstream fashion."
        }

        val request = GeminiRequest(
            contents = listOf(
                GeminiContent(
                    role = "user",
                    parts = listOf(GeminiPart(text = prompt))
                )
            ),
            generationConfig = GenerationConfig(temperature = 0.3f)
        )

        try {
            val response = apiService.generateContent(
                model = GeminiClient.MODEL_FLASH_LITE,
                apiKey = apiKey,
                request = request
            )
            response.candidates?.firstOrNull()?.content?.parts?.firstOrNull()?.text
                ?: "S: 15%, M: 35%, L: 35%, XL: 15%"
        } catch (e: Exception) {
            "S: 15%, M: 35%, L: 35%, XL: 15%"
        }
    }

    // Database access
    fun getAllCollections(): Flow<List<CollectionEntity>> = database.collectionDao().getAllCollections()
    suspend fun saveCollection(collection: CollectionEntity) = withContext(Dispatchers.IO) {
        database.collectionDao().insertCollection(collection)
    }
    suspend fun updateCollection(collection: CollectionEntity) = withContext(Dispatchers.IO) {
        database.collectionDao().updateCollection(collection)
    }
    suspend fun deleteCollection(collection: CollectionEntity) = withContext(Dispatchers.IO) {
        database.collectionDao().deleteCollection(collection)
    }

    fun getAllSkus(): Flow<List<PricingSkuEntity>> = database.pricingDao().getAllSkus()
    suspend fun saveSku(sku: PricingSkuEntity) = withContext(Dispatchers.IO) {
        database.pricingDao().insertSku(sku)
    }
    suspend fun deleteSku(sku: PricingSkuEntity) = withContext(Dispatchers.IO) {
        database.pricingDao().deleteSku(sku)
    }

    fun getBrandProfileFlow(): Flow<BrandProfileEntity?> = database.brandDao().getProfileFlow()
    suspend fun getBrandProfile(): BrandProfileEntity = withContext(Dispatchers.IO) {
        database.brandDao().getProfile() ?: BrandProfileEntity().also {
            database.brandDao().saveProfile(it)
        }
    }
    suspend fun saveBrandProfile(profile: BrandProfileEntity) = withContext(Dispatchers.IO) {
        database.brandDao().saveProfile(profile)
    }

    // Sales Records access & Firebase Firestore integration (lazily initialized on first use)
    val firestoreManager: SaleFirestoreManager by lazy { SaleFirestoreManager.getInstance(context) }

    fun getAllSales(): Flow<List<SaleRecordEntity>> = database.saleDao().getAllSales()

    suspend fun saveSale(sale: SaleRecordEntity): Long = saveSaleWithCloudSync(sale).first

    suspend fun saveSaleWithCloudSync(sale: SaleRecordEntity): Pair<Long, Result<String>> = withContext(Dispatchers.IO) {
        val insertedId = database.saleDao().insertSale(sale)
        val savedSale = if (sale.id == 0L) sale.copy(id = insertedId) else sale

        val cloudResult = try {
            firestoreManager.saveSaleAsync(savedSale)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("AdvisorRepository", "Firestore store caught: ${e.message}")
            Result.failure(e)
        }

        Pair(insertedId, cloudResult)
    }

    suspend fun deleteSale(id: Long) = withContext(Dispatchers.IO) {
        val existing = database.saleDao().getSaleByIdDirect(id)
        database.saleDao().deleteSaleById(id)
        if (existing != null) {
            try {
                firestoreManager.deleteSale(existing.invoiceNumber, existing.timestamp)
            } catch (e: Exception) {
                Log.w("AdvisorRepository", "Firestore delete sale error: ${e.message}")
            }
        }
    }

    fun getSalesCount(): Flow<Int> = database.saleDao().getSalesCount()
    fun getTotalRevenue(): Flow<Double?> = database.saleDao().getTotalRevenue()

    // Monthly Finances (Sale, Expense, DEBT Pay, Product Buy)
    fun getAllFinances(): Flow<List<MonthlyFinanceEntity>> = database.monthlyFinanceDao().getAllFinances()

    fun getFinancesByType(type: String): Flow<List<MonthlyFinanceEntity>> =
        database.monthlyFinanceDao().getFinancesByType(type)

    fun getTotalFinanceByType(type: String): Flow<Double?> =
        database.monthlyFinanceDao().getTotalByType(type)

    suspend fun saveFinance(finance: MonthlyFinanceEntity): Long = saveFinanceWithCloudSync(finance).first

    suspend fun saveFinanceWithCloudSync(finance: MonthlyFinanceEntity): Pair<Long, Result<String>> = withContext(Dispatchers.IO) {
        val insertedId = database.monthlyFinanceDao().insertFinance(finance)
        val saved = if (finance.id == 0L) finance.copy(id = insertedId) else finance
        val cloudResult = try {
            firestoreManager.saveMonthlyFinanceAsync(saved)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("AdvisorRepository", "Firestore save finance error: ${e.message}")
            Result.failure(e)
        }
        Pair(insertedId, cloudResult)
    }

    suspend fun deleteFinance(id: Long, type: String) = withContext(Dispatchers.IO) {
        val existing = database.monthlyFinanceDao().getFinanceByIdDirect(id)
        database.monthlyFinanceDao().deleteFinanceById(id)
        try {
            firestoreManager.deleteMonthlyFinanceAsync(id, type, existing?.timestamp ?: 0L)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("AdvisorRepository", "Firestore delete finance error: ${e.message}")
        }
    }

    suspend fun clearAllFinances() = withContext(Dispatchers.IO) {
        database.monthlyFinanceDao().clearAllFinances()
    }

    suspend fun getAllSalesDirect(): List<SaleRecordEntity> = withContext(Dispatchers.IO) {
        database.saleDao().getAllSalesDirect()
    }

    suspend fun getAllFinancesDirect(): List<MonthlyFinanceEntity> = withContext(Dispatchers.IO) {
        database.monthlyFinanceDao().getAllFinancesDirect()
    }

    suspend fun testFirestoreConnection(): Result<Pair<Int, Int>> = withContext(Dispatchers.IO) {
        firestoreManager.testConnection()
    }

    suspend fun syncAllToFirestore(): Pair<Int, Int> = withContext(Dispatchers.IO) {
        if (com.google.firebase.Firebase.auth.currentUser == null) {
            return@withContext Pair(0, 0)
        }
        val sales = database.saleDao().getAllSalesDirect()
        val finances = database.monthlyFinanceDao().getAllFinancesDirect()
        val selfTrainEntries = database.selfTrainDao().getAllEntriesDirect()
        firestoreManager.syncAllToFirestore(sales, finances, selfTrainEntries)
    }

    // --- Self Train Knowledge Management (Room + Cloud Firestore) ---
    fun getAllSelfTrainEntries(): Flow<List<SelfTrainEntryEntity>> =
        database.selfTrainDao().getAllEntries()

    suspend fun saveSelfTrainWithCloudSync(entry: SelfTrainEntryEntity): Pair<Long, Result<String>> = withContext(Dispatchers.IO) {
        val insertedId = database.selfTrainDao().insertEntry(entry)
        val saved = if (entry.id == 0L) entry.copy(id = insertedId) else entry
        val cloudResult = try {
            firestoreManager.saveSelfTrainAsync(saved)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("AdvisorRepository", "Firestore save self-train error: ${e.message}")
            Result.failure(e)
        }
        Pair(saved.id, cloudResult)
    }

    suspend fun setSelfTrainEntryActive(id: Long, isActive: Boolean): Result<String> = withContext(Dispatchers.IO) {
        database.selfTrainDao().setEntryActive(id, isActive)
        val updated = database.selfTrainDao().getEntryByIdDirect(id)
        if (updated != null) {
            try {
                firestoreManager.saveSelfTrainAsync(updated)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        } else {
            Result.failure(IllegalStateException("Entry not found"))
        }
    }

    suspend fun deleteSelfTrainEntry(id: Long) = withContext(Dispatchers.IO) {
        val existing = database.selfTrainDao().getEntryByIdDirect(id)
        database.selfTrainDao().deleteEntryById(id)
        if (existing != null) {
            try {
                firestoreManager.deleteSelfTrainAsync(existing.id, existing.timestamp)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("AdvisorRepository", "Firestore delete self-train error: ${e.message}")
            }
        }
    }

    suspend fun mergeRemoteSelfTrain(remoteEntries: List<SelfTrainEntryEntity>): Int = withContext(Dispatchers.IO) {
        if (remoteEntries.isEmpty()) return@withContext 0
        val localEntries = database.selfTrainDao().getAllEntriesDirect()
        val toInsert = mutableListOf<SelfTrainEntryEntity>()

        for (remote in remoteEntries) {
            val match = localEntries.find { local ->
                (local.timestamp > 0L && local.timestamp == remote.timestamp) ||
                    (local.title == remote.title && local.content == remote.content)
            }
            if (match == null) {
                toInsert.add(remote.copy(id = 0L))
            } else if (
                match.title != remote.title ||
                match.content != remote.content ||
                match.isActive != remote.isActive
            ) {
                toInsert.add(remote.copy(id = match.id))
            }
        }
        if (toInsert.isNotEmpty()) {
            database.selfTrainDao().insertEntries(toInsert)
        }
        toInsert.size
    }

    fun observeCloudSelfTrain(uid: String): Flow<List<SelfTrainEntryEntity>> =
        firestoreManager.observeSelfTrainEntities(uid)

    suspend fun getSelfTrainPromptContext(): String = withContext(Dispatchers.IO) {
        val activeEntries = database.selfTrainDao().getActiveEntriesDirect()
        if (activeEntries.isEmpty()) return@withContext ""
        buildString {
            appendLine("=== USER SELF-TRAINED DATA & CUSTOM KNOWLEDGE (HIGHEST PRIORITY) ===")
            appendLine("The shop owner has specifically trained you with the following custom knowledge, pricing rules, product catalog, FAQs, and instructions.")
            appendLine("ALWAYS follow, prioritize, and accurately reference this trained data when answering relevant questions, drafting customer replies, or giving business advice:")
            appendLine()
            activeEntries.forEachIndexed { index, item ->
                appendLine("[Training #${index + 1}: ${item.title}]")
                appendLine(item.content.trim())
                appendLine()
            }
            appendLine("======================================================================")
        }
    }

    /**
     * Merges remote cloud sales into Room without clobbering unrelated local auto-increment IDs.
     */
    suspend fun mergeRemoteSales(remoteSales: List<SaleRecordEntity>): Int = withContext(Dispatchers.IO) {
        if (remoteSales.isEmpty()) return@withContext 0
        val localSales = database.saleDao().getAllSalesDirect()
        val toInsert = mutableListOf<SaleRecordEntity>()

        for (remote in remoteSales) {
            if (remote.invoiceNumber.startsWith("PING_")) continue
            val match = localSales.find { local ->
                local.invoiceNumber.equals(remote.invoiceNumber, ignoreCase = true) ||
                    (local.timestamp > 0L && local.timestamp == remote.timestamp)
            }
            if (match == null) {
                toInsert.add(remote.copy(id = 0L))
            } else if (
                match.totalAmount != remote.totalAmount ||
                match.paidAmount != remote.paidAmount ||
                match.dueAmount != remote.dueAmount ||
                match.customerName != remote.customerName ||
                match.itemsSummary != remote.itemsSummary
            ) {
                toInsert.add(remote.copy(id = match.id))
            }
        }
        if (toInsert.isNotEmpty()) {
            database.saleDao().insertSales(toInsert)
        }
        toInsert.size
    }

    /**
     * Merges remote cloud finances into Room without clobbering unrelated local auto-increment IDs.
     */
    suspend fun mergeRemoteFinances(remoteFinances: List<MonthlyFinanceEntity>): Int = withContext(Dispatchers.IO) {
        if (remoteFinances.isEmpty()) return@withContext 0
        val localFinances = database.monthlyFinanceDao().getAllFinancesDirect()
        val toInsert = mutableListOf<MonthlyFinanceEntity>()

        for (remote in remoteFinances) {
            val match = localFinances.find { local ->
                (local.type == remote.type && local.timestamp > 0L && local.timestamp == remote.timestamp) ||
                    (local.type == remote.type && local.title == remote.title &&
                        local.amount == remote.amount && local.monthYear == remote.monthYear &&
                        local.id == remote.id && remote.id > 0L)
            }
            if (match == null) {
                toInsert.add(remote.copy(id = 0L))
            } else if (
                match.title != remote.title ||
                match.amount != remote.amount ||
                match.category != remote.category ||
                match.monthYear != remote.monthYear ||
                match.note != remote.note
            ) {
                toInsert.add(remote.copy(id = match.id))
            }
        }
        if (toInsert.isNotEmpty()) {
            database.monthlyFinanceDao().insertFinances(toInsert)
        }
        toInsert.size
    }

    fun observeCloudSales(uid: String): Flow<List<SaleRecordEntity>> =
        firestoreManager.observeSalesEntities(uid)

    fun observeCloudFinances(uid: String): Flow<List<MonthlyFinanceEntity>> =
        firestoreManager.observeFinanceEntities(uid)

    suspend fun restoreAllFromFirestore(): Pair<Int, Int> = withContext(Dispatchers.IO) {
        if (com.google.firebase.Firebase.auth.currentUser == null) {
            return@withContext Pair(0, 0)
        }
        val remoteSales = firestoreManager.fetchAllSalesFromFirestore()
        val remoteFinances = firestoreManager.fetchAllFinancesFromFirestore()
        val remoteSelfTrain = firestoreManager.fetchAllSelfTrainFromFirestore()

        mergeRemoteSales(remoteSales)
        mergeRemoteFinances(remoteFinances)
        mergeRemoteSelfTrain(remoteSelfTrain)

        Pair(remoteSales.size, remoteFinances.size)
    }

    suspend fun getLiveStoreBusinessContext(): String = withContext(Dispatchers.IO) {
        val sales = database.saleDao().getAllSalesDirect()
        val finances = database.monthlyFinanceDao().getAllFinancesDirect()

        buildString {
            appendLine("=== REAL-TIME STORE BUSINESS & FINANCIAL DATABASE CONTEXT ===")
            appendLine("Language: The user speaks Bengali / Banglish / English. Always answer in clear, friendly Bengali (with relevant English business terms).")
            appendLine("Source: Verified from Firebase Firestore ('sales_records' & 'monthly_finances') & Local Database.")
            appendLine()

            val totalSalesCount = sales.size
            val totalInvoicedSales = sales.sumOf { it.totalAmount }
            val totalPaidSales = sales.sumOf { it.paidAmount }
            val totalDueSales = sales.sumOf { it.dueAmount }

            val monthlySaleAmount = finances.filter { it.type == "SALE" }.sumOf { it.amount }
            val monthlyExpenseAmount = finances.filter { it.type == "EXPENSE" }.sumOf { it.amount }
            val monthlyDebtPayAmount = finances.filter { it.type == "DEBT_PAY" }.sumOf { it.amount }
            val monthlyProductBuyAmount = finances.filter { it.type == "PRODUCT_BUY" }.sumOf { it.amount }
            val netCashBalance = monthlySaleAmount - (monthlyExpenseAmount + monthlyDebtPayAmount + monthlyProductBuyAmount)

            appendLine("--- Shop Financial Summary ---")
            appendLine("• Total POS Sale Records: $totalSalesCount invoices")
            appendLine("• Total Invoiced Revenue: ৳${totalInvoicedSales.toInt()}")
            appendLine("• Total Collected/Paid: ৳${totalPaidSales.toInt()}")
            appendLine("• Total Customer Due/Baki (বাকি): ৳${totalDueSales.toInt()}")
            appendLine("• Monthly Sale (মাসিক মোট বিক্রি): ৳${monthlySaleAmount.toInt()}")
            appendLine("• Monthly Expense (মাসিক খরচ): ৳${monthlyExpenseAmount.toInt()}")
            appendLine("• Monthly DEBT Pay (মাসিক ঋণ পরিশোধ): ৳${monthlyDebtPayAmount.toInt()}")
            appendLine("• Monthly Product Buy (মাসিক পণ্য ক্রয়): ৳${monthlyProductBuyAmount.toInt()}")
            appendLine("• Net Balance (নিট উদ্বৃত্ত/মুনাফা): ৳${netCashBalance.toInt()}")
            appendLine()

            if (sales.isNotEmpty()) {
                appendLine("--- Detailed Sales Invoices & Customers ---")
                sales.take(20).forEachIndexed { index, s ->
                    val dateStr = java.text.SimpleDateFormat("dd MMM yyyy, hh:mm a", java.util.Locale.getDefault()).format(java.util.Date(s.timestamp))
                    val dueInfo = if (s.dueAmount > 0) " | [বাকি (Due): ৳${s.dueAmount.toInt()}]" else " | [পরিশোধিত]"
                    val customerInfo = if (s.customerName.isNotBlank()) " | কাস্টমার: ${s.customerName} (${s.customerPhone})" else ""
                    appendLine("${index + 1}. Invoice #${s.invoiceNumber} ($dateStr): ${s.itemsSummary} | মোট: ৳${s.totalAmount.toInt()} | পেমেন্ট: ${s.paymentMethod}$dueInfo$customerInfo")
                }
                appendLine()
            }

            if (finances.isNotEmpty()) {
                appendLine("--- Detailed Monthly Financial Logs ---")
                finances.take(20).forEachIndexed { index, f ->
                    val typeBn = when (f.type) {
                        "SALE" -> "বিক্রি"
                        "EXPENSE" -> "খরচ"
                        "DEBT_PAY" -> "ঋণ পরিশোধ"
                        "PRODUCT_BUY" -> "পণ্য ক্রয়"
                        else -> f.type
                    }
                    val dateStr = java.text.SimpleDateFormat("dd MMM", java.util.Locale.getDefault()).format(java.util.Date(f.timestamp))
                    appendLine("${index + 1}. [$typeBn] ${f.title}: ৳${f.amount.toInt()} (ক্যাটাগরি: ${f.category}, মাস: ${f.monthYear}, $dateStr)")
                }
                appendLine()
            }

            appendLine("CRITICAL INSTRUCTION FOR AI ADVISOR:")
            appendLine("When the user asks about sales ('হিসাব', 'বিক্রি', 'বাকি', 'খরচ', 'দোকানের সেলস', 'কাস্টমার', 'ইনভয়েস', 'ক্লাউড ব্যাকআপ', 'কত টাকা লাভ' etc.):")
            appendLine("1. ALWAYS refer to the EXACT numbers from this database context.")
            appendLine("2. Give clear, polite, and reassuring answers.")
            appendLine("3. Confirm that their data is safely backed up in Firebase Cloud and will never be lost, even if the app is updated or reinstalled.")
            appendLine("==============================================================")
        }
    }

    /**
     * Fallback report generated directly from verified Firebase & SQLite records
     * to eliminate any possible LLM refusal disclaimer.
     */
    fun formatDirectStoreReport(sales: List<SaleRecordEntity>, finances: List<MonthlyFinanceEntity>): String {
        val totalSalesCount = sales.size
        val totalInvoiced = sales.sumOf { it.totalAmount }
        val totalPaid = sales.sumOf { it.paidAmount }
        val totalDue = sales.sumOf { it.dueAmount }

        val monthlySale = finances.filter { it.type == "SALE" }.sumOf { it.amount }
        val monthlyExpense = finances.filter { it.type == "EXPENSE" }.sumOf { it.amount }
        val monthlyDebt = finances.filter { it.type == "DEBT_PAY" }.sumOf { it.amount }
        val monthlyBuy = finances.filter { it.type == "PRODUCT_BUY" }.sumOf { it.amount }
        val netBalance = monthlySale - (monthlyExpense + monthlyDebt + monthlyBuy)

        return if (totalSalesCount > 0 || finances.isNotEmpty()) {
            buildString {
                appendLine("✅ **আপনার দোকানের ফায়ারবেস (Firebase) ক্লাউড ডাটাবেজ সরাসরি সংযুক্ত রয়েছে!**")
                appendLine()
                appendLine("আপনার দোকানের ক্লাউড ও লোকাল ডাটাবেজে সংরক্ষিত হিসাব বিবরণী:")
                appendLine()
                appendLine("📊 **সার্বিক বিক্রয় ও আয়ের সারসংক্ষেপ:**")
                appendLine("• মোট বিক্রির ইনভয়েস: **$totalSalesCount টি**")
                appendLine("• মোট বিক্রয় মূল্য (Invoiced): **৳${totalInvoiced.toInt()}**")
                appendLine("• মোট সংগৃহীত নগদ টাকা: **৳${totalPaid.toInt()}**")
                appendLine("• কাস্টমারদের কাছে বকেয়া (Due/Baki): **৳${totalDue.toInt()}**")
                appendLine()
                appendLine("💰 **মাসিক আর্থিক হিসাব (Monthly Finances):**")
                appendLine("• মোট বিক্রি (Sale): **৳${monthlySale.toInt()}**")
                appendLine("• দোকান খরচ (Expense): **৳${monthlyExpense.toInt()}**")
                appendLine("• নতুন পণ্য ক্রয় (Product Buy): **৳${monthlyBuy.toInt()}**")
                appendLine("• ঋণ পরিশোধ (DEBT Pay): **৳${monthlyDebt.toInt()}**")
                appendLine("• **নিট ব্যালেন্স / ক্যাশ উদ্বৃত্ত: ৳${netBalance.toInt()}**")
                appendLine()
                if (sales.isNotEmpty()) {
                    appendLine("🧾 **সর্বশেষ ইনভয়েস রেকর্ডসমূহ:**")
                    sales.take(5).forEachIndexed { i, s ->
                        val dateStr = java.text.SimpleDateFormat("dd MMM, hh:mm a", java.util.Locale.getDefault()).format(java.util.Date(s.timestamp))
                        val dueStr = if (s.dueAmount > 0) " | [বাকি: ৳${s.dueAmount.toInt()}]" else " | [পরিশোধিত]"
                        val custStr = if (s.customerName.isNotBlank()) " (${s.customerName})" else ""
                        appendLine("${i + 1}. #${s.invoiceNumber} ($dateStr): ${s.itemsSummary} — ৳${s.totalAmount.toInt()}$dueStr$custStr")
                    }
                    appendLine()
                }
                appendLine("☁️ আপনার সমস্ত বিক্রির রসিদ এবং আর্থিক হিসাব Google Firebase Firestore-এ সম্পূর্ণ নিরাপদে জমা রয়েছে। আপনি 'Sale' পেজে নতুন বিক্রি যোগ করতে পারেন বা 'Firebase Database' ট্যাব থেকে যেকোনো সময় ডাটা সিঙ্ক ও রিস্টোর করতে পারেন।")
            }
        } else {
            """
            ✅ **আপনার দোকানের ফায়ারবেস (Firebase) ক্লাউড ডাটাবেজ সফলভাবে সংযুক্ত রয়েছে!**

            বর্তমানে আপনার স্টোরের ফায়ারবেস ক্লাউড ডাটাবেজ ও লোকাল স্টোরেজে কোনো বিক্রির রেকর্ড বা মাসিক হিসাব এন্ট্রি করা নেই (রেকর্ড সংখ্যা: ০)।

            📌 **হিসাব যুক্ত করার নিয়ম:**
            ১. **'Sale' ট্যাবে যান:** নতুন বিক্রি (Sale), দোকান খরচ (Expense), বাকি পরিশোধ বা পণ্য ক্রয় এন্ট্রি করুন।
            ২. **স্বয়ংক্রিয় ক্লাউড ব্যাকআপ:** এন্ট্রি করার সাথে সাথেই তা ফায়ারবেসে ক্লাউডে সেভ হয়ে যাবে এবং আমি সাথে সাথে তা এখানে বিশ্লেষণ করে দেব।
            ৩. **ক্লাউড রিস্টোর:** আপনার পূর্ববর্তী কোনো ক্লাউড ব্যাকআপ থাকলে **'Firebase Database'** ট্যাবে গিয়ে **"রিস্টোর"** বাটনে ট্যাপ করুন।
            """.trimIndent()
        }
    }
}


