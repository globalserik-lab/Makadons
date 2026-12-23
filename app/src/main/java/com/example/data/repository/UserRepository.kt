package com.example.data.repository

import com.example.core.common.OperationType
import com.example.core.common.handleFirestoreError
import com.example.domain.model.ContactEntry
import com.example.domain.model.PrivateUser
import com.example.domain.model.PublicProfile
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot.ServerTimestampBehavior
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import java.util.Locale

class UserRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth,
) {
    private fun requireUserId(): String =
        auth.currentUser?.uid
            ?: throw IllegalStateException("User must be signed in with Google before accessing Firestore.")

    suspend fun ensureUserInitialized(user: FirebaseUser): Result<Unit> {
        val uid = user.uid
        val privateRef = db.collection("users").document(uid)
        val publicRef = db.collection("publicProfiles").document(uid)
        return try {
            val currentUid = requireUserId()
            check(currentUid == uid) { "Signed-in user mismatch." }

            val existingPrivate = privateRef.get().await()
            if (!existingPrivate.exists()) {
                val payload = buildMap<String, Any> {
                    put("userId", uid)
                    user.email?.takeIf { it.isNotBlank() }?.let { put("email", it.take(254)) }
                    put("notificationsEnabled", true)
                    put("readReceiptsEnabled", true)
                    put("showOnlineStatus", true)
                    put("createdAt", FieldValue.serverTimestamp())
                    put("updatedAt", FieldValue.serverTimestamp())
                }
                privateRef.set(payload).await()
            }

            val existingPublic = publicRef.get().await()
            if (!existingPublic.exists()) {
                val rawDisplayName = user.displayName?.trim()?.takeIf { it.isNotEmpty() }
                    ?: user.email?.substringBefore("@")?.takeIf { it.isNotEmpty() }
                    ?: "Makadon User"
                val displayName = rawDisplayName.take(80)
                val baseUsername = sanitizeUsername(
                    user.email?.substringBefore("@") ?: rawDisplayName
                )
                val suffix = uid.takeLast(4).lowercase(Locale.US)
                val username = "${baseUsername.take(24)}_$suffix".take(40)
                val photoUrl = user.photoUrl?.toString().orEmpty().take(1000)

                val payload = buildMap<String, Any> {
                    put("userId", uid)
                    put("username", username)
                    put("usernameLower", username.lowercase(Locale.US))
                    put("displayName", displayName)
                    put("displayNameLower", displayName.lowercase(Locale.US))
                    put("bio", "Available on Makadon Messenger")
                    if (photoUrl.isNotBlank()) put("photoUrl", photoUrl)
                    put("online", true)
                    put("discoverable", true)
                    put("lastSeen", FieldValue.serverTimestamp())
                    put("createdAt", FieldValue.serverTimestamp())
                    put("updatedAt", FieldValue.serverTimestamp())
                }
                publicRef.set(payload).await()
            } else {
                publicRef.update(
                    mapOf(
                        "online" to true,
                        "lastSeen" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    )
                ).await()
            }

            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "users/$uid")
            Result.failure(e)
        }
    }

    fun observePrivateUser(userId: String): Flow<PrivateUser?> =
        db.collection("users").document(userId)
            .snapshots()
            .map { snapshot ->
                if (!snapshot.exists()) null
                else snapshot.toObject(PrivateUser::class.java, ServerTimestampBehavior.ESTIMATE)
            }
            .catch { error ->
                if (auth.currentUser?.uid == userId) {
                    handleFirestoreError(error, OperationType.GET, "users/$userId")
                }
                throw error
            }

    fun observePublicProfile(userId: String): Flow<PublicProfile?> =
        db.collection("publicProfiles").document(userId)
            .snapshots()
            .map { snapshot ->
                if (!snapshot.exists()) null
                else snapshot.toObject(PublicProfile::class.java, ServerTimestampBehavior.ESTIMATE)
            }
            .catch { error ->
                if (auth.currentUser != null) {
                    handleFirestoreError(error, OperationType.GET, "publicProfiles/$userId")
                }
                throw error
            }

    fun observeDiscoverableProfiles(excludeUserId: String): Flow<List<PublicProfile>> =
        db.collection("publicProfiles")
            .whereEqualTo("discoverable", true)
            .limit(80)
            .snapshots()
            .map { snapshot ->
                snapshot.toObjects(PublicProfile::class.java, ServerTimestampBehavior.ESTIMATE)
                    .filter { it.userId != excludeUserId }
                    .sortedBy { it.displayNameLower }
            }
            .catch { error ->
                if (auth.currentUser != null) {
                    handleFirestoreError(error, OperationType.LIST, "publicProfiles")
                }
                throw error
            }

    suspend fun searchProfiles(query: String, excludeUserId: String): Result<List<PublicProfile>> {
        val clean = query.trim().removePrefix("@").lowercase(Locale.US)
        return try {
            requireUserId()
            val snapshot = db.collection("publicProfiles")
                .whereEqualTo("discoverable", true)
                .limit(100)
                .get()
                .await()
            val all = snapshot.toObjects(PublicProfile::class.java, ServerTimestampBehavior.ESTIMATE)
                .filter { it.userId != excludeUserId }
            val filtered = if (clean.isEmpty()) {
                all.sortedBy { it.displayNameLower }
            } else {
                all.filter {
                    it.displayNameLower.contains(clean) ||
                        it.usernameLower.contains(clean) ||
                        it.userId.lowercase(Locale.US).startsWith(clean)
                }.sortedBy {
                    when {
                        it.usernameLower.startsWith(clean) -> 0
                        it.displayNameLower.startsWith(clean) -> 1
                        else -> 2
                    }
                }
            }
            Result.success(filtered)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, "publicProfiles")
            Result.failure(e)
        }
    }

    suspend fun updatePublicProfile(
        displayName: String,
        username: String,
        bio: String,
        discoverable: Boolean,
    ): Result<Unit> {
        val uid = auth.currentUser?.uid
        val path = "publicProfiles/${uid ?: "unauthenticated"}"
        return try {
            val currentUid = requireUserId()
            val trimmedName = displayName.trim()
            val trimmedUsername = sanitizeUsername(username)
            val trimmedBio = bio.trim()

            require(trimmedName.length in 1..80) { "Display name must be between 1 and 80 characters." }
            require(trimmedUsername.length in 3..40) { "Username must be 3 to 40 characters (letters, numbers, underscores)." }
            require(trimmedBio.length <= 240) { "Bio must be 240 characters or fewer." }

            val updates = mapOf(
                "displayName" to trimmedName,
                "displayNameLower" to trimmedName.lowercase(Locale.US),
                "username" to trimmedUsername,
                "usernameLower" to trimmedUsername.lowercase(Locale.US),
                "bio" to trimmedBio,
                "discoverable" to discoverable,
                "updatedAt" to FieldValue.serverTimestamp(),
            )
            db.collection("publicProfiles").document(currentUid).update(updates).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun updatePresence(online: Boolean): Result<Unit> {
        val uid = auth.currentUser?.uid ?: return Result.success(Unit)
        return try {
            db.collection("publicProfiles").document(uid)
                .update(
                    mapOf(
                        "online" to online,
                        "lastSeen" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    )
                )
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "publicProfiles/$uid")
            Result.failure(e)
        }
    }

    suspend fun updatePreferences(
        notificationsEnabled: Boolean,
        readReceiptsEnabled: Boolean,
        showOnlineStatus: Boolean,
    ): Result<Unit> {
        val uid = auth.currentUser?.uid
        val path = "users/${uid ?: "unauthenticated"}"
        return try {
            val currentUid = requireUserId()
            db.collection("users").document(currentUid)
                .update(
                    mapOf(
                        "notificationsEnabled" to notificationsEnabled,
                        "readReceiptsEnabled" to readReceiptsEnabled,
                        "showOnlineStatus" to showOnlineStatus,
                        "updatedAt" to FieldValue.serverTimestamp(),
                    )
                )
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    fun observeContacts(userId: String): Flow<List<ContactEntry>> =
        db.collection("users").document(userId).collection("contacts")
            .snapshots()
            .map { snapshot ->
                snapshot.toObjects(ContactEntry::class.java, ServerTimestampBehavior.ESTIMATE)
                    .sortedBy { it.displayName.lowercase(Locale.US) }
            }
            .catch { error ->
                if (auth.currentUser?.uid == userId) {
                    handleFirestoreError(error, OperationType.LIST, "users/$userId/contacts")
                }
                throw error
            }

    suspend fun addContact(profile: PublicProfile): Result<Unit> {
        val uid = auth.currentUser?.uid
        val path = "users/${uid ?: "unauthenticated"}/contacts/${profile.userId}"
        return try {
            val currentUid = requireUserId()
            require(profile.userId.isNotBlank() && profile.userId != currentUid) {
                "Cannot add this user as a contact."
            }
            val payload = buildMap<String, Any> {
                put("peerId", profile.userId)
                put("displayName", profile.displayName.ifBlank { profile.username }.take(80))
                put("username", profile.username.take(40))
                if (profile.photoUrl.isNotBlank()) put("photoUrl", profile.photoUrl.take(1000))
                put("addedAt", FieldValue.serverTimestamp())
            }
            db.collection("users").document(currentUid)
                .collection("contacts").document(profile.userId)
                .set(payload)
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun removeContact(peerId: String): Result<Unit> {
        val uid = auth.currentUser?.uid
        val path = "users/${uid ?: "unauthenticated"}/contacts/$peerId"
        return try {
            val currentUid = requireUserId()
            db.collection("users").document(currentUid)
                .collection("contacts").document(peerId)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    suspend fun getPublicProfile(peerId: String): Result<PublicProfile?> {
        return try {
            requireUserId()
            val snapshot = db.collection("publicProfiles").document(peerId).get().await()
            Result.success(
                if (snapshot.exists()) {
                    snapshot.toObject(PublicProfile::class.java, ServerTimestampBehavior.ESTIMATE)
                } else {
                    null
                }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, "publicProfiles/$peerId")
            Result.failure(e)
        }
    }

    companion object {
        fun sanitizeUsername(raw: String): String {
            val cleaned = raw.trim()
                .removePrefix("@")
                .lowercase(Locale.US)
                .replace("[^a-z0-9_]+".toRegex(), "_")
                .trim('_')
            return if (cleaned.length >= 3) cleaned.take(40) else "user_${cleaned.ifEmpty { "mkd" }}".take(40)
        }
    }
}
