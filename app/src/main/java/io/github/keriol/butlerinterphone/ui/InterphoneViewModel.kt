package io.github.keriol.butlerinterphone.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.keriol.butlerinterphone.client.BifrostEndpointParts
import io.github.keriol.butlerinterphone.client.ButlerDirectoryEntry
import io.github.keriol.butlerinterphone.client.InterphoneClient
import io.github.keriol.butlerinterphone.client.InterphoneRequest
import io.github.keriol.butlerinterphone.settings.BifrostConnectionSettings
import io.github.keriol.butlerinterphone.settings.ConnectionSettingsStore
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class InterphoneViewModel(
    private val clientFactory: (String, String) -> InterphoneClient,
    private val settingsStore: ConnectionSettingsStore,
    initialEndpoint: BifrostEndpointParts = BifrostEndpointParts(),
    initialToken: String = "",
    private val requestIdFactory: () -> String = {
        UUID.randomUUID().toString()
    },
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        settingsStore.load()?.let {
            InterphoneUiState(
                protocol = it.protocol,
                host = it.host,
                port = it.port,
                token = it.token,
                targetButlerName = it.defaultButlerName,
            )
        } ?: InterphoneUiState(
            protocol = initialEndpoint.protocol,
            host = initialEndpoint.host,
            port = initialEndpoint.port,
            token = initialToken,
        )
    )

    val uiState: StateFlow<InterphoneUiState> =
        _uiState.asStateFlow()

    init {
        if (hasUsableConnection(_uiState.value)) {
            refreshButlers()
            refreshManifest()
        }
    }

    fun onProtocolChanged(protocol: String) {
        _uiState.update {
            it.copy(
                protocol = protocol,
                nodeManifest = null,
                compatibilityError = null,
                compatibilityWarnings = emptyList(),
                incompatibleButlers = emptyMap(),
                error = null,
                configSaved = false,
            )
        }
    }

    fun onHostChanged(host: String) {
        _uiState.update {
            it.copy(
                host = host,
                nodeManifest = null,
                compatibilityError = null,
                compatibilityWarnings = emptyList(),
                incompatibleButlers = emptyMap(),
                error = null,
                configSaved = false,
            )
        }
    }

    fun onPortChanged(port: String) {
        _uiState.update {
            it.copy(
                port = port,
                nodeManifest = null,
                compatibilityError = null,
                compatibilityWarnings = emptyList(),
                incompatibleButlers = emptyMap(),
                error = null,
                configSaved = false,
            )
        }
    }

    fun onTokenChanged(token: String) {
        _uiState.update {
            it.copy(
                token = token,
                nodeManifest = null,
                compatibilityError = null,
                compatibilityWarnings = emptyList(),
                incompatibleButlers = emptyMap(),
                error = null,
                configSaved = false,
            )
        }
    }

    fun onTargetButlerChanged(targetButlerName: String) {
        _uiState.update {
            it.copy(
                targetButlerName = targetButlerName,
                error = null,
                configSaved = false,
            )
        }
    }

    fun saveConfig() {
        val state = _uiState.value
        val endpoint = try {
            BifrostEndpointParts(
                protocol = state.protocol,
                host = state.host,
                port = state.port,
            ).toBaseUrl()
        } catch (exc: IllegalArgumentException) {
            _uiState.update {
                it.copy(
                    configSaved = false,
                    error = exc.message ?: "Invalid Bifröst endpoint.",
                )
            }
            return
        }
        if (state.token.trim().isEmpty()) {
            _uiState.update {
                it.copy(
                    configSaved = false,
                    error = "Bifröst token is required.",
                )
            }
            return
        }

        persistSettings(state)
        _uiState.update {
            it.copy(
                configSaved = true,
                error = null,
            )
        }
        refreshButlers()
        refreshManifest()
    }

    fun refreshManifest() {
        val state = _uiState.value
        val endpoint = try {
            BifrostEndpointParts(
                protocol = state.protocol,
                host = state.host,
                port = state.port,
            ).toBaseUrl()
        } catch (exc: IllegalArgumentException) {
            _uiState.update {
                it.copy(
                    manifestLoading = false,
                    manifestError = exc.message ?: "Invalid Bifröst endpoint.",
                )
            }
            return
        }

        val token = state.token.trim()
        if (token.isEmpty()) {
            _uiState.update {
                it.copy(
                    manifestLoading = false,
                    manifestError = "Bifröst token is required.",
                )
            }
            return
        }

        _uiState.update {
            it.copy(
                manifestLoading = true,
                manifestError = null,
            )
        }

        viewModelScope.launch {
            try {
                val manifest = clientFactory(endpoint, token)
                    .getNodeManifest()
                    ?: throw IllegalStateException("Bifröst returned no node manifest.")
                val compatibility = IgnitionCompatibility.evaluate(manifest)
                _uiState.update {
                    it.copy(
                        nodeManifest = manifest,
                        manifestLoading = false,
                        manifestError = null,
                        compatibilityError = compatibility.networkError,
                        compatibilityWarnings = compatibility.warnings,
                        incompatibleButlers = compatibility.incompatibleButlers,
                    )
                }
            } catch (exc: Exception) {
                _uiState.update {
                    it.copy(
                        nodeManifest = null,
                        manifestLoading = false,
                        manifestError = (
                            exc.message
                                ?.takeIf { message -> message.isNotBlank() }
                                ?: "Could not load node manifest."
                        ),
                        compatibilityError = null,
                        compatibilityWarnings = emptyList(),
                        incompatibleButlers = emptyMap(),
                    )
                }
            }
        }
    }

    fun refreshButlers() {
        val state = _uiState.value
        val endpoint = try {
            BifrostEndpointParts(
                protocol = state.protocol,
                host = state.host,
                port = state.port,
            ).toBaseUrl()
        } catch (exc: IllegalArgumentException) {
            _uiState.update {
                it.copy(
                    directoryLoading = false,
                    directoryError = exc.message ?: "Invalid Bifröst endpoint.",
                )
            }
            return
        }

        val token = state.token.trim()
        if (token.isEmpty()) {
            _uiState.update {
                it.copy(
                    directoryLoading = false,
                    directoryError = "Bifröst token is required.",
                )
            }
            return
        }

        _uiState.update {
            it.copy(
                directoryLoading = true,
                directoryError = null,
            )
        }

        viewModelScope.launch {
            try {
                val discovered = clientFactory(endpoint, token)
                    .listButlers()
                    .filter { entry -> entry.available }

                val previousTarget = _uiState.value.targetButlerName.trim()
                _uiState.update { current ->
                    current.copy(
                        targetButlerName = resolveButlerTarget(
                            currentTarget = current.targetButlerName,
                            discovered = discovered,
                        ),
                        availableButlers = discovered,
                        directoryLoading = false,
                        directoryError = null,
                    )
                }

                val resolvedState = _uiState.value
                if (resolvedState.targetButlerName.trim() != previousTarget) {
                    persistSettings(resolvedState)
                }
            } catch (exc: Exception) {
                _uiState.update {
                    it.copy(
                        directoryLoading = false,
                        directoryError = (
                            exc.message
                                ?.takeIf { message -> message.isNotBlank() }
                                ?: "Could not load Butler directory."
                        ),
                    )
                }
            }
        }
    }

    fun onMessageChanged(message: String) {
        _uiState.update {
            it.copy(
                message = message,
                error = null,
                configSaved = false,
            )
        }
    }

    fun send() {
        submit(null)
    }

    fun sendVoice(transcript: String): String? = submit(transcript)

    private fun submit(transcript: String?): String? {
        val state = _uiState.value
        if (state.phase == RequestPhase.Sending) return null
        val token = state.token.trim()
        val message = (transcript ?: state.message).trim()
        val targetButlerName = state.targetButlerName.trim().ifEmpty { null }
        val endpoint = try {
            BifrostEndpointParts(
                protocol = state.protocol,
                host = state.host,
                port = state.port,
            ).toBaseUrl()
        } catch (exc: IllegalArgumentException) {
            _uiState.update {
                it.copy(
                    phase = RequestPhase.Error,
                    error = exc.message ?: "Invalid Bifröst endpoint.",
                    response = null,
                )
            }
            return null
        }

        val targetCompatibilityError = targetButlerName?.let { target ->
            state.incompatibleButlers[target.lowercase()]
        }
        val validationError = when {
            token.isEmpty() -> "Bifröst token is required."
            message.isEmpty() -> "Message cannot be empty."
            state.nodeManifest == null ->
                "Compatibility not verified. Refresh the runtime manifest."
            state.compatibilityError != null -> state.compatibilityError
            targetCompatibilityError != null -> targetCompatibilityError
            else -> null
        }

        if (validationError != null) {
            _uiState.update {
                it.copy(
                    phase = RequestPhase.Error,
                    error = validationError,
                    response = null,
                )
            }
            return null
        }

        persistSettings(state)

        val requestId = requestIdFactory()

        _uiState.update {
            it.copy(
                phase = RequestPhase.Sending,
                submitted = message,
                message = if (transcript == null) "" else it.message,
                requestId = requestId,
                response = null,
                sourceButlerName = null,
                error = null,
                configSaved = false,
            )
        }

        viewModelScope.launch {
            try {
                val client = clientFactory(endpoint, token)
                val response = client.send(
                    InterphoneRequest(
                        requestId = requestId,
                        message = message,
                        targetButlerName = targetButlerName,
                    )
                )

                if (response.requestId != requestId) {
                    _uiState.update {
                        it.copy(
                            phase = RequestPhase.Error,
                            error = "Correlation mismatch.",
                        )
                    }
                    return@launch
                }

                _uiState.update {
                    it.copy(
                        phase = RequestPhase.Success,
                        response = response.response,
                        sourceButlerName = response.sourceButlerName,
                        error = null,
                    )
                }
            } catch (exc: Exception) {
                _uiState.update {
                    it.copy(
                        phase = RequestPhase.Error,
                        error = (
                            exc.message
                                ?.takeIf { message -> message.isNotBlank() }
                                ?: "Request failed."
                        ),
                        response = null,
                    )
                }
            }
        }
        return requestId
    }

    private fun persistSettings(state: InterphoneUiState) {
        settingsStore.save(
            BifrostConnectionSettings(
                protocol = state.protocol.trim().ifEmpty { "http" },
                host = state.host.trim(),
                port = state.port.trim(),
                token = state.token.trim(),
                defaultButlerName = state.targetButlerName.trim(),
            )
        )
    }
}

