/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This source code is licensed under the license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.pm.ServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import android.speech.RecognizerIntent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.meta.wearable.dat.externalsampleapps.cameraaccess.MainActivity
import com.meta.wearable.dat.externalsampleapps.zulu.R

/**
 * Foreground service for continuous voice trigger listening.
 *
 * This service runs as a foreground service to allow SpeechRecognizer
 * to work even when the app is in the background. It listens for wake
 * phrases like "hey zulu" and broadcasts them via local broadcast.
 *
 * Required for hands-free voice activation of glasses capture.
 */
class VoiceTriggerService : Service() {

    companion object {
        private const val TAG = "VoiceTriggerService"
        private const val CHANNEL_ID = "voice_trigger_channel"
        private const val CHANNEL_NAME = "Voice activation"
        private const val NOTIFICATION_ID = 1002
        private const val ACTION_START = "com.meta.wearable.dat.externalsampleapps.cameraaccess.voice.START"
        private const val ACTION_STOP = "com.meta.wearable.dat.externalsampleapps.cameraaccess.voice.STOP"
        private const val BROADCAST_ACTION_TRIGGER = "com.meta.wearable.dat.externalsampleapps.cameraaccess.voice.TRIGGER"

        fun start(context: Context) {
            val intent = Intent(context, VoiceTriggerService::class.java).apply {
                `package` = context.packageName
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, VoiceTriggerService::class.java).apply {
                `package` = context.packageName
                action = ACTION_STOP
            }
            context.stopService(intent)
        }
    }

    private var speechRecognizer: SpeechRecognizer? = null
    private var isRunning = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "VoiceTriggerService created")
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "VoiceTriggerService started with action: ${intent?.action}")

        when (intent?.action) {
            ACTION_START -> startListening()
            ACTION_STOP -> stopListening()
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.d(TAG, "VoiceTriggerService destroyed")
        stopListening()
        speechRecognizer?.destroy()
        speechRecognizer = null
        super.onDestroy()
    }

    private fun startListening() {
        if (isRunning) {
            Log.d(TAG, "Already listening")
            return
        }

        if (!hasRecordAudioPermission()) {
            Log.w(TAG, "RECORD_AUDIO permission not granted - cannot start voice listening")
            return
        }

        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer?.setRecognitionListener(createRecognitionListener())

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            }

            speechRecognizer?.startListening(intent)
            isRunning = true
            startForeground(NOTIFICATION_ID, createNotification())
            Log.i(TAG, "Voice listening started")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start voice listening", e)
        }
    }

    private fun stopListening() {
        if (!isRunning) return

        try {
            speechRecognizer?.stopListening()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping listener: ${e.message}")
        }

        isRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        Log.i(TAG, "Voice listening stopped")
    }

    private fun createRecognitionListener(): RecognitionListener {
        return object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                Log.d(TAG, "Speech recognizer ready")
            }

            override fun onBeginningOfSpeech() {
                Log.d(TAG, "Speech detected")
            }

            override fun onEndOfSpeech() {
                Log.d(TAG, "Speech ended")
            }

            override fun onResults(results: Bundle?) {
                val alternatives = results?.getStringArrayList(RecognizerIntent.EXTRA_RESULTS)
                if (alternatives != null && alternatives.isNotEmpty()) {
                    val recognizedText = alternatives[0].lowercase()
                    Log.d(TAG, "Recognized: '$recognizedText' from alternatives: $alternatives")

                    if (VoiceTriggerManager.isWakePhrase(recognizedText)) {
                        Log.i(TAG, "Wake phrase detected: '$recognizedText'")
                        // Broadcast the trigger for the app to handle
                        sendBroadcast(Intent(BROADCAST_ACTION_TRIGGER).putExtra("phrase", recognizedText))
                    }
                }
            }

            override fun onError(error: Int) {
                val errorMsg = when (error) {
                    SpeechRecognizer.ERROR_AUDIO -> "Audio error"
                    SpeechRecognizer.ERROR_CLIENT -> "Client side error"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Insufficient permissions"
                    SpeechRecognizer.ERROR_NETWORK -> "Network error"
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network timeout"
                    SpeechRecognizer.ERROR_NO_MATCH -> "No match"
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recognizer busy"
                    SpeechRecognizer.ERROR_SERVER -> "Server error"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech"
                    else -> "Unknown error: $error"
                }
                Log.w(TAG, "Speech error: $errorMsg")

                // Restart listening after error if still running
                if (isRunning) {
                    Handler(Looper.getMainLooper()).postDelayed({
                        if (isRunning) {
                            val retryIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                            }
                            speechRecognizer?.startListening(retryIntent)
                        }
                    }, 500)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val alternatives = partialResults?.getStringArrayList(RecognizerIntent.EXTRA_RESULTS)
                if (alternatives != null && alternatives.isNotEmpty()) {
                    val partial = alternatives[0].lowercase()
                    Log.d(TAG, "Partial result: '$partial'")
                    if (VoiceTriggerManager.isWakePhrase(partial)) {
                        Log.i(TAG, "Wake phrase detected (partial): '$partial'")
                        sendBroadcast(Intent(BROADCAST_ACTION_TRIGGER).putExtra("phrase", partial))
                    }
                }
            }

            override fun onRmsChanged(rmsdB: Float) {
                Log.d(TAG, "RMS changed: $rmsdB")
            }

            override fun onBufferReceived(buffer: ByteArray?) {
                Log.d(TAG, "Buffer received: ${buffer?.size} bytes")
            }

            @Deprecated("Deprecated in Android")
            override fun onEvent(eventType: Int, params: Bundle?) {
                Log.d(TAG, "Event: $eventType, params: $params")
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Shown when voice activation is active"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
            }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Voice activation active")
            .setContentText("Say 'Hey Zulu' to start capture")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)

        val notification = builder.build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        return notification
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }
}