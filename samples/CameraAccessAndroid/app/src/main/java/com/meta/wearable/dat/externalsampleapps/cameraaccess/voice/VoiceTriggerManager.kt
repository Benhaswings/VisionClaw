/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This source code is licensed under the license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import android.speech.RecognizerIntent
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Represents the current state of voice trigger listening.
 */
sealed class VoiceState {
    object Idle : VoiceState()      // Not initialized or stopped
    object Ready : VoiceState()     // Initialized and ready to listen
    object Listening : VoiceState() // Actively listening
    object Detecting : VoiceState() // Speech detected, processing
    data class Error(val message: String) : VoiceState() // Error occurred with message
}

/**
 * Voice trigger manager for background voice activation.
 *
 * Uses Android's SpeechRecognizer to listen for a wake phrase on the phone's
 * microphone. When detected, triggers the capture flow. This enables hands-free
 * activation when glasses mode is active - the phone mic is always available
 * while the glasses mic is only accessible during DAT sessions.
 *
 * Design: Silent background listening. The user says "Hey Zulu" into their
 * phone's microphone (phone should be in pocket or nearby), and capture starts.
 * Works even when the app is in background or screen is off.
 */
class VoiceTriggerManager(
    private val context: Context,
    private val coroutineScope: CoroutineScope
) {
    companion object {
        private const val TAG = "VoiceTriggerManager"

        // Wake phrase variations to match
        val WAKE_PHRASES = setOf(
            "hey zulu",
            "zulu",
            "hey zeus",  // Variant user might try
        )

        // Sensitivity threshold - phrases must contain at least one wake phrase word
        // This reduces false positives while being lenient on accents/speech
        val WAKE_WORDS = setOf("zulu", "zeus", "call", "claude")

        /**
         * Checks if the given text matches a wake phrase.
         * Accessible from VoiceTriggerService for broadcast-based triggering.
         */
        fun isWakePhrase(text: String): Boolean {
            // Exact match for primary phrase
            if (text in WAKE_PHRASES) return true

            // Contains check for partial matches and variants
            for (phrase in WAKE_PHRASES) {
                if (text.contains(phrase)) return true
            }

            // Check for wake words
            for (word in WAKE_WORDS) {
                if (text.contains(word, ignoreCase = true)) {
                    return true
                }
            }

            return false
        }

        /**
         * Creates a RecognitionListener for voice trigger detection.
         */
        fun createRecognitionListener(
            onTriggered: (phrase: String) -> Unit,
            coroutineScope: CoroutineScope,
            voiceState: MutableStateFlow<VoiceState>,
            lastTriggerTime: MutableStateFlow<Long>
        ): RecognitionListener {
            return object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    Log.d(TAG, "Speech recognizer ready")
                    voiceState.value = VoiceState.Ready
                }

                override fun onBeginningOfSpeech() {
                    Log.d(TAG, "Speech detected")
                    voiceState.value = VoiceState.Detecting
                }

                override fun onEndOfSpeech() {
                    Log.d(TAG, "Speech ended")
                    voiceState.value = VoiceState.Listening
                }

                override fun onResults(results: Bundle?) {
                    val alternatives = results?.getStringArrayList(RecognizerIntent.EXTRA_RESULTS)
                    if (alternatives != null && alternatives.isNotEmpty()) {
                        val recognizedText = alternatives[0].lowercase(Locale.getDefault())
                        Log.d(TAG, "Recognized: '$recognizedText' from alternatives: $alternatives")

                        if (isWakePhrase(recognizedText)) {
                            val now = System.currentTimeMillis()
                            val cooldownMs = 5000L
                            if (now - lastTriggerTime.value > cooldownMs) {
                                lastTriggerTime.value = now
                                coroutineScope.launch {
                                    onTriggered(recognizedText)
                                }
                            } else {
                                Log.d(TAG, "Trigger suppressed (cooldown)")
                            }
                        }
                    }
                    voiceState.value = VoiceState.Listening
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
                    voiceState.value = VoiceState.Error(errorMsg)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val alternatives = partialResults?.getStringArrayList(RecognizerIntent.EXTRA_RESULTS)
                    if (alternatives != null && alternatives.isNotEmpty()) {
                        Log.d(TAG, "Partial result: '${alternatives[0]}'")
                        // Check partial results for faster response
                        val partial = alternatives[0].lowercase(Locale.getDefault())
                        if (isWakePhrase(partial)) {
                            val now = System.currentTimeMillis()
                            val cooldownMs = 5000L
                            if (now - lastTriggerTime.value > cooldownMs) {
                                lastTriggerTime.value = now
                                coroutineScope.launch {
                                    onTriggered(partial)
                                }
                            }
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
    }

    private var speechRecognizer: SpeechRecognizer? = null
    private var isInitialized = false
    private var isCurrentlyListening = false

    private val _voiceState = MutableStateFlow<VoiceState>(VoiceState.Idle)
    val voiceState: StateFlow<VoiceState> = _voiceState

    private val _lastTriggerTime = MutableStateFlow(0L)
    val lastTriggerTime: Long get() = _lastTriggerTime.value

    // Minimum time between triggers to prevent spam (5 seconds)
    private val triggerCooldownMs = 5000L

    // The current trigger callback
    private var onTriggerCallback: ((phrase: String) -> Unit)? = null

    /**
     * Initialize the speech recognizer. Check for RECORD_AUDIO permission first.
     */
    fun initialize() {
        if (isInitialized) return

        if (!hasRecordAudioPermission()) {
            Log.w(TAG, "RECORD_AUDIO permission not granted - voice trigger disabled")
            return
        }

        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context)
            // Use instance method which uses _voiceState and _lastTriggerTime internally
            speechRecognizer?.setRecognitionListener(createRecognitionListener { phrase ->
                onTriggerCallback?.invoke(phrase)
            })
            isInitialized = true
            Log.i(TAG, "Voice trigger initialized - listening for: $WAKE_PHRASES")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize SpeechRecognizer", e)
        }
    }

    /**
     * Set the callback to be invoked when a wake phrase is detected.
     * Call this before startListening() for the callback to be active.
     */
    fun setOnTriggerCallback(callback: (phrase: String) -> Unit) {
        // Recreate the listener with the new callback
        onTriggerCallback = callback
        if (isInitialized) {
            speechRecognizer?.setRecognitionListener(createRecognitionListener { phrase ->
                callback(phrase)
            })
        }
    }

    /**
     * Create a listener with only the onTriggered callback (for simplified usage)
     */
    private fun createRecognitionListener(onTriggered: (phrase: String) -> Unit): RecognitionListener {
        return object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                Log.d(TAG, "Speech recognizer ready")
                isCurrentlyListening = true
                _voiceState.value = VoiceState.Ready
            }

            override fun onBeginningOfSpeech() {
                Log.d(TAG, "Speech detected")
                _voiceState.value = VoiceState.Detecting
            }

            override fun onEndOfSpeech() {
                Log.d(TAG, "Speech ended")
                isCurrentlyListening = false
                _voiceState.value = VoiceState.Listening
            }

            override fun onResults(results: Bundle?) {
                val alternatives = results?.getStringArrayList(RecognizerIntent.EXTRA_RESULTS)
                if (alternatives != null && alternatives.isNotEmpty()) {
                    val recognizedText = alternatives[0].lowercase(Locale.getDefault())
                    Log.d(TAG, "Recognized: '$recognizedText' from alternatives: $alternatives")

                    if (isWakePhrase(recognizedText)) {
                        val now = System.currentTimeMillis()
                        if (now - _lastTriggerTime.value > triggerCooldownMs) {
                            _lastTriggerTime.value = now
                            coroutineScope.launch {
                                onTriggered(recognizedText)
                            }
                        }
                    }
                }
                _voiceState.value = VoiceState.Listening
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
                isCurrentlyListening = false
                _voiceState.value = VoiceState.Error(errorMsg)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val alternatives = partialResults?.getStringArrayList(RecognizerIntent.EXTRA_RESULTS)
                if (alternatives != null && alternatives.isNotEmpty()) {
                    Log.d(TAG, "Partial result: '${alternatives[0]}'")
                    // Check partial results for faster response
                    val partial = alternatives[0].lowercase(Locale.getDefault())
                    if (isWakePhrase(partial)) {
                        val now = System.currentTimeMillis()
                        if (now - _lastTriggerTime.value > triggerCooldownMs) {
                            _lastTriggerTime.value = now
                            coroutineScope.launch {
                                onTriggered(partial)
                            }
                        }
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

    /**
     * Start listening for voice activation. Call when entering glasses mode.
     */
    fun startListening() {
        if (!isInitialized) {
            Log.w(TAG, "Voice trigger not initialized")
            return
        }

        if (isCurrentlyListening) {
            Log.d(TAG, "Already listening")
            return
        }

        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            }

            speechRecognizer?.startListening(intent)
            isCurrentlyListening = true
            _voiceState.value = VoiceState.Listening
            Log.i(TAG, "Started voice listening")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start listening", e)
            _voiceState.value = VoiceState.Error(e.message ?: "Unknown error starting")
        }
    }

    /**
     * Stop listening for voice activation. Call when exiting glasses mode.
     */
    fun stopListening() {
        if (isCurrentlyListening) {
            try {
                speechRecognizer?.stopListening()
                Log.d(TAG, "Stopped voice listening")
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping listener: ${e.message}")
            }
        }
        isCurrentlyListening = false
        _voiceState.value = VoiceState.Idle
    }

    /**
     * Destroy the recognizer. Call when the app is shutting down or leaving glasses mode.
     */
    fun destroy() {
        stopListening()
        speechRecognizer?.destroy()
        speechRecognizer = null
        isInitialized = false
        _voiceState.value = VoiceState.Idle
        Log.i(TAG, "Voice trigger destroyed")
    }

    private fun isWakePhrase(text: String): Boolean {
        // Exact match for primary phrase
        if (text in WAKE_PHRASES) return true

        // Contains check for partial matches and variants
        for (phrase in WAKE_PHRASES) {
            if (text.contains(phrase)) return true
        }

        // Check for wake words
        for (word in WAKE_WORDS) {
            if (text.contains(word, ignoreCase = true)) {
                return true
            }
        }

        return false
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }
}