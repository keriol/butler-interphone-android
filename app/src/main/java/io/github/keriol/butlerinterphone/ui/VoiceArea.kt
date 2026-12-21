package io.github.keriol.butlerinterphone.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal fun matchesVoiceTurn(pending: String?, state: InterphoneUiState): Boolean =
    pending != null && pending == state.requestId &&
        (state.phase == RequestPhase.Success || state.phase == RequestPhase.Error)

private enum class Stage(val label: String) {
    Idle("Ready to start"),
    Listen("Listening…"),
    Review("Check what I heard"),
    Wait("Waiting for reply…"),
    Speak("Speaking…"),
    Stopped("Call stopped"),
}

@Composable
internal fun VoiceArea(state: InterphoneUiState, send: (String) -> String?) {
    val context = LocalContext.current
    val speech = remember(context) { AndroidSpeech(context.applicationContext) }
    key(state.protocol, state.host, state.port, state.token, state.targetButlerName) {
        VoiceSession(state, send, speech, speech)
    }
}

@Composable
private fun VoiceSession(
    state: InterphoneUiState,
    send: (String) -> String?,
    input: SpeechInput,
    output: SpeechOutput,
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    var stage by remember { mutableStateOf(Stage.Idle) }
    var transcript by remember { mutableStateOf("") }
    var reply by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var resumed by remember { mutableStateOf(false) }
    val configured = isConnectionConfigured(state) && state.nodeManifest != null &&
        state.compatibilityError == null && selectedCompatibilityError(state) == null
    val canSend = configured && state.phase != RequestPhase.Sending
    val permission = Manifest.permission.RECORD_AUDIO
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) {
            failure = null
            stage = Stage.Listen
        } else {
            failure = "Microphone permission denied. Enable it in Settings or use Text."
        }
    }

    fun end() {
        stage = Stage.Idle
        pending = null
        transcript = ""
        reply = ""
        failure = null
    }

    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose {
            resumed = false
            end()
        }
    }

    if (resumed && configured) {
        LaunchedEffect(stage) {
            try {
                when (stage) {
                    Stage.Listen -> {
                        transcript = input.listen()
                        stage = Stage.Review
                    }
                    Stage.Speak -> {
                        output.speak(reply)
                        delay(400)
                        stage = Stage.Listen
                    }
                    else -> Unit
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error.message ?: "Voice unavailable."
                stage = Stage.Stopped
            }
        }
        LaunchedEffect(pending, state.requestId, state.phase) {
            if (stage == Stage.Wait && matchesVoiceTurn(pending, state)) {
                when (state.phase) {
                    RequestPhase.Success -> {
                        pending = null
                        reply = state.response.orEmpty()
                        stage = Stage.Speak
                    }
                    RequestPhase.Error -> {
                        pending = null
                        failure = state.error ?: "Request failed. Check before resending."
                        stage = Stage.Review
                    }
                    else -> Unit
                }
            }
        }
    } else if (!configured) {
        LaunchedEffect(Unit) { end() }
    }

    Column(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Voice · " + talkTargetLabel(state.targetButlerName), style = MaterialTheme.typography.titleLarge)
        Text(stage.label, color = MaterialTheme.colorScheme.primary)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!configured) Text("Check Connection and runtime compatibility first.")
            if (stage == Stage.Idle) {
                Text("Review each transcript before sending. Only text goes to your Butler. Listening resumes after playback.")
                if (state.phase == RequestPhase.Sending) Text("Waiting for the current request.")
            }
            failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (stage == Stage.Review) {
                OutlinedTextField(
                    value = transcript,
                    onValueChange = { transcript = it },
                    label = { Text("Transcript") },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 4,
                )
                Button(
                    onClick = {
                        keyboard?.hide()
                        failure = null
                        reply = ""
                        pending = send(transcript)
                        if (pending != null) stage = Stage.Wait
                        else failure = "Could not submit. Check Connection."
                    },
                    enabled = canSend && transcript.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Send") }
            } else if (transcript.isNotBlank()) {
                Text(transcript, color = MaterialTheme.colorScheme.primary)
            }
            if (reply.isNotBlank()) Text(reply)
        }
        if (stage == Stage.Idle || stage == Stage.Stopped || stage == Stage.Review) {
            Button(
                onClick = {
                    keyboard?.hide()
                    failure = null
                    if (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
                        stage = Stage.Listen
                    } else launcher.launch(permission)
                },
                enabled = resumed && canSend,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (stage == Stage.Idle) "Start call" else "Listen again") }
        }
        if (stage != Stage.Idle) {
            OutlinedButton(onClick = { end() }, modifier = Modifier.fillMaxWidth()) {
                Text("End call")
            }
        }
    }
}
