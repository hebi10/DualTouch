package com.hebi.dualtouch.update

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.ActivityResult.RESULT_IN_APP_UPDATE_FAILED
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability

internal class PlayUpdates(
    private val activity: Activity,
    restored: Bundle?,
) {
    private val manager = runCatching { AppUpdateManagerFactory.create(activity) }.getOrNull()
    private val options = AppUpdateOptions.defaultOptions(AppUpdateType.FLEXIBLE)
    private var preview = if ((activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
        activity.intent.getStringExtra("playUpdatePreview")
    } else null
    private var phase = UpdatePhase.UNAVAILABLE
    private var offerVisible = false
    private var deferredOffer = restored?.getBoolean("playUpdateOfferDeferred") ?: false
    private var deferredInstall = restored?.getBoolean("playUpdateInstallDeferred") ?: false
    private var requested = restored?.getBoolean("playUpdateRequested") ?: false
    private var sawDownload = restored?.getBoolean("playUpdateSawDownload") ?: false
    private var installRequested = false
    private var failed = false
    private var resumed = false
    private var closed = false
    private var revision = 0
    private var actionRevision = 0
    var busy = false
        private set
    var onChanged: (() -> Unit)? = null
    val installationFailed get() = failed && phase == UpdatePhase.DOWNLOADED

    private val listener = InstallStateUpdatedListener { state ->
        if (!closed) {
            revision++
            val status = state.installStatus()
            when (status) {
                InstallStatus.FAILED, InstallStatus.CANCELED -> {
                    markDownloadFinished(status == InstallStatus.FAILED)
                    phase = UpdatePhase.UNAVAILABLE
                    refresh()
                }
                InstallStatus.INSTALLED -> {
                    markDownloadFinished(false)
                    phase = UpdatePhase.UNAVAILABLE
                }
                else -> installPhase(status)?.let { accept(it, status) }
            }
            onChanged?.invoke()
        }
    }

    init {
        if (preview == null) runCatching { manager?.registerListener(listener) }
    }

    fun save(outState: Bundle) {
        outState.putBoolean("playUpdateOfferDeferred", deferredOffer || offerVisible)
        outState.putBoolean("playUpdateInstallDeferred", deferredInstall)
        outState.putBoolean("playUpdateRequested", requested)
        outState.putBoolean("playUpdateSawDownload", sawDownload)
    }

    fun resume() {
        resumed = true
        refresh()
    }

    fun pause() {
        resumed = false
        hideShownOffer()
        cancelPendingAction()
    }

    fun cancelPendingAction() {
        actionRevision++
        busy = false
        onChanged?.invoke()
    }

    fun close() {
        closed = true
        resumed = false
        onChanged = null
        runCatching { manager?.unregisterListener(listener) }
    }

    fun result(requestCode: Int, resultCode: Int) {
        if (requestCode != REQUEST_CODE) return
        requested = resultCode == Activity.RESULT_OK
        if (!requested) sawDownload = false
        failed = resultCode == RESULT_IN_APP_UPDATE_FAILED
        refresh()
    }

    fun prompt(safe: Boolean): UpdatePrompt? = updatePrompt(
        phase, safe && resumed, deferredOffer, deferredInstall, failed,
    )

    fun noteOfferVisible(prompt: UpdatePrompt) {
        if (prompt == UpdatePrompt.DOWNLOAD || prompt == UpdatePrompt.STORE) offerVisible = true
    }

    fun hideShownOffer() {
        if (offerVisible) {
            offerVisible = false
            deferredOffer = true
        }
    }

    fun dismiss(prompt: UpdatePrompt) {
        offerVisible = false
        cancelPendingAction()
        if (prompt == UpdatePrompt.INSTALL) deferredInstall = true else deferredOffer = true
        failed = false
        onChanged?.invoke()
    }

    private fun refresh() {
        val testState = preview
        if (testState != null) {
            phase = when (testState) {
                "available", "cancelled", "failed" -> UpdatePhase.FLEXIBLE
                "store" -> UpdatePhase.STORE_ONLY
                "downloading" -> UpdatePhase.DOWNLOADING
                "ready" -> UpdatePhase.DOWNLOADED
                else -> UpdatePhase.UNAVAILABLE
            }
            onChanged?.invoke()
            return
        }
        val token = ++revision
        manager?.appUpdateInfo?.addOnSuccessListener { info ->
            if (!closed && token == revision) {
                accept(info.phase(), info.installStatus())
                onChanged?.invoke()
            }
        }?.addOnFailureListener {
            if (!closed && token == revision) {
                if (phase != UpdatePhase.DOWNLOADED && phase != UpdatePhase.DOWNLOADING) {
                    phase = UpdatePhase.UNAVAILABLE
                }
                onChanged?.invoke()
            }
        }
    }

    fun perform(prompt: UpdatePrompt, isSafe: () -> Boolean) {
        if (busy || !resumed || !isSafe()) return
        preview?.let { mode ->
            when {
                prompt == UpdatePrompt.INSTALL -> {
                    preview = "none"
                    deferredInstall = true
                }
                mode == "failed" -> {
                    failed = true
                    onChanged?.invoke()
                    return
                }
                mode == "available" -> {
                    preview = "ready"
                    deferredOffer = true
                }
                else -> deferredOffer = true
            }
            failed = false
            refresh()
            return
        }
        val play = manager ?: return
        busy = true
        onChanged?.invoke()
        revision++
        val token = ++actionRevision
        play.appUpdateInfo.addOnSuccessListener { info ->
            if (closed || token != actionRevision) return@addOnSuccessListener
            busy = false
            accept(info.phase(), info.installStatus())
            if (!resumed || !isSafe()) {
                onChanged?.invoke()
                return@addOnSuccessListener
            }
            failed = false
            when {
                prompt == UpdatePrompt.INSTALL && phase == UpdatePhase.DOWNLOADED -> {
                    busy = true
                    installRequested = true
                    play.completeUpdate().addOnCompleteListener { result ->
                        if (!closed && token == actionRevision) {
                            busy = false
                            failed = !result.isSuccessful
                            deferredInstall = result.isSuccessful
                            if (!result.isSuccessful) installRequested = false
                            onChanged?.invoke()
                        }
                    }
                }
                (prompt == UpdatePrompt.STORE && (phase == UpdatePhase.STORE_ONLY || phase == UpdatePhase.FLEXIBLE)) ||
                    (prompt == UpdatePrompt.RETRY && phase == UpdatePhase.STORE_ONLY) -> {
                    if (openPlayPage()) {
                        hideShownOffer()
                        deferredOffer = true
                    } else {
                        failed = true
                    }
                }
                prompt == UpdatePrompt.RETRY || prompt == UpdatePrompt.DOWNLOAD -> {
                    if (phase != UpdatePhase.FLEXIBLE) {
                        onChanged?.invoke()
                        return@addOnSuccessListener
                    }
                    val started = runCatching {
                        play.startUpdateFlowForResult(info, activity, options, REQUEST_CODE)
                    }.getOrDefault(false)
                    if (started) hideShownOffer()
                    deferredOffer = deferredOffer || started
                    failed = !started
                }
            }
            onChanged?.invoke()
        }.addOnFailureListener {
            if (!closed && token == actionRevision) {
                busy = false
                failed = true
                onChanged?.invoke()
            }
        }
    }

    private fun AppUpdateInfo.phase(): UpdatePhase = installPhase(installStatus()) ?: when {
        updateAvailability() != UpdateAvailability.UPDATE_AVAILABLE -> UpdatePhase.UNAVAILABLE
        isUpdateTypeAllowed(options) -> UpdatePhase.FLEXIBLE
        else -> UpdatePhase.STORE_ONLY
    }

    private fun installPhase(status: Int): UpdatePhase? = when (status) {
        InstallStatus.DOWNLOADED -> UpdatePhase.DOWNLOADED
        InstallStatus.PENDING, InstallStatus.DOWNLOADING, InstallStatus.INSTALLING -> UpdatePhase.DOWNLOADING
        else -> null
    }

    private fun accept(next: UpdatePhase, status: Int) {
        if (next == UpdatePhase.DOWNLOADING) sawDownload = true
        when {
            status == InstallStatus.FAILED -> markDownloadFinished(true)
            status == InstallStatus.CANCELED || status == InstallStatus.INSTALLED -> markDownloadFinished(false)
            next == UpdatePhase.DOWNLOADED -> {
                requested = false
                sawDownload = false
            }
            sawDownload && (next == UpdatePhase.FLEXIBLE || next == UpdatePhase.STORE_ONLY) ->
                markDownloadFinished(true)
        }
        phase = next
    }

    private fun markDownloadFinished(wasFailure: Boolean) {
        if (requested || installRequested) failed = wasFailure
        if (installRequested && wasFailure) deferredInstall = false
        installRequested = false
        requested = false
        sawDownload = false
    }

    private fun openPlayPage(): Boolean {
        val id = activity.packageName
        return try {
            activity.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$id")).setPackage("com.android.vending"),
            )
            true
        } catch (_: ActivityNotFoundException) {
            try {
                activity.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$id")),
                )
                true
            } catch (_: ActivityNotFoundException) {
                false
            }
        }
    }

    private companion object {
        const val REQUEST_CODE = 59311
    }
}
