package com.android.systemui.statusbar.phone

import android.os.SystemProperties

class FaceUnlockController private constructor() {

    private var faceUnlockImageView: FaceUnlockImageView? = null

    fun setFaceUnlockView(view: FaceUnlockImageView) {
        faceUnlockImageView = view
    }

    fun setBouncerState(state: FaceUnlockImageView.State) {
        if (!isSupported) return
        faceUnlockImageView?.postDelayed({
            faceUnlockImageView?.setState(state)
        }, 100)
    }
    
    companion object {
        /** True only on devices that use the software (Sense) face unlock provider. */
        @JvmStatic
        val isSupported: Boolean by lazy {
            SystemProperties.getBoolean("ro.face.sense_service", false)
        }

        @Volatile
        private var instance: FaceUnlockController? = null

        fun getInstance(): FaceUnlockController {
            return instance ?: synchronized(this) {
                instance ?: FaceUnlockController().also { instance = it }
            }
        }
    }
}
