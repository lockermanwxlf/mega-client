package dev.megaclient.ui.lock

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.biometric.BiometricManager.Authenticators
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import dev.megaclient.session.SessionVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import javax.crypto.Cipher
import kotlin.coroutines.resume

sealed interface PromptResult {
    data class Success(val cipher: Cipher?) : PromptResult
    data object Cancelled : PromptResult
    data class Failed(val message: String) : PromptResult
}

sealed interface UnlockResult {
    data class Unlocked(val secrets: dev.megaclient.session.Secrets) : UnlockResult
    data object Cancelled : UnlockResult
    data class Failed(val message: String) : UnlockResult

    /** The key was destroyed by Android (the phone's screen lock was removed). */
    data object KeyLost : UnlockResult
}

/** Whether the phone has a screen lock, which the app lock needs. */
fun hasScreenLock(context: Context): Boolean =
    context.getSystemService(KeyguardManager::class.java).isDeviceSecure

/**
 * Shows Android's own unlock prompt: fingerprint or face where set up, with the phone's PIN,
 * pattern or password always offered too. With [cipher] (Android 11 and up), success unlocks it.
 */
suspend fun FragmentActivity.systemPrompt(title: String, subtitle: String?, cipher: Cipher?): PromptResult =
    suspendCancellableCoroutine { cont ->
        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (cont.isActive) cont.resume(PromptResult.Success(result.cryptoObject?.cipher))
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (!cont.isActive) return
                    val cancelled = errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                        errorCode == BiometricPrompt.ERROR_CANCELED ||
                        errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON
                    cont.resume(if (cancelled) PromptResult.Cancelled else PromptResult.Failed(errString.toString()))
                }
            },
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .apply { if (subtitle != null) setSubtitle(subtitle) }
            .setAllowedAuthenticators(
                // Android 9 and 10 can't combine strong biometrics with the screen lock.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL
                else Authenticators.BIOMETRIC_WEAK or Authenticators.DEVICE_CREDENTIAL,
            )
            .build()
        if (cipher != null) prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher)) else prompt.authenticate(info)
        cont.invokeOnCancellation { prompt.cancelAuthentication() }
    }

/** Asks the user to unlock, then reads the locked session. */
suspend fun FragmentActivity.unlockSession(vault: SessionVault, title: String, subtitle: String?): UnlockResult {
    val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    val cipher = if (modern) {
        try {
            withContext(Dispatchers.IO) { vault.unlockCipher() }
        } catch (e: KeyPermanentlyInvalidatedException) {
            return UnlockResult.KeyLost
        } catch (e: Exception) {
            return UnlockResult.Failed(e.message ?: "The lock key can't be used")
        }
    } else null
    return when (val result = systemPrompt(title, subtitle, cipher)) {
        PromptResult.Cancelled -> UnlockResult.Cancelled
        is PromptResult.Failed -> UnlockResult.Failed(result.message)
        is PromptResult.Success -> try {
            withContext(Dispatchers.IO) {
                // Before Android 11 the key opens for a few seconds after any unlock.
                UnlockResult.Unlocked(vault.openLocked(result.cipher ?: vault.unlockCipher()))
            }
        } catch (e: KeyPermanentlyInvalidatedException) {
            UnlockResult.KeyLost
        } catch (e: Exception) {
            UnlockResult.Failed(e.message ?: "Couldn't read the saved sign-in")
        }
    }
}