internal fun resolveButlerTarget(
    currentTarget: String,
    discovered: List<ButlerDirectoryEntry>,
): String {
    val normalizedTarget = currentTarget.trim()

    if (normalizedTarget.isNotEmpty()) {
        discovered.firstOrNull { entry ->
            entry.canonicalName.equals(
                normalizedTarget,
                ignoreCase = true,
            ) || entry.aliases.any { alias ->
                alias.equals(
                    normalizedTarget,
                    ignoreCase = true,
                )
            }
        }?.let { match ->
            return match.canonicalName
        }

        discovered.singleOrNull()?.let { onlyButler ->
            return onlyButler.canonicalName
        }

        return normalizedTarget
    }

    return discovered.singleOrNull()
        ?.canonicalName
        .orEmpty()
}

private fun hasUsableConnection(
    state: InterphoneUiState,
): Boolean = (
    state.protocol.isNotBlank()
        && state.host.isNotBlank()
        && state.port.isNotBlank()
        && state.token.isNotBlank()
)

class InterphoneViewModelFactory(
    private val clientFactory: (String, String) -> InterphoneClient,
    private val settingsStore: ConnectionSettingsStore,
    private val initialEndpoint: BifrostEndpointParts,
    private val initialToken: String,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(
        modelClass: Class<T>,
    ): T {
        require(
            modelClass.isAssignableFrom(
                InterphoneViewModel::class.java
            )
        )
        return InterphoneViewModel(
            clientFactory = clientFactory,
            settingsStore = settingsStore,
            initialEndpoint = initialEndpoint,
            initialToken = initialToken,
        ) as T
    }
}
