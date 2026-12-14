package dev.megaclient.debug

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.TextView
import dev.megaclient.MainActivity
import dev.megaclient.MegaClientApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Debug builds only: signs in to a throwaway anonymous MEGA "ephemeral++" account, for testing
 * without a real account, then opens the app.
 *
 * - `adb shell am start -n dev.megaclient/.debug.DevAccountActivity` resumes the account saved in
 *   the app's files, or creates a new one.
 * - `... --es session <id>` resumes a given account (after a reinstall wiped the app's data).
 *
 * The session id is written to files/dev-ephemeral-session, where `adb exec-out run-as` can copy
 * it off the device. It is a credential for the throwaway account only.
 */
class DevAccountActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val status = TextView(this).apply { setPadding(48, 96, 48, 48); text = "Signing in to the dev account…" }
        setContentView(status)
        val saved = File(filesDir, SESSION_FILE)
        val existing = intent.getStringExtra("session") ?: saved.takeIf { it.exists() }?.readText()?.trim()
        val graph = (application as MegaClientApp).graph
        scope.launch {
            try {
                val session = graph.session.signInEphemeral(existing)
                saved.writeText(session)
                Log.i(TAG, if (existing == null) "created new ephemeral account" else "resumed ephemeral account")
                startActivity(Intent(this@DevAccountActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
                finish()
            } catch (e: Exception) {
                Log.e(TAG, "dev sign-in failed", e)
                status.text = "Dev sign-in failed: $e"
            }
        }
    }

    private companion object {
        const val TAG = "DevAccount"
        const val SESSION_FILE = "dev-ephemeral-session"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    }
}
