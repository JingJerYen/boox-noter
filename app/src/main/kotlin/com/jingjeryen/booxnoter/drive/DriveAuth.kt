package com.jingjeryen.booxnoter.drive

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.TimeUnit

/**
 * Drive access with Google Identity Services' AuthorizationClient, scope `drive.file` only (SPEC §7).
 * The app is recognised by its package name and signing certificate (an Android OAuth client in
 * Google Cloud), so no client id is compiled in. The user consents once, in [connect]; after that
 * [tokenOrNull] gets a fresh token without any screen, also from a background worker.
 */
object DriveAuth {
    const val SCOPE = "https://www.googleapis.com/auth/drive.file"
    const val REQUEST_CODE = 4711

    private fun request() = AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(SCOPE))).build()

    /** A token if access was granted before; null if the user still has to consent. Blocking. */
    fun tokenOrNull(context: Context): String? {
        val r = Tasks.await(Identity.getAuthorizationClient(context).authorize(request()), 60, TimeUnit.SECONDS)
        return if (r.hasResolution()) null else r.accessToken
    }

    /** Tells Play services a token stopped working (HTTP 401), so the next request mints a new one. */
    fun invalidate(context: Context, token: String) {
        runCatching { GoogleAuthUtil.clearToken(context, token) }
    }

    /**
     * Asks for access, showing Google's account and consent screen when needed. [done] gets the
     * token, or the error; when the screen is shown, the result arrives through [onActivityResult].
     */
    fun connect(activity: Activity, done: (Result<String>) -> Unit) {
        Identity.getAuthorizationClient(activity).authorize(request())
            .addOnSuccessListener { r ->
                val pending = r.pendingIntent
                if (r.hasResolution() && pending != null) {
                    pendingDone = done
                    runCatching {
                        activity.startIntentSenderForResult(pending.intentSender, REQUEST_CODE, null, 0, 0, 0)
                    }.onFailure { pendingDone = null; done(Result.failure(it)) }
                } else deliver(r, done)
            }
            .addOnFailureListener { done(Result.failure(it)) }
    }

    private var pendingDone: ((Result<String>) -> Unit)? = null

    /** Call from Activity.onActivityResult; returns whether it was the consent screen's result. */
    fun onActivityResult(activity: Activity, requestCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST_CODE) return false
        val done = pendingDone ?: return true
        pendingDone = null
        runCatching { Identity.getAuthorizationClient(activity).getAuthorizationResultFromIntent(data) }
            .onSuccess { deliver(it, done) }
            .onFailure { done(Result.failure(it)) }
        return true
    }

    private fun deliver(r: AuthorizationResult, done: (Result<String>) -> Unit) {
        val t = r.accessToken
        done(if (t != null) Result.success(t) else Result.failure(IllegalStateException("沒有取得授權")))
    }
}
