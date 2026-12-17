package com.ridervoice.security

import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseAuthRecentLoginRequiredException
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.PhoneAuthCredential
import com.google.firebase.auth.UserProfileChangeRequest
import kotlinx.coroutines.tasks.await
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AuthRepository @Inject constructor() {

    private val auth = FirebaseAuth.getInstance()

    fun isUserLoggedIn(): Boolean {
        return auth.currentUser != null
    }

    suspend fun getAuthToken(): String? {
        val user = auth.currentUser ?: return null
        return try {
            val result = user.getIdToken(false).await()
            result.token
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    suspend fun signInAnonymously(): String? {
        val existing = auth.currentUser
        if (existing != null) {
            if (existing.isAnonymous || existing.email?.endsWith("@guest.ridervoice.local") == true) {
                return null
            }
            signOut()
        }
        return try {
            auth.signInAnonymously().await()
            null
        } catch (e: Exception) {
            val isRestricted = e.message?.contains("ADMIN_ONLY_OPERATION") == true ||
                e.message?.contains("admin-restricted-operation") == true ||
                (e is FirebaseAuthException && e.errorCode == "ERROR_OPERATION_NOT_ALLOWED")

            if (isRestricted || e !is FirebaseNetworkException) {
                try {
                    val guestUid = UUID.randomUUID().toString().replace("-", "").take(12)
                    val guestEmail = "guest_${guestUid}@guest.ridervoice.local"
                    val guestPass = "Gst!" + UUID.randomUUID().toString().replace("-", "").take(16) + "#9A"
                    auth.createUserWithEmailAndPassword(guestEmail, guestPass).await()
                    val profileUpdates = UserProfileChangeRequest.Builder()
                        .setDisplayName("Guest Rider")
                        .build()
                    auth.currentUser?.updateProfile(profileUpdates)?.await()
                    null
                } catch (fallbackErr: Exception) {
                    if (fallbackErr is FirebaseNetworkException) {
                        "Network error. Please check your internet connection."
                    } else {
                        fallbackErr.localizedMessage ?: "Guest sign-in failed."
                    }
                }
            } else {
                "Network error. Please check your internet connection."
            }
        }
    }

    fun signOut() {
        com.ridervoice.di.AppModule.AuthTokenCache.clear()
        auth.signOut()
    }

    sealed class DeleteAccountResult {
        object Success : DeleteAccountResult()
        object RequiresRecentLogin : DeleteAccountResult()
        data class Failure(val message: String) : DeleteAccountResult()
    }

    /**
     * Verifies the current Firebase user has a recent authentication session (<= 5 min) or
     * re-authenticates with [reauthPassword] BEFORE deleting backend user data.
     */
    suspend fun verifyDeleteEligibility(reauthPassword: String? = null): DeleteAccountResult {
        val user = auth.currentUser ?: return DeleteAccountResult.Failure("No signed-in account.")
        if (!reauthPassword.isNullOrBlank()) {
            val email = user.email
            if (email.isNullOrBlank()) {
                return DeleteAccountResult.RequiresRecentLogin
            }
            return try {
                val credential = EmailAuthProvider.getCredential(email, reauthPassword)
                user.reauthenticate(credential).await()
                DeleteAccountResult.Success
            } catch (e: FirebaseAuthRecentLoginRequiredException) {
                DeleteAccountResult.RequiresRecentLogin
            } catch (e: Exception) {
                DeleteAccountResult.Failure(e.localizedMessage ?: "Re-authentication failed.")
            }
        }
        if (user.isAnonymous || user.email?.endsWith("@guest.ridervoice.local") == true) {
            return DeleteAccountResult.Success
        }
        return try {
            val tokenResult = user.getIdToken(true).await()
            val authTimeSec = tokenResult.authTimestamp
            val nowSec = System.currentTimeMillis() / 1000L
            if (authTimeSec > 0L && (nowSec - authTimeSec) > 300L) {
                DeleteAccountResult.RequiresRecentLogin
            } else {
                DeleteAccountResult.Success
            }
        } catch (e: FirebaseAuthRecentLoginRequiredException) {
            DeleteAccountResult.RequiresRecentLogin
        } catch (e: Exception) {
            DeleteAccountResult.Failure(e.localizedMessage ?: "Unable to verify session.")
        }
    }

    suspend fun deleteFirebaseAccount(): DeleteAccountResult {
        return try {
            auth.currentUser?.delete()?.await()
            com.ridervoice.di.AppModule.AuthTokenCache.clear()
            auth.signOut()
            DeleteAccountResult.Success
        } catch (e: FirebaseAuthRecentLoginRequiredException) {
            // Do NOT sign out on recent-login error so the user can re-authenticate in place.
            DeleteAccountResult.RequiresRecentLogin
        } catch (e: Exception) {
            DeleteAccountResult.Failure(e.localizedMessage ?: "Account deletion failed.")
        }
    }

    suspend fun deleteAccount(): String? {
        return when (val res = deleteFirebaseAccount()) {
            is DeleteAccountResult.Success -> null
            is DeleteAccountResult.RequiresRecentLogin -> "Please re-authenticate to delete your account."
            is DeleteAccountResult.Failure -> res.message
        }
    }

    suspend fun signInWithGoogle(idToken: String): Boolean {
        return try {
            val credential = GoogleAuthProvider.getCredential(idToken, null)
            auth.signInWithCredential(credential).await()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    suspend fun signInWithPhoneAuthCredential(credential: PhoneAuthCredential): Boolean {
        return try {
            auth.signInWithCredential(credential).await()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    suspend fun signInWithEmail(email: String, password: String): String? {
        return try {
            auth.signInWithEmailAndPassword(email, password).await()
            null
        } catch (e: com.google.firebase.auth.FirebaseAuthInvalidCredentialsException) {
            "Wrong password. Please try again."
        } catch (e: com.google.firebase.auth.FirebaseAuthInvalidUserException) {
            "No account found with this email."
        } catch (e: Exception) {
            e.localizedMessage ?: "Sign-in failed."
        }
    }

    suspend fun createAccountWithEmail(email: String, password: String): String? {
        return try {
            auth.createUserWithEmailAndPassword(email, password).await()
            null
        } catch (e: com.google.firebase.auth.FirebaseAuthWeakPasswordException) {
            "Password must be at least 6 characters."
        } catch (e: com.google.firebase.auth.FirebaseAuthUserCollisionException) {
            "An account with this email already exists."
        } catch (e: Exception) {
            e.localizedMessage ?: "Registration failed."
        }
    }

    suspend fun sendPasswordResetEmail(email: String): String? {
        return try {
            auth.sendPasswordResetEmail(email).await()
            null
        } catch (e: com.google.firebase.auth.FirebaseAuthInvalidUserException) {
            "No account found with this email."
        } catch (e: Exception) {
            e.localizedMessage ?: "Failed to send reset email."
        }
    }
}
