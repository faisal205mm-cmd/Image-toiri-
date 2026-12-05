package com.example.data.firebase

import android.content.Context
import android.util.Log
import com.example.R
import com.example.data.db.MonthlyFinanceEntity
import com.example.data.db.SaleRecordEntity
import com.example.data.db.SelfTrainEntryEntity
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.CollectionReference
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.FirebaseFirestoreSettings
import com.google.firebase.firestore.PersistentCacheSettings
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

enum class OperationType(val value: String) {
    CREATE("create"),
    UPDATE("update"),
    DELETE("delete"),
    LIST("list"),
    GET("get"),
    WRITE("write"),
}

fun handleFirestoreError(exception: Throwable, operationType: OperationType, path: String?): String {
    val causes = generateSequence(exception) { it.cause }
    val rootError = causes.firstOrNull { it is FirebaseFirestoreException }
        ?: causes.firstOrNull { it !is CancellationException }
        ?: exception

    val auth = FirebaseAuth.getInstance()
    val currentUser = auth.currentUser

    val providerInfoList = currentUser?.providerData?.map { provider ->
        JSONObject().apply {
            put("providerId", provider.providerId)
            put("email", provider.email)
        }
    } ?: emptyList()

    val authInfoJson = JSONObject().apply {
        put("userId", currentUser?.uid)
        put("email", currentUser?.email)
        put("emailVerified", currentUser?.isEmailVerified)
        put("tenantId", currentUser?.tenantId)
        put("providerInfo", JSONArray(providerInfoList))
    }

    val errorInfoJson = JSONObject().apply {
        put("error", rootError.message ?: rootError.toString())
        put("operationType", operationType.value)
        put("path", path)
        put("authInfo", authInfoJson)
    }

    val jsonString = errorInfoJson.toString()
    Log.e("FirestoreError", "Firestore Error: $jsonString")
    return jsonString
}

/**
 * Manages Firebase Firestore operations for storing and syncing sale records and monthly finances.
 * Uses named Firestore database instance from R.string.firestore_database_id and scopes operations
 * to the authenticated user ID.
 */
