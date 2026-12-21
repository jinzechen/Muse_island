package io.github.jinzechen.museisland

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * 助理角色资格所需的识别服务。离线唤醒词/转写引擎尚未接入（里程碑2），
 * 这里如实报错，不假装识别成功。助手的通话通道接通后在此转发音频。
 */
class IslandRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, callback: Callback) {
        Log.i(TAG, "recognition requested, engine not wired yet")
        try {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                callback.error(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
            } else {
                callback.error(SpeechRecognizer.ERROR_CLIENT)
            }
        } catch (e: Exception) {
            Log.w(TAG, "callback error", e)
        }
    }

    override fun onCancel(callback: Callback) {}
    override fun onStopListening(callback: Callback) {}

    private companion object {
        const val TAG = "IslandRecognition"
    }
}
