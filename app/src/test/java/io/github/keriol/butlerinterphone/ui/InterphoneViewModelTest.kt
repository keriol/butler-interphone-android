package io.github.keriol.butlerinterphone.ui

import io.github.keriol.butlerinterphone.client.BifrostEndpointParts
import io.github.keriol.butlerinterphone.client.ButlerDirectoryEntry
import io.github.keriol.butlerinterphone.client.InterphoneClient
import io.github.keriol.butlerinterphone.client.InterphoneRequest
import io.github.keriol.butlerinterphone.client.InterphoneResponse
import io.github.keriol.butlerinterphone.settings.BifrostConnectionSettings
import io.github.keriol.butlerinterphone.settings.ConnectionSettingsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InterphoneViewModelTest {

    @Test
    fun voiceOnlyConsumesItsOwnCompletedTurn() {
        val state = InterphoneUiState(requestId = "voice", phase = RequestPhase.Success)
        assertTrue(matchesVoiceTurn("voice", state))
        assertTrue(matchesVoiceTurn("voice", state.copy(phase = RequestPhase.Error)))
        assertTrue(!matchesVoiceTurn("voice", state.copy(phase = RequestPhase.Sending)))
        assertTrue(!matchesVoiceTurn("other", state))
        assertTrue(!matchesVoiceTurn(null, state))
        assertTrue(!matchesVoiceTurn(null, InterphoneUiState()))
    }

    @Test
    fun sendUsesRuntimeSettingsPersistsThemAndPreservesTargetlessCorrelation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        try {
            val pending = CompletableDeferred<InterphoneResponse>()
            var capturedEndpoint: String? = null
            var capturedToken: String? = null
            var capturedRequest: InterphoneRequest? = null
            val store = FakeSettingsStore()

            val clientFactory = { endpoint: String, token: String ->
                capturedEndpoint = endpoint
                capturedToken = token

                object : InterphoneClient {
                    override suspend fun send(
                        request: InterphoneRequest,
                    ): InterphoneResponse {
                        capturedRequest = request
                        return pending.await()
                    }

                    override suspend fun getNodeManifest() = compatibleManifest()
                }
            }

            val viewModel = InterphoneViewModel(
                clientFactory = clientFactory,
                settingsStore = store,
                initialEndpoint = BifrostEndpointParts(
                    protocol = "http",
                    host = "example.test",
                    port = "5055",
                ),
                initialToken = "secret",
                requestIdFactory = { "req-1" },
            )

            advanceUntilIdle()
            viewModel.onMessageChanged("hello")
            viewModel.send()
            runCurrent()

            assertEquals(RequestPhase.Sending, viewModel.uiState.value.phase)
            assertEquals("hello", viewModel.uiState.value.submitted)
            assertEquals("", viewModel.uiState.value.message)
            viewModel.onMessageChanged("next")
            viewModel.send()
            assertNull(viewModel.sendVoice("duplicate"))
            assertEquals("hello", viewModel.uiState.value.submitted)
            assertEquals("req-1", viewModel.uiState.value.requestId)
            assertEquals("http://example.test:5055", capturedEndpoint)
            assertEquals("secret", capturedToken)
            assertNull(capturedRequest?.targetButlerName)
            assertEquals(
                BifrostConnectionSettings(
                    protocol = "http",
                    host = "example.test",
                    port = "5055",
                    token = "secret",
                ),
                store.saved,
            )

            pending.complete(
                InterphoneResponse(
                    requestId = "req-1",
                    response = "Ready.",
                )
            )

            advanceUntilIdle()

            assertEquals(RequestPhase.Success, viewModel.uiState.value.phase)
            assertEquals("next", viewModel.uiState.value.message)
            assertEquals("Ready.", viewModel.uiState.value.response)
            assertNull(viewModel.uiState.value.error)
        } finally {
            Dispatchers.resetMain()
        }
    }


    @Test
    fun explicitButlerTargetIsForwarded() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        try {
            var capturedRequest: InterphoneRequest? = null
            val store = FakeSettingsStore()

            val viewModel = InterphoneViewModel(
                clientFactory = { _, _ ->
                    object : InterphoneClient {
                        override suspend fun send(
                            request: InterphoneRequest,
                        ): InterphoneResponse {
                            capturedRequest = request
                            return InterphoneResponse(
                                requestId = request.requestId,
                                response = "Ready.",
                                sourceButlerName = "Concrete-Butler",
                            )
                        }

                        override suspend fun getNodeManifest() = compatibleManifest()
                    }
                },
                settingsStore = store,
                initialEndpoint = BifrostEndpointParts(
                    host = "example.test",
                    port = "5055",
                ),
                initialToken = "secret",
                requestIdFactory = { "req-target" },
            )

            advanceUntilIdle()
            viewModel.onTargetButlerChanged("  Concrete-Butler  ")
            viewModel.onMessageChanged("draft")
            assertEquals("req-target", viewModel.sendVoice("  spoken  "))
            advanceUntilIdle()
            assertEquals("draft", viewModel.uiState.value.message)
            assertEquals("spoken", capturedRequest?.message)
            assertEquals("spoken", viewModel.uiState.value.submitted)

            assertEquals(
                "Concrete-Butler",
                capturedRequest?.targetButlerName,
            )
            assertEquals(
                RequestPhase.Success,
                viewModel.uiState.value.phase,
            )
            assertEquals(
                "Concrete-Butler",
                viewModel.uiState.value.sourceButlerName,
            )
            assertEquals(
                "Concrete-Butler",
                store.saved?.defaultButlerName,
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun persistedSettingsOverrideBuildDefaults() {
        val store = FakeSettingsStore(
            loaded = BifrostConnectionSettings(
                protocol = "https",
                host = "saved.test",
                port = "8443",
                token = "saved-token",
            )
        )

        val viewModel = InterphoneViewModel(
            clientFactory = { _, _ -> error("unused") },
            settingsStore = store,
            initialEndpoint = BifrostEndpointParts(
                protocol = "http",
                host = "default.test",
                port = "5055",
            ),
            initialToken = "default-token",
        )

        assertEquals("https", viewModel.uiState.value.protocol)
        assertEquals("saved.test", viewModel.uiState.value.host)
        assertEquals("8443", viewModel.uiState.value.port)
        assertEquals("saved-token", viewModel.uiState.value.token)
    }

    @Test
    fun missingHostIsRejectedWithoutSaving() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        try {
            val store = FakeSettingsStore()
            val viewModel = InterphoneViewModel(
                clientFactory = { _, _ -> error("client must not be created") },
                settingsStore = store,
                initialToken = "secret",
            )

            viewModel.onPortChanged("5055")
            viewModel.onMessageChanged("hello")
            viewModel.send()

            assertEquals("Bifröst host is required.", viewModel.uiState.value.error)
            assertNull(store.saved)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun invalidPortIsRejected() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        try {
            val viewModel = InterphoneViewModel(
                clientFactory = { _, _ -> error("client must not be created") },
                settingsStore = FakeSettingsStore(),
                initialEndpoint = BifrostEndpointParts(
                    host = "example.test",
                    port = "70000",
                ),
                initialToken = "secret",
            )

            viewModel.onMessageChanged("hello")
            viewModel.send()

            assertEquals(
                "Bifröst port must be between 1 and 65535.",
                viewModel.uiState.value.error,
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun missingTokenIsRejected() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        try {
            val viewModel = InterphoneViewModel(
                clientFactory = { _, _ -> error("client must not be created") },
                settingsStore = FakeSettingsStore(),
                initialEndpoint = BifrostEndpointParts(
                    host = "example.test",
                    port = "5055",
                ),
            )

            viewModel.onMessageChanged("hello")
            viewModel.send()

            assertEquals(
                "Bifröst token is required.",
                viewModel.uiState.value.error,
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun blankMessageIsRejectedWithoutCreatingClient() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        try {
            var created = false
            val viewModel = InterphoneViewModel(
                clientFactory = { _, _ ->
                    created = true
                    error("client must not be created")
                },
                settingsStore = FakeSettingsStore(),
                initialEndpoint = BifrostEndpointParts(
                    host = "example.test",
                    port = "5055",
                ),
                initialToken = "secret",
            )

            viewModel.onMessageChanged("   ")
            viewModel.send()

            assertEquals(false, created)
            assertEquals(RequestPhase.Error, viewModel.uiState.value.phase)
            assertEquals(
                "Message cannot be empty.",
                viewModel.uiState.value.error,
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun correlationMismatchBecomesVisibleError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        try {
            val viewModel = InterphoneViewModel(
                clientFactory = { _, _ ->
                    object : InterphoneClient {
                        override suspend fun send(
                            request: InterphoneRequest,
                        ) = InterphoneResponse(
                            requestId = "wrong-id",
                            response = "wrong response",
                        )

                        override suspend fun getNodeManifest() = compatibleManifest()
                    }
                },
                settingsStore = FakeSettingsStore(),
                initialEndpoint = BifrostEndpointParts(
                    host = "example.test",
                    port = "5055",
                ),
                initialToken = "secret",
                requestIdFactory = { "req-2" },
            )

            advanceUntilIdle()
            viewModel.onMessageChanged("hello")
            viewModel.send()
            advanceUntilIdle()

            assertEquals(RequestPhase.Error, viewModel.uiState.value.phase)
            assertEquals(
                "Correlation mismatch.",
                viewModel.uiState.value.error,
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun manifestLoadsFromConfiguredBifrostWithoutChangingDefaultButler() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        try {
            val viewModel = InterphoneViewModel(
                clientFactory = { _, _ ->
                    object : InterphoneClient {
                        override suspend fun send(
                            request: InterphoneRequest,
                        ): InterphoneResponse = error("unused")

                        override suspend fun listButlers() = emptyList<ButlerDirectoryEntry>()

                        override suspend fun getNodeManifest() =
                            io.github.keriol.butlerinterphone.client.NodeManifest(
                                protocolVersion = 1,
                                bifrostVersion = "0.1.0",
                                core = io.github.keriol.butlerinterphone.client.ManifestCore(
                                    version = "0.3.0",
                                    plugins = listOf(
                                        io.github.keriol.butlerinterphone.client.ManifestPlugin(
                                            name = "Midgard",
                                            version = "0.1.0",
                                        ),
                                        io.github.keriol.butlerinterphone.client.ManifestPlugin(
                                            name = "Home Assistant Plugin",
                                            version = "0.3.0",
                                        ),
                                    ),
                                ),
                                butlers = listOf(
                                    io.github.keriol.butlerinterphone.client.ManifestButler(
                                        canonicalName = "Alfred",
                                        aliases = listOf("Alf"),
                                        version = "0.5.0",
                                        available = true,
                                    )
                                ),
                            )
                    }
                },
                settingsStore = FakeSettingsStore(),
                initialEndpoint = BifrostEndpointParts(
                    host = "example.test",
                    port = "5055",
                ),
                initialToken = "secret",
            )

            advanceUntilIdle()

            assertEquals(
                "0.3.0",
                viewModel.uiState.value.nodeManifest?.core?.version,
            )
            assertEquals(
                "Alfred",
                viewModel.uiState.value.nodeManifest
                    ?.butlers
                    ?.single()
                    ?.canonicalName,
            )
            assertEquals("", viewModel.uiState.value.targetButlerName)
            assertNull(viewModel.uiState.value.manifestError)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun preIgnitionNetworkBlocksSend() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        try {
            var sendCalled = false
            val viewModel = InterphoneViewModel(
                clientFactory = { _, _ ->
                    object : InterphoneClient {
                        override suspend fun send(
                            request: InterphoneRequest,
                        ): InterphoneResponse {
                            sendCalled = true
                            error("send must be blocked")
                        }

                        override suspend fun getNodeManifest() =
                            compatibleManifest(bifrost = "0.0.9")
                    }
                },
                settingsStore = FakeSettingsStore(),
                initialEndpoint = BifrostEndpointParts(
                    host = "example.test",
                    port = "5055",
                ),
                initialToken = "secret",
            )

            advanceUntilIdle()
            viewModel.onMessageChanged("hello")
            viewModel.send()

            assertEquals(false, sendCalled)
            assertEquals(RequestPhase.Error, viewModel.uiState.value.phase)
            assertTrue(
                viewModel.uiState.value.error!!
                    .contains("Bifröst 0.0.9 is incompatible")
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun preIgnitionAlfredBlocksOnlySelectedAlfred() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        try {
            var sendCalled = false
            val viewModel = InterphoneViewModel(
                clientFactory = { _, _ ->
                    object : InterphoneClient {
                        override suspend fun send(
                            request: InterphoneRequest,
                        ): InterphoneResponse {
                            sendCalled = true
                            error("send must be blocked")
                        }

                        override suspend fun getNodeManifest() =
                            compatibleManifest(alfred = "0.4.9")
                    }
                },
                settingsStore = FakeSettingsStore(),
                initialEndpoint = BifrostEndpointParts(
                    host = "example.test",
                    port = "5055",
                ),
                initialToken = "secret",
            )

            advanceUntilIdle()
            viewModel.onTargetButlerChanged("Alfred")
            viewModel.onMessageChanged("hello")
            viewModel.send()

            assertEquals(false, sendCalled)
            assertEquals(RequestPhase.Error, viewModel.uiState.value.phase)
            assertTrue(
                viewModel.uiState.value.error!!
                    .contains("Alfred 0.4.9 is incompatible")
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun compatibleManifest(
        bifrost: String = "0.1.0",
        alfred: String = "0.5.0",
    ) = io.github.keriol.butlerinterphone.client.NodeManifest(
        protocolVersion = 1,
        bifrostVersion = bifrost,
        core = io.github.keriol.butlerinterphone.client.ManifestCore(
            version = "0.3.0",
            plugins = listOf(
                io.github.keriol.butlerinterphone.client.ManifestPlugin(
                    name = "Midgard",
                    version = "0.1.0",
                ),
                io.github.keriol.butlerinterphone.client.ManifestPlugin(
                    name = "Home Assistant Plugin",
                    version = "0.3.0",
                ),
            ),
        ),
        butlers = listOf(
            io.github.keriol.butlerinterphone.client.ManifestButler(
                canonicalName = "Alfred",
                aliases = listOf("Alf"),
                version = alfred,
                available = true,
            )
        ),
    )

    private class FakeSettingsStore(
        private val loaded: BifrostConnectionSettings? = null,
    ) : ConnectionSettingsStore {
        var saved: BifrostConnectionSettings? = null

        override fun load(): BifrostConnectionSettings? = loaded

        override fun save(settings: BifrostConnectionSettings) {
            saved = settings
        }
    }

    @Test
    fun directorySelectsAndPersistsSoleAvailableButler() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        try {
            val store = FakeSettingsStore()
            val viewModel = InterphoneViewModel(
                clientFactory = { _, _ ->
                    object : InterphoneClient {
                        override suspend fun send(
                            request: InterphoneRequest,
                        ): InterphoneResponse = error("unused")

                        override suspend fun listButlers() = listOf(
                            ButlerDirectoryEntry(
                                canonicalName = "Butler-A",
                                aliases = listOf("A"),
                                available = true,
                            ),
                            ButlerDirectoryEntry(
                                canonicalName = "Butler-B",
                                available = false,
                            ),
                        )
                    }
                },
                settingsStore = store,
                initialEndpoint = BifrostEndpointParts(
                    host = "example.test",
                    port = "5055",
                ),
                initialToken = "secret",
            )

            advanceUntilIdle()

            assertEquals(
                listOf("Butler-A"),
                viewModel.uiState.value.availableButlers
                    .map { it.canonicalName },
            )
            assertEquals(
                "Butler-A",
                viewModel.uiState.value.targetButlerName,
            )
            assertEquals(
                "Butler-A",
                store.saved?.defaultButlerName,
            )
            assertNull(viewModel.uiState.value.directoryError)
        } finally {
            Dispatchers.resetMain()
        }
    }
    @Test
    fun directoryDoesNotGuessWhenMultipleButlersAreAvailable() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        try {
            val store = FakeSettingsStore()
            val viewModel = InterphoneViewModel(
                clientFactory = { _, _ ->
                    object : InterphoneClient {
                        override suspend fun send(
                            request: InterphoneRequest,
                        ): InterphoneResponse = error("unused")

                        override suspend fun listButlers() = listOf(
                            ButlerDirectoryEntry(
                                canonicalName = "Alfred",
                                available = true,
                            ),
                            ButlerDirectoryEntry(
                                canonicalName = "Wilfred",
                                available = true,
                            ),
                        )
                    }
                },
                settingsStore = store,
                initialEndpoint = BifrostEndpointParts(
                    host = "example.test",
                    port = "5055",
                ),
                initialToken = "secret",
            )

            advanceUntilIdle()

            assertEquals(
                listOf("Alfred", "Wilfred"),
                viewModel.uiState.value.availableButlers
                    .map { it.canonicalName },
            )
            assertEquals("", viewModel.uiState.value.targetButlerName)
            assertNull(store.saved)
            assertNull(viewModel.uiState.value.directoryError)
        } finally {
            Dispatchers.resetMain()
        }
    }

}
