package com.hebi.dualtouch.update

internal enum class UpdatePhase { UNAVAILABLE, FLEXIBLE, STORE_ONLY, DOWNLOADING, DOWNLOADED }

internal enum class UpdatePrompt { DOWNLOAD, STORE, INSTALL, RETRY }

internal fun updatePrompt(
    phase: UpdatePhase,
    canInterrupt: Boolean,
    deferredOffer: Boolean,
    deferredInstall: Boolean,
    failed: Boolean = false,
): UpdatePrompt? {
    if (!canInterrupt) return null
    if (phase == UpdatePhase.DOWNLOADED) return UpdatePrompt.INSTALL.takeUnless { deferredInstall }
    if (phase == UpdatePhase.DOWNLOADING) return null
    if (failed) return UpdatePrompt.RETRY
    if (deferredOffer) return null
    return when (phase) {
        UpdatePhase.FLEXIBLE -> UpdatePrompt.DOWNLOAD
        UpdatePhase.STORE_ONLY -> UpdatePrompt.STORE
        else -> null
    }
}