class SaleFirestoreManager(
    private val firestoreInstance: FirebaseFirestore? = null,
    private val databaseId: String? = null
) {
    companion object {
        private const val TAG = "SaleFirestoreManager"
        const val COLLECTION_SALES = "sales_records"
        const val COLLECTION_MONTHLY_FINANCES = "monthly_finances"
        const val COLLECTION_SELF_TRAIN = "self_train_data"
        private const val FALLBACK_DATABASE_ID = "ai-studio-android-threadcr-a13ac2bc-0e33-41f6-ab5d-77ed6d0ba916"
        private val VALID_ID_CHARS = Regex("[^a-zA-Z0-9_\\-]")

        @Volatile
        private var INSTANCE: SaleFirestoreManager? = null

        fun getInstance(context: Context? = null): SaleFirestoreManager {
            val dbId = context?.applicationContext?.getString(R.string.firestore_database_id)
                ?: FALLBACK_DATABASE_ID
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: SaleFirestoreManager(databaseId = dbId).also { INSTANCE = it }
            }
        }

        fun sanitizeDocId(raw: String, fallbackPrefix: String, fallbackTimestamp: Long): String {
            val cleaned = raw.trim().replace(VALID_ID_CHARS, "_").trim('_').take(128)
            return if (cleaned.isNotEmpty()) cleaned else "${fallbackPrefix}_$fallbackTimestamp"
        }
    }

    /**
     * Lazily initialized FirebaseFirestore instance targeting named database with local cache.
     */
    val firestore: FirebaseFirestore by lazy {
        firestoreInstance ?: try {
            val targetDb = if (!databaseId.isNullOrBlank()) databaseId else FALLBACK_DATABASE_ID
            FirebaseFirestore.getInstance(targetDb).apply {
                try {
                    val cacheSettings = PersistentCacheSettings.newBuilder().build()
                    val settings = FirebaseFirestoreSettings.Builder()
                        .setLocalCacheSettings(cacheSettings)
                        .build()
                    firestoreSettings = settings
                } catch (e: Exception) {
                    Log.w(TAG, "Note on firestore settings: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get FirebaseFirestore instance: ${e.message}", e)
            throw e
        }
    }

    val salesCollection: CollectionReference
        get() = firestore.collection(COLLECTION_SALES)

    val financesCollection: CollectionReference
        get() = firestore.collection(COLLECTION_MONTHLY_FINANCES)

    val selfTrainCollection: CollectionReference
        get() = firestore.collection(COLLECTION_SELF_TRAIN)

    /**
     * Converts a SaleRecordEntity into a Firestore-compatible Map matching firestore.rules schema.
     */
    fun toFirestoreDocument(sale: SaleRecordEntity, uid: String): Map<String, Any> {
        val safeInvoice = sale.invoiceNumber.ifBlank { "SALE_${sale.timestamp}" }.take(100)
        return hashMapOf<String, Any>(
            "id" to sale.id.coerceAtLeast(0L),
            "invoiceNumber" to safeInvoice,
            "customerName" to sale.customerName.take(120),
            "customerPhone" to sale.customerPhone.take(40),
            "itemsSummary" to sale.itemsSummary.take(1000),
            "itemsCount" to sale.itemsCount.coerceAtLeast(0),
            "subtotal" to sale.subtotal.coerceAtLeast(0.0),
            "discount" to sale.discount.coerceAtLeast(0.0),
            "totalAmount" to sale.totalAmount.coerceAtLeast(0.0),
            "paidAmount" to sale.paidAmount.coerceAtLeast(0.0),
            "dueAmount" to sale.dueAmount.coerceAtLeast(0.0),
            "paymentMethod" to sale.paymentMethod.take(40),
            "note" to sale.note.take(500),
            "timestamp" to sale.timestamp.coerceAtLeast(0L),
            "createdAtFormatted" to java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
                .format(java.util.Date(sale.timestamp))
                .take(64),
            "syncedAt" to System.currentTimeMillis(),
            "updatedAt" to FieldValue.serverTimestamp(),
            "userId" to uid
        )
    }

    /**
     * Converts a MonthlyFinanceEntity into a Firestore Map matching firestore.rules schema.
     */
    fun toFirestoreFinanceDocument(finance: MonthlyFinanceEntity, uid: String): Map<String, Any> {
        val validType = if (finance.type in setOf("SALE", "EXPENSE", "DEBT_PAY", "PRODUCT_BUY", "INCOME")) {
            finance.type
        } else {
            "EXPENSE"
        }
        val safeTitle = finance.title.ifBlank { "Entry" }.take(200)
        return hashMapOf<String, Any>(
            "id" to finance.id.coerceAtLeast(0L),
            "type" to validType,
            "title" to safeTitle,
            "amount" to finance.amount.coerceAtLeast(0.0),
            "category" to finance.category.take(100),
            "monthYear" to finance.monthYear.take(40),
            "note" to finance.note.take(500),
            "timestamp" to finance.timestamp.coerceAtLeast(0L),
            "createdAtFormatted" to java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
                .format(java.util.Date(finance.timestamp))
                .take(64),
            "syncedAt" to System.currentTimeMillis(),
            "updatedAt" to FieldValue.serverTimestamp(),
            "userId" to uid
        )
    }

    fun saleDocId(sale: SaleRecordEntity): String =
        sanitizeDocId(sale.invoiceNumber, "SALE", sale.timestamp)

    /**
     * Uses timestamp-based key so reinstalls or multiple devices never collide on auto-increment Room IDs.
     */
    fun financeDocId(id: Long, type: String, timestamp: Long): String {
        val cleanType = sanitizeDocId(type, "ENTRY", timestamp)
        val suffix = if (timestamp > 0L) timestamp else id
        return sanitizeDocId("FIN_${cleanType}_$suffix", "FIN", timestamp)
    }

    private fun legacyFinanceDocId(id: Long, type: String): String {
        val cleanType = sanitizeDocId(type, "ENTRY", id)
        return sanitizeDocId("FIN_${cleanType}_$id", "FIN", id)
    }

    fun selfTrainDocId(id: Long, timestamp: Long): String {
        val suffix = if (timestamp > 0L) timestamp else id
        return sanitizeDocId("TRAIN_$suffix", "TRAIN", timestamp)
    }

    fun toFirestoreSelfTrainDocument(entry: SelfTrainEntryEntity, uid: String): Map<String, Any> {
        return hashMapOf<String, Any>(
            "id" to entry.id.coerceAtLeast(0L),
            "title" to entry.title.ifBlank { "Training Note" }.take(120),
            "content" to entry.content.ifBlank { "-" }.take(4000),
            "isActive" to entry.isActive,
            "timestamp" to entry.timestamp.coerceAtLeast(0L),
            "syncedAt" to System.currentTimeMillis(),
            "updatedAt" to FieldValue.serverTimestamp(),
            "userId" to uid
        )
    }

    /**
     * Stores a sale record in Firebase Firestore under sanitized invoice doc ID.
     */
    fun saveSale(
        sale: SaleRecordEntity,
        onComplete: ((success: Boolean, errorMsg: String?) -> Unit)? = null
    ) {
        val uid = Firebase.auth.currentUser?.uid
        if (uid.isNullOrBlank()) {
            val msg = "Google দিয়ে সাইন ইন করা না থাকলে ক্লাউডে সংরক্ষণ সম্ভব নয়"
            Log.w(TAG, msg)
            onComplete?.invoke(false, msg)
            return
        }
        val docId = saleDocId(sale)
        val path = "$COLLECTION_SALES/$docId"
        try {
            val docData = toFirestoreDocument(sale, uid)
            salesCollection.document(docId)
                .set(docData, SetOptions.merge())
                .addOnSuccessListener {
                    Log.d(TAG, "Sale record $docId successfully stored in Firestore")
                    onComplete?.invoke(true, null)
                }
                .addOnFailureListener { exception ->
                    handleFirestoreError(exception, OperationType.WRITE, path)
                    val error = exception.localizedMessage ?: "Unknown Firestore error"
                    onComplete?.invoke(false, error)
                }
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            val error = e.localizedMessage ?: "Exception saving to Firestore"
            onComplete?.invoke(false, error)
        }
    }

    suspend fun saveSaleAsync(sale: SaleRecordEntity): Result<String> {
        return suspendCancellableCoroutine { continuation ->
            saveSale(sale) { success, errorMsg ->
                if (continuation.isActive) {
                    if (success) {
                        continuation.resume(Result.success(saleDocId(sale)))
                    } else {
                        continuation.resume(Result.failure(Exception(errorMsg ?: "Firestore save failed")))
                    }
                }
            }
        }
    }

    fun deleteSale(
        invoiceNumber: String,
        fallbackTimestamp: Long = System.currentTimeMillis(),
        onComplete: ((success: Boolean) -> Unit)? = null
    ) {
        val uid = Firebase.auth.currentUser?.uid
        if (uid.isNullOrBlank()) {
            onComplete?.invoke(false)
            return
        }
        val docId = sanitizeDocId(invoiceNumber, "SALE", fallbackTimestamp)
        val path = "$COLLECTION_SALES/$docId"
        try {
            salesCollection.document(docId)
                .delete()
                .addOnSuccessListener {
                    Log.d(TAG, "Sale record $docId deleted from Firestore")
                    onComplete?.invoke(true)
                }
                .addOnFailureListener { exception ->
                    handleFirestoreError(exception, OperationType.DELETE, path)
                    onComplete?.invoke(false)
                }
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            onComplete?.invoke(false)
        }
    }

    /**
     * Real-time Firestore sales observer using Query.snapshots() scoped strictly to userId.
     */
    fun observeSalesEntities(uid: String): Flow<List<SaleRecordEntity>> {
        if (uid.isBlank()) return emptyFlow()
        return salesCollection.whereEqualTo("userId", uid)
            .snapshots()
            .map { snapshot ->
                snapshot.documents
                    .mapNotNull { doc -> fromFirestoreSaleDocument(doc.data ?: emptyMap()) }
                    .filter { !it.invoiceNumber.startsWith("PING_") }
                    .sortedByDescending { it.timestamp }
            }
    }

    fun saveMonthlyFinance(
        finance: MonthlyFinanceEntity,
        onComplete: ((success: Boolean, errorMsg: String?) -> Unit)? = null
    ) {
        val uid = Firebase.auth.currentUser?.uid
        if (uid.isNullOrBlank()) {
            val msg = "Google দিয়ে সাইন ইন করা না থাকলে ক্লাউডে সংরক্ষণ সম্ভব নয়"
            Log.w(TAG, msg)
            onComplete?.invoke(false, msg)
            return
        }
        val docId = financeDocId(finance.id, finance.type, finance.timestamp)
        val path = "$COLLECTION_MONTHLY_FINANCES/$docId"
        try {
            val docData = toFirestoreFinanceDocument(finance, uid)
            financesCollection.document(docId)
                .set(docData, SetOptions.merge())
                .addOnSuccessListener {
                    Log.d(TAG, "Successfully saved monthly finance $docId to Firestore")
                    onComplete?.invoke(true, null)
                }
                .addOnFailureListener { e ->
                    handleFirestoreError(e, OperationType.WRITE, path)
                    onComplete?.invoke(false, e.localizedMessage)
                }
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            onComplete?.invoke(false, e.localizedMessage)
        }
    }

    suspend fun saveMonthlyFinanceAsync(finance: MonthlyFinanceEntity): Result<String> {
        return suspendCancellableCoroutine { continuation ->
            saveMonthlyFinance(finance) { success, errorMsg ->
                if (continuation.isActive) {
                    if (success) {
                        val docId = financeDocId(finance.id, finance.type, finance.timestamp)
                        continuation.resume(Result.success(docId))
                    } else {
                        continuation.resume(Result.failure(Exception(errorMsg ?: "Failed to save monthly finance")))
                    }
                }
            }
        }
    }

    suspend fun deleteMonthlyFinanceAsync(
        id: Long,
        type: String,
        timestamp: Long = 0L
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val uid = Firebase.auth.currentUser?.uid
            ?: return@withContext Result.failure(IllegalStateException("User not signed in"))
        val primaryDocId = financeDocId(id, type, timestamp)
        val path = "$COLLECTION_MONTHLY_FINANCES/$primaryDocId"
        try {
            if (timestamp > 0L) {
                financesCollection.document(primaryDocId).delete().await()
            }
            if (id > 0L) {
                val legacyId = legacyFinanceDocId(id, type)
                if (legacyId != primaryDocId) {
                    try {
                        financesCollection.document(legacyId).delete().await()
                    } catch (_: Exception) {
                        // Ignore if legacy doc did not exist or isn't owned
                    }
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    fun deleteMonthlyFinance(
        id: Long,
        type: String,
        timestamp: Long = 0L,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val uid = Firebase.auth.currentUser?.uid
        if (uid.isNullOrBlank()) {
            onComplete?.invoke(false)
            return
        }
        val docId = financeDocId(id, type, timestamp)
        val path = "$COLLECTION_MONTHLY_FINANCES/$docId"
        try {
            financesCollection.document(docId).delete()
                .addOnSuccessListener {
                    if (id > 0L) {
                        val legacyId = legacyFinanceDocId(id, type)
                        if (legacyId != docId) {
                            financesCollection.document(legacyId).delete()
                        }
                    }
                    onComplete?.invoke(true)
                }
                .addOnFailureListener { e ->
                    handleFirestoreError(e, OperationType.DELETE, path)
                    onComplete?.invoke(false)
                }
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            onComplete?.invoke(false)
        }
    }

    /**
     * Real-time Firestore monthly finances observer using Query.snapshots() scoped strictly to userId.
     */
    fun observeFinanceEntities(uid: String): Flow<List<MonthlyFinanceEntity>> {
        if (uid.isBlank()) return emptyFlow()
        return financesCollection.whereEqualTo("userId", uid)
            .snapshots()
            .map { snapshot ->
                snapshot.documents
                    .mapNotNull { doc -> fromFirestoreFinanceDocument(doc.data ?: emptyMap()) }
                    .sortedByDescending { it.timestamp }
            }
    }

    fun fromFirestoreSaleDocument(data: Map<String, Any?>): SaleRecordEntity? {
        return try {
            val invoiceNumber = data["invoiceNumber"] as? String ?: return null
            val id = (data["id"] as? Number)?.toLong() ?: 0L
            val customerName = data["customerName"] as? String ?: ""
            val customerPhone = data["customerPhone"] as? String ?: ""
            val itemsSummary = data["itemsSummary"] as? String ?: "Sale item"
            val itemsCount = (data["itemsCount"] as? Number)?.toInt() ?: 1
            val subtotal = (data["subtotal"] as? Number)?.toDouble() ?: 0.0
            val discount = (data["discount"] as? Number)?.toDouble() ?: 0.0
            val totalAmount = (data["totalAmount"] as? Number)?.toDouble() ?: 0.0
            val paidAmount = (data["paidAmount"] as? Number)?.toDouble() ?: 0.0
            val dueAmount = (data["dueAmount"] as? Number)?.toDouble() ?: 0.0
            val paymentMethod = data["paymentMethod"] as? String ?: "CASH"
            val note = data["note"] as? String ?: ""
            val timestamp = (data["timestamp"] as? Number)?.toLong() ?: System.currentTimeMillis()

            SaleRecordEntity(
                id = id,
                invoiceNumber = invoiceNumber,
                customerName = customerName,
                customerPhone = customerPhone,
                itemsSummary = itemsSummary,
                itemsCount = itemsCount,
                subtotal = subtotal,
                discount = discount,
                totalAmount = totalAmount,
                paidAmount = paidAmount,
                dueAmount = dueAmount,
                paymentMethod = paymentMethod,
                note = note,
                timestamp = timestamp
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing Firestore sale document: ${e.message}", e)
            null
        }
    }

    fun fromFirestoreFinanceDocument(data: Map<String, Any?>): MonthlyFinanceEntity? {
        return try {
            val type = data["type"] as? String ?: return null
            val title = data["title"] as? String ?: return null
            val id = (data["id"] as? Number)?.toLong() ?: 0L
            val amount = (data["amount"] as? Number)?.toDouble() ?: 0.0
            val category = data["category"] as? String ?: ""
            val monthYear = data["monthYear"] as? String ?: ""
            val note = data["note"] as? String ?: ""
            val timestamp = (data["timestamp"] as? Number)?.toLong() ?: System.currentTimeMillis()

            MonthlyFinanceEntity(
                id = id,
                type = type,
                title = title,
                amount = amount,
                category = category,
                monthYear = monthYear,
                note = note,
                timestamp = timestamp
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing Firestore finance document: ${e.message}", e)
            null
        }
    }

    suspend fun fetchAllSalesFromFirestore(): List<SaleRecordEntity> {
        val uid = Firebase.auth.currentUser?.uid
        if (uid.isNullOrBlank()) {
            Log.d(TAG, "No authenticated Google user. Skipping remote sales fetch.")
            return emptyList()
        }
        return suspendCancellableCoroutine { continuation ->
            try {
                salesCollection.whereEqualTo("userId", uid).get()
                    .addOnSuccessListener { snapshot ->
                        val list = snapshot.documents.mapNotNull { doc ->
                            fromFirestoreSaleDocument(doc.data ?: emptyMap())
                        }.filter { !it.invoiceNumber.startsWith("PING_") }
                            .sortedByDescending { it.timestamp }
                        if (continuation.isActive) continuation.resume(list)
                    }
                    .addOnFailureListener { exception ->
                        handleFirestoreError(exception, OperationType.LIST, COLLECTION_SALES)
                        if (continuation.isActive) continuation.resume(emptyList())
                    }
            } catch (e: Exception) {
                handleFirestoreError(e, OperationType.LIST, COLLECTION_SALES)
                if (continuation.isActive) continuation.resume(emptyList())
            }
        }
    }

    suspend fun fetchAllFinancesFromFirestore(): List<MonthlyFinanceEntity> {
        val uid = Firebase.auth.currentUser?.uid
        if (uid.isNullOrBlank()) {
            Log.d(TAG, "No authenticated Google user. Skipping remote finances fetch.")
            return emptyList()
        }
        return suspendCancellableCoroutine { continuation ->
            try {
                financesCollection.whereEqualTo("userId", uid).get()
                    .addOnSuccessListener { snapshot ->
                        val list = snapshot.documents.mapNotNull { doc ->
                            fromFirestoreFinanceDocument(doc.data ?: emptyMap())
                        }.sortedByDescending { it.timestamp }
                        if (continuation.isActive) continuation.resume(list)
                    }
                    .addOnFailureListener { exception ->
                        handleFirestoreError(exception, OperationType.LIST, COLLECTION_MONTHLY_FINANCES)
                        if (continuation.isActive) continuation.resume(emptyList())
                    }
            } catch (e: Exception) {
                handleFirestoreError(e, OperationType.LIST, COLLECTION_MONTHLY_FINANCES)
                if (continuation.isActive) continuation.resume(emptyList())
            }
        }
    }

    fun fromFirestoreSelfTrainDocument(data: Map<String, Any?>): SelfTrainEntryEntity? {
        return try {
            val title = data["title"] as? String ?: return null
            val content = data["content"] as? String ?: return null
            val id = (data["id"] as? Number)?.toLong() ?: 0L
            val isActive = data["isActive"] as? Boolean ?: true
            val timestamp = (data["timestamp"] as? Number)?.toLong() ?: System.currentTimeMillis()
            SelfTrainEntryEntity(
                id = id,
                title = title,
                content = content,
                isActive = isActive,
                timestamp = timestamp
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing Firestore self-train document: ${e.message}", e)
            null
        }
    }

    fun saveSelfTrain(
        entry: SelfTrainEntryEntity,
        onComplete: ((success: Boolean, errorMsg: String?) -> Unit)? = null
    ) {
        val uid = Firebase.auth.currentUser?.uid
        if (uid.isNullOrBlank()) {
            val msg = "Google দিয়ে সাইন ইন করা না থাকলে ক্লাউডে সংরক্ষণ সম্ভব নয়"
            onComplete?.invoke(false, msg)
            return
        }
        val docId = selfTrainDocId(entry.id, entry.timestamp)
        val path = "$COLLECTION_SELF_TRAIN/$docId"
        try {
            val docData = toFirestoreSelfTrainDocument(entry, uid)
            selfTrainCollection.document(docId)
                .set(docData, SetOptions.merge())
                .addOnSuccessListener {
                    onComplete?.invoke(true, null)
                }
                .addOnFailureListener { e ->
                    handleFirestoreError(e, OperationType.WRITE, path)
                    onComplete?.invoke(false, e.localizedMessage)
                }
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            onComplete?.invoke(false, e.localizedMessage)
        }
    }

    suspend fun saveSelfTrainAsync(entry: SelfTrainEntryEntity): Result<String> {
        return suspendCancellableCoroutine { continuation ->
            saveSelfTrain(entry) { success, errorMsg ->
                if (continuation.isActive) {
                    if (success) {
                        continuation.resume(Result.success(selfTrainDocId(entry.id, entry.timestamp)))
                    } else {
                        continuation.resume(Result.failure(Exception(errorMsg ?: "Failed to save self-train entry")))
                    }
                }
            }
        }
    }

    suspend fun deleteSelfTrainAsync(id: Long, timestamp: Long): Result<Unit> = withContext(Dispatchers.IO) {
        val uid = Firebase.auth.currentUser?.uid
            ?: return@withContext Result.failure(IllegalStateException("User not signed in"))
        val docId = selfTrainDocId(id, timestamp)
        val path = "$COLLECTION_SELF_TRAIN/$docId"
        try {
            selfTrainCollection.document(docId).delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    fun observeSelfTrainEntities(uid: String): Flow<List<SelfTrainEntryEntity>> {
        if (uid.isBlank()) return emptyFlow()
        return selfTrainCollection.whereEqualTo("userId", uid)
            .snapshots()
            .map { snapshot ->
                snapshot.documents
                    .mapNotNull { doc -> fromFirestoreSelfTrainDocument(doc.data ?: emptyMap()) }
                    .sortedByDescending { it.timestamp }
            }
    }

    suspend fun fetchAllSelfTrainFromFirestore(): List<SelfTrainEntryEntity> {
        val uid = Firebase.auth.currentUser?.uid
        if (uid.isNullOrBlank()) return emptyList()
        return suspendCancellableCoroutine { continuation ->
            try {
                selfTrainCollection.whereEqualTo("userId", uid).get()
                    .addOnSuccessListener { snapshot ->
                        val list = snapshot.documents.mapNotNull { doc ->
                            fromFirestoreSelfTrainDocument(doc.data ?: emptyMap())
                        }.sortedByDescending { it.timestamp }
                        if (continuation.isActive) continuation.resume(list)
                    }
                    .addOnFailureListener { exception ->
                        handleFirestoreError(exception, OperationType.LIST, COLLECTION_SELF_TRAIN)
                        if (continuation.isActive) continuation.resume(emptyList())
                    }
            } catch (e: Exception) {
                handleFirestoreError(e, OperationType.LIST, COLLECTION_SELF_TRAIN)
                if (continuation.isActive) continuation.resume(emptyList())
            }
        }
    }

    suspend fun syncAllToFirestore(
        sales: List<SaleRecordEntity>,
        finances: List<MonthlyFinanceEntity>,
        selfTrainEntries: List<SelfTrainEntryEntity> = emptyList()
    ): Pair<Int, Int> {
        val uid = Firebase.auth.currentUser?.uid
        if (uid.isNullOrBlank()) {
            Log.d(TAG, "No authenticated Google user. Skipping syncAllToFirestore.")
            return Pair(0, 0)
        }
        var salesSynced = 0
        var financesSynced = 0

        for (sale in sales) {
            val result = saveSaleAsync(sale)
            if (result.isSuccess) {
                salesSynced++
            }
        }

        for (finance in finances) {
            val result = saveMonthlyFinanceAsync(finance)
            if (result.isSuccess) {
                financesSynced++
            }
        }

        for (entry in selfTrainEntries) {
            saveSelfTrainAsync(entry)
        }

        return Pair(salesSynced, financesSynced)
    }

    /**
     * Verifies live read & write connectivity to Cloud Firestore for the signed-in user.
     * Returns the current counts of sales and finance documents stored in Firestore.
     */
    suspend fun testConnection(): Result<Pair<Int, Int>> = withContext(Dispatchers.IO) {
        val user = Firebase.auth.currentUser
        if (user == null) {
            return@withContext Result.failure(IllegalStateException("কোনো Google অ্যাকাউন্ট সাইন ইন করা নেই। অনুগ্রহ করে প্রথমে সাইন ইন করুন।"))
        }
        val uid = user.uid
        val pingDocId = sanitizeDocId("PING_${uid.take(8)}", "PING", System.currentTimeMillis())

        try {
            val salesSnapshot = salesCollection.whereEqualTo("userId", uid).limit(50).get().await()
            val financesSnapshot = financesCollection.whereEqualTo("userId", uid).limit(50).get().await()

            val pingPayload = hashMapOf<String, Any>(
                "invoiceNumber" to pingDocId,
                "totalAmount" to 0.0,
                "paidAmount" to 0.0,
                "dueAmount" to 0.0,
                "userId" to uid,
                "customerName" to "Connection Probe",
                "itemsSummary" to "Diagnostic",
                "timestamp" to System.currentTimeMillis(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            salesCollection.document(pingDocId).set(pingPayload, SetOptions.merge()).await()
            try {
                salesCollection.document(pingDocId).delete().await()
            } catch (cleanupEx: Exception) {
                Log.w(TAG, "Note on probe cleanup: ${cleanupEx.message}")
            }

            Log.d(TAG, "Firestore live connection verified: ${salesSnapshot.size()} sales, ${financesSnapshot.size()} finances")
            Result.success(Pair(salesSnapshot.size(), financesSnapshot.size()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "$COLLECTION_SALES/$pingDocId")
            Result.failure(e)
        }
    }
}
