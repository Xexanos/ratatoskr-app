/*
 * Ratatoskr Android app
 * Copyright (C) 2026  Ratatoskr contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.xexanos.ratatoskr.ui.library

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.xexanos.ratatoskr.data.ConnectionManager
import io.github.xexanos.ratatoskr.data.SessionManager
import io.github.xexanos.ratatoskr.data.SpeakerManager
import io.github.xexanos.ratatoskr.network.FakeConnectionStore
import io.github.xexanos.ratatoskr.network.FakeTokenAccess
import io.github.xexanos.ratatoskr.network.WireFixtures
import io.github.xexanos.ratatoskr.network.domain.PlaybackState
import io.github.xexanos.ratatoskr.network.domain.RatatoskrError
import io.github.xexanos.ratatoskr.network.persist.DataStoreConnectionStore
import io.github.xexanos.ratatoskr.network.testutil.HttpsMockServer
import io.github.xexanos.ratatoskr.ui.UiError
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class LibraryViewModelTest {

    @get:Rule val server = HttpsMockServer()

    @get:Rule val tempFolder = TemporaryFolder()

    // Standard, not Unconfined: the debounce test drives virtual time explicitly to prove
    // rapid keystrokes collapse into a single request instead of one per keystroke.
    private val dispatcher = StandardTestDispatcher()

    private val receivedQueries = Collections.synchronizedList(mutableListOf<String?>())

    // The `limit` query parameter of every in-progress shelf request, in arrival order. Doubles
    // as the shelf request log: its size counts shelf fetches, its values must all be null (the
    // server owns the shelf size; the app never sends a limit).
    private val receivedShelfLimits = Collections.synchronizedList(mutableListOf<String?>())

    // LibraryViewModel now keeps a permanent sessionManager.state.collect{} subscription alive
    // in viewModelScope (ADR 0002) - in production that scope dies with the ViewModel when the
    // framework calls onCleared(), but nothing clears it here, so tearDown cancels it explicitly
    // before resetMain(): otherwise a leaked collector can still be resumed after Main is unset
    // (or reset to a later test's dispatcher) and throw on whichever test runs next, since
    // kotlinx-coroutines-test's Dispatchers.Main is a shared, mutable indirection.
    private val createdViewModels = mutableListOf<LibraryViewModel>()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        dispatchLibrary { request ->
            val q = request.requestUrl?.queryParameter("q")
            receivedQueries += q
            jsonResponse(
                WireFixtures.libraryPageJson(items = listOf(WireFixtures.libraryItemSummaryJson(title = q ?: "all"))),
            )
        }
    }

    @After
    fun tearDown() {
        // cancel() only MARKS each scope's Job; the cancellation itself - and the
        // CancellationException resuming whatever real work (an OkHttp round trip, a DataStore
        // write) a collector is parked on - still has to run, and it resumes on Main (this
        // virtual dispatcher). A bare advanceUntilIdle() drains only what is queued at that
        // instant: a request still in flight completes later, on its own OkHttp thread, and then
        // dispatches its continuation onto a Main that resetMain() has already detached - which
        // throws, uncaught, and a later test's UncaughtExceptionsBeforeTest inherits it (the
        // failure this class has hit on its first test). So drain the virtual queue and let the
        // real threads make progress in lockstep (the same alternation as settleState) until
        // every cancelled scope has actually COMPLETED - only then detach Main.
        val jobs = createdViewModels.map { it.viewModelScope.coroutineContext[Job]!! }
        jobs.forEach { it.cancel() }
        val deadline = System.currentTimeMillis() + 10_000
        while (jobs.any { !it.isCompleted }) {
            dispatcher.scheduler.advanceUntilIdle()
            if (jobs.all { it.isCompleted }) break
            check(System.currentTimeMillis() < deadline) { "viewModelScope did not settle in teardown" }
            Thread.sleep(10)
        }
        Dispatchers.resetMain()
    }

    private fun jsonResponse(body: String): MockResponse =
        MockResponse().setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private fun defaultShelfResponse(): MockResponse =
        jsonResponse(
            WireFixtures.inProgressShelfJson(
                items = listOf(WireFixtures.libraryItemSummaryJson(id = "s1", title = "shelf book")),
            ),
        )

    /**
     * Routes the two library endpoints in one place: shelf requests are logged (their `limit`
     * param) and answered by [shelf], everything else goes to [items] - so the per-test items
     * dispatches and their request logs stay untouched by the shelf request the initial load
     * now also fires.
     */
    private fun dispatchLibrary(
        shelf: () -> MockResponse = ::defaultShelfResponse,
        items: (okhttp3.mockwebserver.RecordedRequest) -> MockResponse,
    ) {
        server.dispatch { request ->
            if (request.requestUrl?.encodedPath?.endsWith("/library/in-progress") == true) {
                receivedShelfLimits += request.requestUrl?.queryParameter("limit")
                shelf()
            } else {
                items(request)
            }
        }
    }

    /**
     * Like [dispatchLibrary], plus the session (`sessions/current*`) and speakers endpoints the
     * mini player and the shelf-staleness edge (issue #52/#101) exercise. [session] handles GET
     * (poll), and POST/DELETE sub-paths (pause/resume/seek/stop) by inspecting the request itself
     * (same style as [io.github.xexanos.ratatoskr.ui.nowplaying.NowPlayingViewModelTest]).
     */
    private fun dispatchLibrarySessionAndSpeakers(
        shelf: () -> MockResponse = ::defaultShelfResponse,
        items: (okhttp3.mockwebserver.RecordedRequest) -> MockResponse = {
            jsonResponse(WireFixtures.libraryPageJson(items = listOf(WireFixtures.libraryItemSummaryJson(title = "all"))))
        },
        session: (okhttp3.mockwebserver.RecordedRequest) -> MockResponse,
        speakers: () -> MockResponse = {
            jsonResponse(WireFixtures.speakerListJson(WireFixtures.speakerJson(id = "s1", name = "Living Room")))
        },
    ) {
        server.dispatch { request ->
            val path = request.requestUrl?.encodedPath.orEmpty()
            when {
                path.endsWith("/library/in-progress") -> {
                    receivedShelfLimits += request.requestUrl?.queryParameter("limit")
                    shelf()
                }
                path.contains("/sessions/current") -> session(request)
                path.endsWith("/speakers") -> speakers()
                else -> items(request)
            }
        }
    }

    private fun trustedConnectionManager(): ConnectionManager {
        val file = tempFolder.root.resolve("connection_${System.nanoTime()}.preferences_pb")
        // A real dispatcher, not the shared virtual `dispatcher`: this store is seeded via
        // runBlocking below, before the virtual scheduler is ever pumped - sharing the virtual
        // scheduler here would deadlock (nothing would ever advance it to service the write).
        val dataStore: DataStore<Preferences> =
            PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO)) { file }
        val store = DataStoreConnectionStore(dataStore)
        runBlocking { store.saveTrustedServer(server.baseUrl, server.fingerprint) }
        return ConnectionManager(store, FakeTokenAccess())
    }

    /** Builds a [LibraryViewModel] with its own [SessionManager]/[SpeakerManager] over the given
     * (or a freshly trusted) [ConnectionManager] - most tests don't care about session/speaker
     * wiring at all, so this keeps their call sites unchanged from before those params existed. */
    private fun libraryViewModel(
        connectionManager: ConnectionManager = trustedConnectionManager(),
        sessionManager: SessionManager = SessionManager(connectionManager),
        speakerManager: SpeakerManager = SpeakerManager(connectionManager),
    ): LibraryViewModel =
        LibraryViewModel(connectionManager, sessionManager, speakerManager).also { createdViewModels += it }

    // The debounce delay is virtual (driven by dispatcher.scheduler), but the actual HTTP round
    // trip once debounce elapses is real (OkHttp's own thread pool) - and its result only gets
    // applied to state once the resumed continuation is next pumped on the virtual scheduler.
    // This alternates draining the virtual queue with a short real wait until `condition` holds.
    private fun settleState(timeoutMillis: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (!condition()) {
            dispatcher.scheduler.advanceUntilIdle()
            if (condition()) return
            check(System.currentTimeMillis() < deadline) { "condition not met within ${timeoutMillis}ms" }
            Thread.sleep(10)
        }
    }

    @Test
    fun `initial load fetches the full library without a query`() = runTest(dispatcher) {
        val viewModel = libraryViewModel()

        settleState { viewModel.uiState.value.items.isNotEmpty() }

        assertEquals(listOf(null), receivedQueries)
        assertEquals(1, viewModel.uiState.value.items.size)
    }

    @Test
    fun `rapid keystrokes are debounced into a single request for the final query`() = runTest(dispatcher) {
        val viewModel = libraryViewModel()
        settleState { viewModel.uiState.value.items.isNotEmpty() } // settle the initial (null) load

        viewModel.search("cat")
        dispatcher.scheduler.advanceTimeBy(100)
        viewModel.search("dog")
        dispatcher.scheduler.advanceTimeBy(100)
        viewModel.search("fox")
        dispatcher.scheduler.advanceTimeBy(299)

        // Still within 300ms of the last keystroke: no new request fired yet.
        assertEquals(listOf(null), receivedQueries)

        dispatcher.scheduler.advanceTimeBy(2)
        settleState { receivedQueries.size == 2 }

        assertEquals(listOf(null, "fox"), receivedQueries)
        settleState { viewModel.uiState.value.items.singleOrNull()?.title == "fox" }
    }

    @Test
    fun `clearing the search box reissues the full library load`() = runTest(dispatcher) {
        val viewModel = libraryViewModel()
        settleState { viewModel.uiState.value.items.isNotEmpty() }

        viewModel.search("cat")
        settleState { receivedQueries.size == 2 }
        viewModel.search("")
        settleState { receivedQueries.size == 3 }

        // A blank query debounces at 0ms, same as the initial load - it is not throttled like a
        // real keystroke because there is nothing left to type past.
        assertEquals(listOf(null, "cat", null), receivedQueries)
    }

    @Test
    fun `loadMore follows the cursor and appends the next page`() = runTest(dispatcher) {
        val receivedCursors = Collections.synchronizedList(mutableListOf<String?>())
        dispatchLibrary { request ->
            val cursor = request.requestUrl?.queryParameter("cursor")
            receivedCursors += cursor
            val body = if (cursor == null) {
                WireFixtures.libraryPageJson(
                    items = listOf(WireFixtures.libraryItemSummaryJson(id = "i1", title = "page one")),
                    nextCursor = "c2",
                )
            } else {
                WireFixtures.libraryPageJson(
                    items = listOf(WireFixtures.libraryItemSummaryJson(id = "i2", title = "page two")),
                )
            }
            jsonResponse(body)
        }
        val viewModel = libraryViewModel()
        settleState { viewModel.uiState.value.items.isNotEmpty() }
        assertEquals("c2", viewModel.uiState.value.nextCursor)

        viewModel.loadMore()
        settleState { viewModel.uiState.value.items.size == 2 }

        assertEquals(listOf(null, "c2"), receivedCursors)
        assertEquals(listOf("page one", "page two"), viewModel.uiState.value.items.map { it.title })
        assertEquals(null, viewModel.uiState.value.nextCursor)

        // The last page is in: further loadMore calls must not hit the server again.
        viewModel.loadMore()
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(2, receivedCursors.size)
    }

    @Test
    fun `a failing next page keeps the list and flags a retryable error`() = runTest(dispatcher) {
        var failNextPage = true
        dispatchLibrary { request ->
            val cursor = request.requestUrl?.queryParameter("cursor")
            if (cursor != null && failNextPage) {
                MockResponse().setResponseCode(502)
                    .setBody("""{"code":"abs_unreachable","message":"Audiobookshelf down"}""")
            } else {
                jsonResponse(
                    WireFixtures.libraryPageJson(
                        items = listOf(
                            WireFixtures.libraryItemSummaryJson(id = "i-$cursor", title = "page after $cursor"),
                        ),
                        nextCursor = if (cursor == null) "c2" else null,
                    ),
                )
            }
        }
        val viewModel = libraryViewModel()
        settleState { viewModel.uiState.value.items.isNotEmpty() }

        viewModel.loadMore()
        settleState { viewModel.uiState.value.loadMoreError }

        // The loaded page survives, the full-screen error stays clear, and the cursor is kept
        // so the page can be retried.
        assertEquals(1, viewModel.uiState.value.items.size)
        assertEquals(null, viewModel.uiState.value.error)
        assertEquals("c2", viewModel.uiState.value.nextCursor)

        failNextPage = false
        viewModel.loadMore()
        settleState { viewModel.uiState.value.items.size == 2 }

        assertTrue(!viewModel.uiState.value.loadMoreError)
        assertEquals(null, viewModel.uiState.value.nextCursor)
    }

    @Test
    fun `a new query restarts pagination from the first page`() = runTest(dispatcher) {
        dispatchLibrary { request ->
            val cursor = request.requestUrl?.queryParameter("cursor")
            val q = request.requestUrl?.queryParameter("q")
            jsonResponse(
                WireFixtures.libraryPageJson(
                    items = listOf(
                        WireFixtures.libraryItemSummaryJson(id = "$q-$cursor", title = q ?: "all"),
                    ),
                    // Every page claims a successor, so the cursor is non-null when the
                    // query changes - the fresh load must not carry it over.
                    nextCursor = "next-after-$cursor",
                ),
            )
        }
        val viewModel = libraryViewModel()
        settleState { viewModel.uiState.value.items.isNotEmpty() }
        viewModel.loadMore()
        settleState { viewModel.uiState.value.items.size == 2 }

        viewModel.search("cat")
        settleState { viewModel.uiState.value.items.singleOrNull()?.title == "cat" }

        // The cat load starts over: one page, requested without a cursor (id "cat-null").
        assertEquals("cat-null", viewModel.uiState.value.items.single().id)
    }

    @Test
    fun `a query change cancels an in-flight page load so its stale page never appends`() = runTest(dispatcher) {
        // The next-page response is held until the test releases it, so the query changes while
        // loadNextPage is genuinely suspended on the server - the actual race the collectLatest
        // structure protects against (unlike the test above, which changes query only after the
        // page has fully landed).
        val pageBlocked = CountDownLatch(1)
        dispatchLibrary { request ->
            val cursor = request.requestUrl?.queryParameter("cursor")
            val q = request.requestUrl?.queryParameter("q")
            receivedQueries += q
            when {
                cursor != null -> {
                    pageBlocked.await()
                    jsonResponse(
                        WireFixtures.libraryPageJson(
                            items = listOf(WireFixtures.libraryItemSummaryJson(id = "stale", title = "stale page")),
                        ),
                    )
                }
                else -> jsonResponse(
                    WireFixtures.libraryPageJson(
                        items = listOf(WireFixtures.libraryItemSummaryJson(id = "${q}-first", title = q ?: "all")),
                        nextCursor = if (q == null) "c2" else null,
                    ),
                )
            }
        }
        val viewModel = libraryViewModel()
        settleState { viewModel.uiState.value.nextCursor == "c2" }

        // Kick off the next page and wait until it is actually in flight (request received,
        // now parked on the latch), then change the query while it hangs.
        viewModel.loadMore()
        settleState { viewModel.uiState.value.loadingMore }
        viewModel.search("cat")
        dispatcher.scheduler.advanceTimeBy(301) // clear the 300ms search debounce
        settleState { viewModel.uiState.value.items.singleOrNull()?.title == "cat" }

        // Release the held page and give it a chance to (wrongly) append.
        pageBlocked.countDown()
        repeat(5) { dispatcher.scheduler.advanceUntilIdle(); Thread.sleep(20) }

        // collectLatest cancelled the null-query page load, so its "stale" item never landed.
        assertEquals(listOf("cat-first"), viewModel.uiState.value.items.map { it.id })
        assertTrue(viewModel.uiState.value.items.none { it.id == "stale" })
    }

    @Test
    fun `refresh reloads the current query in place`() = runTest(dispatcher) {
        val viewModel = libraryViewModel()
        settleState { viewModel.uiState.value.items.isNotEmpty() } // initial (null) load

        viewModel.search("cat")
        settleState { viewModel.uiState.value.items.singleOrNull()?.title == "cat" }
        val before = receivedQueries.size

        viewModel.refresh()
        settleState { receivedQueries.size == before + 1 }

        // Reloaded the SAME query (cat), not reset to the full library.
        assertEquals("cat", receivedQueries.last())
        assertEquals("cat", viewModel.uiState.value.items.single().title)
    }

    @Test
    fun `retry after a failed load re-issues the load and clears the error`() = runTest(dispatcher) {
        val failFirst = AtomicBoolean(true)
        dispatchLibrary { request ->
            val q = request.requestUrl?.queryParameter("q")
            receivedQueries += q
            if (failFirst.getAndSet(false)) {
                MockResponse().setResponseCode(502)
                    .setBody("""{"code":"abs_unreachable","message":"Audiobookshelf down"}""")
            } else {
                jsonResponse(WireFixtures.libraryPageJson(items = listOf(WireFixtures.libraryItemSummaryJson(title = q ?: "all"))))
            }
        }
        val viewModel = libraryViewModel()
        settleState { viewModel.uiState.value.error != null }
        assertTrue(viewModel.uiState.value.items.isEmpty())

        viewModel.refresh()
        settleState { viewModel.uiState.value.items.isNotEmpty() }

        assertEquals(null, viewModel.uiState.value.error)
    }

    @Test
    fun `a failed refresh keeps the list and surfaces a one-shot refreshError`() = runTest(dispatcher) {
        val failNow = AtomicBoolean(false)
        dispatchLibrary { request ->
            val q = request.requestUrl?.queryParameter("q")
            receivedQueries += q
            if (failNow.get()) {
                MockResponse().setResponseCode(502)
                    .setBody("""{"code":"abs_unreachable","message":"Audiobookshelf down"}""")
            } else {
                jsonResponse(WireFixtures.libraryPageJson(items = listOf(WireFixtures.libraryItemSummaryJson(title = q ?: "all"))))
            }
        }
        val viewModel = libraryViewModel()
        settleState { viewModel.uiState.value.items.isNotEmpty() }

        failNow.set(true)
        viewModel.refresh()
        settleState { viewModel.uiState.value.refreshError != null }

        // The list survives; the failure is a one-shot, not the full-screen error state.
        assertEquals(1, viewModel.uiState.value.items.size)
        assertEquals(null, viewModel.uiState.value.error)
        assertTrue(!viewModel.uiState.value.refreshing)

        viewModel.clearRefreshError()
        assertEquals(null, viewModel.uiState.value.refreshError)
    }

    @Test
    fun `a refresh that fails because the server became unconfigured keeps the list`() = runTest(dispatcher) {
        // In-memory store (FakeConnectionStore) so clearing mid-session is synchronous and avoids
        // the real DataStore's Windows file-rename flakiness. Configured -> load -> clear -> refresh.
        val store = FakeConnectionStore(baseUrl = server.baseUrl, fingerprint = server.fingerprint)
        val viewModel = libraryViewModel(ConnectionManager(store, FakeTokenAccess()))
        settleState { viewModel.uiState.value.items.isNotEmpty() }

        store.clear() // the server becomes unconfigured mid-session
        viewModel.refresh()
        settleState { viewModel.uiState.value.refreshError != null }

        // Same contract as a network-failed refresh: keep the list, report via the snackbar,
        // do NOT wipe to the full-screen error.
        assertEquals(1, viewModel.uiState.value.items.size)
        assertEquals(null, viewModel.uiState.value.error)
        assertEquals(UiError.NoServer, viewModel.uiState.value.refreshError)
        assertTrue(!viewModel.uiState.value.refreshing)
    }

    @Test
    fun `no configured server surfaces a specific error`() = runTest(dispatcher) {
        val store = DataStoreConnectionStore(
            PreferenceDataStoreFactory.create(scope = CoroutineScope(dispatcher)) {
                tempFolder.root.resolve("unconfigured_${System.nanoTime()}.preferences_pb")
            },
        )
        val viewModel = libraryViewModel(ConnectionManager(store, FakeTokenAccess()))

        settleState { viewModel.uiState.value.error != null }

        assertEquals(UiError.NoServer, viewModel.uiState.value.error)
        assertTrue(viewModel.uiState.value.items.isEmpty())
    }

    @Test
    fun `first load fetches shelf and page in parallel and lands as one loaded state`() = runTest(dispatcher) {
        // Both responses are held until the test releases them. Both requests arriving while
        // neither response is out proves the fetches run in parallel (a sequential load would
        // block the second request behind the first's held response).
        val responsesBlocked = CountDownLatch(1)
        dispatchLibrary(
            shelf = {
                responsesBlocked.await()
                defaultShelfResponse()
            },
        ) { request ->
            receivedQueries += request.requestUrl?.queryParameter("q")
            responsesBlocked.await()
            jsonResponse(WireFixtures.libraryPageJson(items = listOf(WireFixtures.libraryItemSummaryJson(title = "all"))))
        }
        val viewModel = libraryViewModel()

        settleState { receivedQueries.size == 1 && receivedShelfLimits.size == 1 }

        // Neither response has landed: still the single full-screen loading state, and the
        // shelf request named no limit - the server owns the shelf size.
        assertTrue(viewModel.uiState.value.loading)
        assertTrue(viewModel.uiState.value.items.isEmpty())
        assertEquals(listOf(null), receivedShelfLimits)

        responsesBlocked.countDown()
        settleState { !viewModel.uiState.value.loading }

        // One loaded state carries both sections - no shelf popping in after the list.
        assertEquals(listOf("all"), viewModel.uiState.value.items.map { it.title })
        assertEquals(listOf("shelf book"), viewModel.uiState.value.shelfItems.map { it.title })
        assertEquals(null, viewModel.uiState.value.error)
    }

    @Test
    fun `a successfully empty shelf loads as no shelf items`() = runTest(dispatcher) {
        dispatchLibrary(shelf = { jsonResponse(WireFixtures.inProgressShelfJson(items = emptyList())) }) { request ->
            receivedQueries += request.requestUrl?.queryParameter("q")
            jsonResponse(WireFixtures.libraryPageJson(items = listOf(WireFixtures.libraryItemSummaryJson(title = "all"))))
        }
        val viewModel = libraryViewModel()

        settleState { viewModel.uiState.value.items.isNotEmpty() }

        // "Successfully empty" is a loaded state with nothing on the shelf (the UI renders no
        // section for it), not an error.
        assertTrue(viewModel.uiState.value.shelfItems.isEmpty())
        assertEquals(null, viewModel.uiState.value.error)
    }

    @Test
    fun `searching never refetches the shelf and clearing the search restores it from held state`() = runTest(dispatcher) {
        val viewModel = libraryViewModel()
        settleState { viewModel.uiState.value.shelfItems.isNotEmpty() }

        viewModel.search("cat")
        settleState { viewModel.uiState.value.items.singleOrNull()?.title == "cat" }

        // The search reload asked only for results; the shelf stays held in state (the search
        // field hides it UI-side) so clearing can bring it back instantly.
        assertEquals(1, receivedShelfLimits.size)
        assertEquals(listOf("shelf book"), viewModel.uiState.value.shelfItems.map { it.title })

        viewModel.search("")
        settleState { receivedQueries.size == 3 && !viewModel.uiState.value.loading }

        // Clearing reloaded the browse list but the shelf came from held state - no refetch.
        assertEquals(1, receivedShelfLimits.size)
        assertEquals(listOf("shelf book"), viewModel.uiState.value.shelfItems.map { it.title })
    }

    private fun failedResponse(): MockResponse =
        MockResponse().setResponseCode(502)
            .setBody("""{"code":"abs_unreachable","message":"Audiobookshelf down"}""")

    /** Pumps the schedulers a few times so anything wrongly in flight gets a chance to land. */
    private fun letPendingWorkLand() {
        repeat(5) {
            dispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(20)
        }
    }

    @Test
    fun `shelf failure with a working list flags the retryable error row`() = runTest(dispatcher) {
        dispatchLibrary(shelf = ::failedResponse) { request ->
            receivedQueries += request.requestUrl?.queryParameter("q")
            jsonResponse(WireFixtures.libraryPageJson(items = listOf(WireFixtures.libraryItemSummaryJson(title = "all"))))
        }
        val viewModel = libraryViewModel()

        settleState { viewModel.uiState.value.items.isNotEmpty() }

        // The list is up; the shelf slot flags its own failure instead of silently rendering
        // nothing - a broken shelf must never look like "no books in progress".
        assertTrue(viewModel.uiState.value.shelfError)
        assertTrue(viewModel.uiState.value.shelfItems.isEmpty())
        assertEquals(null, viewModel.uiState.value.error)
    }

    @Test
    fun `retrying from the error row refetches only the shelf`() = runTest(dispatcher) {
        val failShelf = AtomicBoolean(true)
        dispatchLibrary(shelf = { if (failShelf.get()) failedResponse() else defaultShelfResponse() }) { request ->
            receivedQueries += request.requestUrl?.queryParameter("q")
            jsonResponse(WireFixtures.libraryPageJson(items = listOf(WireFixtures.libraryItemSummaryJson(title = "all"))))
        }
        val viewModel = libraryViewModel()
        settleState { viewModel.uiState.value.shelfError }
        val pageRequestsBefore = receivedQueries.size

        failShelf.set(false)
        viewModel.refreshShelf()
        settleState { viewModel.uiState.value.shelfItems.isNotEmpty() }

        // The retry hit the in-progress endpoint once more and left the browse list alone.
        assertTrue(!viewModel.uiState.value.shelfError)
        assertEquals(listOf("shelf book"), viewModel.uiState.value.shelfItems.map { it.title })
        assertEquals(2, receivedShelfLimits.size)
        assertEquals(pageRequestsBefore, receivedQueries.size)
    }

    @Test
    fun `both initial requests failing surface a single full-screen error`() = runTest(dispatcher) {
        dispatchLibrary(shelf = ::failedResponse) { failedResponse() }
        val viewModel = libraryViewModel()

        settleState { viewModel.uiState.value.error != null }

        // One message: the full-screen error owns the screen, so the state must not ALSO
        // claim the shelf slot's inline error row.
        assertTrue(!viewModel.uiState.value.shelfError)
        assertTrue(viewModel.uiState.value.items.isEmpty())
        assertTrue(viewModel.uiState.value.shelfItems.isEmpty())
    }

    @Test
    fun `re-entry while the full-screen error shows does not fetch the shelf`() = runTest(dispatcher) {
        dispatchLibrary(shelf = ::failedResponse) { failedResponse() }
        val viewModel = libraryViewModel()
        settleState { viewModel.uiState.value.error != null }
        viewModel.onScreenEntered() // first composition

        viewModel.onScreenEntered() // re-entry, e.g. back from Settings
        letPendingWorkLand()

        // The full-screen error's retry refetches everything at once; a shelf-only success
        // would be invisible behind it and a shelf-only failure must not raise the error row
        // as a second message.
        assertEquals(1, receivedShelfLimits.size)
        assertTrue(!viewModel.uiState.value.shelfError)
    }

    @Test
    fun `re-entering the screen silently refetches the shelf without touching the list`() = runTest(dispatcher) {
        val shelfFetches = AtomicInteger(0)
        dispatchLibrary(
            shelf = {
                if (shelfFetches.incrementAndGet() == 1) {
                    defaultShelfResponse()
                } else {
                    // The book played in the meantime now leads the shelf.
                    jsonResponse(
                        WireFixtures.inProgressShelfJson(
                            items = listOf(
                                WireFixtures.libraryItemSummaryJson(id = "s2", title = "just played"),
                                WireFixtures.libraryItemSummaryJson(id = "s1", title = "shelf book"),
                            ),
                        ),
                    )
                }
            },
        ) { request ->
            receivedQueries += request.requestUrl?.queryParameter("q")
            jsonResponse(WireFixtures.libraryPageJson(items = listOf(WireFixtures.libraryItemSummaryJson(title = "all"))))
        }
        val viewModel = libraryViewModel()
        settleState { viewModel.uiState.value.shelfItems.isNotEmpty() }

        // The screen composing for the first time is NOT a re-entry: the initial load already
        // carries the shelf fetch, so no second request may fire.
        viewModel.onScreenEntered()
        letPendingWorkLand()
        assertEquals(1, receivedShelfLimits.size)

        // Coming back from Now Playing: the shelf refetches silently and reorders.
        viewModel.onScreenEntered()
        settleState { viewModel.uiState.value.shelfItems.size == 2 }

        assertEquals(listOf("just played", "shelf book"), viewModel.uiState.value.shelfItems.map { it.title })
        assertEquals(2, receivedShelfLimits.size)
        // Silent: the browse list was not refetched and no loading state was raised.
        assertEquals(1, receivedQueries.size)
        assertTrue(!viewModel.uiState.value.loading)
        assertTrue(!viewModel.uiState.value.refreshing)
    }

    @Test
    fun `a failed silent shelf refresh keeps the stale shelf`() = runTest(dispatcher) {
        val failShelf = AtomicBoolean(false)
        dispatchLibrary(shelf = { if (failShelf.get()) failedResponse() else defaultShelfResponse() }) { request ->
            receivedQueries += request.requestUrl?.queryParameter("q")
            jsonResponse(WireFixtures.libraryPageJson(items = listOf(WireFixtures.libraryItemSummaryJson(title = "all"))))
        }
        val viewModel = libraryViewModel()
        settleState { viewModel.uiState.value.shelfItems.isNotEmpty() }
        viewModel.onScreenEntered() // first composition

        failShelf.set(true)
        viewModel.onScreenEntered() // re-entry: the silent refetch fails
        settleState { receivedShelfLimits.size == 2 }
        letPendingWorkLand()

        // Stale beats error: the held rows stay and no error row appears over them.
        assertEquals(listOf("shelf book"), viewModel.uiState.value.shelfItems.map { it.title })
        assertTrue(!viewModel.uiState.value.shelfError)
        assertEquals(null, viewModel.uiState.value.error)
    }

    @Test
    fun `pull-to-refresh refetches shelf and list together`() = runTest(dispatcher) {
        val viewModel = libraryViewModel()
        settleState { viewModel.uiState.value.shelfItems.isNotEmpty() }

        viewModel.refresh()
        settleState {
            receivedShelfLimits.size == 2 && receivedQueries.size == 2 && !viewModel.uiState.value.refreshing
        }

        assertEquals(listOf(null, null), receivedQueries)
    }

    @Test
    fun `no shelf request is made while a search is active`() = runTest(dispatcher) {
        val viewModel = libraryViewModel()
        settleState { viewModel.uiState.value.shelfItems.isNotEmpty() }
        viewModel.onScreenEntered() // first composition

        viewModel.search("cat")
        settleState { viewModel.uiState.value.items.singleOrNull()?.title == "cat" }

        // Every path that could fetch the shelf, while a query is active: re-entry,
        // an explicit shelf retry, and pull-to-refresh over the results.
        viewModel.onScreenEntered()
        viewModel.refreshShelf()
        viewModel.refresh()
        settleState { receivedQueries.size == 3 }
        letPendingWorkLand()

        assertEquals(1, receivedShelfLimits.size)
    }

    @Test
    fun `a failing request surfaces the mapped error`() = runTest(dispatcher) {
        dispatchLibrary {
            MockResponse().setResponseCode(502)
                .setBody("""{"code":"abs_unreachable","message":"Audiobookshelf down"}""")
        }
        val viewModel = libraryViewModel()

        settleState { viewModel.uiState.value.error != null }

        assertEquals("Audiobookshelf down", ((viewModel.uiState.value.error as UiError.Domain).error as RatatoskrError.Upstream).message)
    }

    // --- Mini player + shelf-staleness edge (decision record, issue #79/#101) -----------------

    @Test
    fun `the mini player mirrors an active session, resolves its speaker, and hides once it ends`() = runTest(dispatcher) {
        val sessionEnded = AtomicBoolean(false)
        dispatchLibrarySessionAndSpeakers(
            session = {
                if (sessionEnded.get()) {
                    MockResponse().setResponseCode(404)
                        .setBody("""{"code":"no_active_session","message":"Nothing playing"}""")
                } else {
                    jsonResponse(WireFixtures.sessionJson(state = "playing"))
                }
            },
        )
        val connectionManager = trustedConnectionManager()
        val sessionManager = SessionManager(connectionManager)
        val viewModel = libraryViewModel(connectionManager, sessionManager)
        settleState { viewModel.uiState.value.items.isNotEmpty() }

        sessionManager.poll()
        settleState { viewModel.uiState.value.miniPlayer?.speakerName != null }

        assertEquals(PlaybackState.PLAYING, viewModel.uiState.value.miniPlayer?.session?.state)
        assertEquals("Living Room", viewModel.uiState.value.miniPlayer?.speakerName)

        sessionEnded.set(true)
        sessionManager.poll()
        settleState { viewModel.uiState.value.miniPlayer == null }
    }

    @Test
    fun `a session arriving while the initial load is in flight survives the load`() = runTest(dispatcher) {
        // Paused, so no later poll would bring the mini player back: an identical snapshot is
        // never re-emitted by the session StateFlow (issue #197).
        val pageBlocked = CountDownLatch(1)
        dispatchLibrarySessionAndSpeakers(
            items = {
                pageBlocked.await()
                jsonResponse(WireFixtures.libraryPageJson(items = listOf(WireFixtures.libraryItemSummaryJson(title = "all"))))
            },
            session = { jsonResponse(WireFixtures.sessionJson(state = "paused")) },
        )
        val connectionManager = trustedConnectionManager()
        val sessionManager = SessionManager(connectionManager)
        val viewModel = libraryViewModel(connectionManager, sessionManager)
        settleState { viewModel.uiState.value.loading }

        sessionManager.poll()
        settleState { viewModel.uiState.value.miniPlayer?.speakerName != null }
        assertTrue(viewModel.uiState.value.loading)

        pageBlocked.countDown()
        settleState { viewModel.uiState.value.items.isNotEmpty() }

        assertEquals(PlaybackState.PAUSED, viewModel.uiState.value.miniPlayer?.session?.state)
        assertEquals("Living Room", viewModel.uiState.value.miniPlayer?.speakerName)
    }

    @Test
    fun `toggling the mini player pauses a playing session`() = runTest(dispatcher) {
        dispatchLibrarySessionAndSpeakers(
            session = { request ->
                if (request.path.orEmpty().endsWith("/pause")) {
                    jsonResponse(WireFixtures.sessionJson(state = "paused"))
                } else {
                    jsonResponse(WireFixtures.sessionJson(state = "playing"))
                }
            },
        )
        val connectionManager = trustedConnectionManager()
        val sessionManager = SessionManager(connectionManager)
        val viewModel = libraryViewModel(connectionManager, sessionManager)
        settleState { viewModel.uiState.value.items.isNotEmpty() }
        sessionManager.poll()
        settleState { viewModel.uiState.value.miniPlayer?.session?.state == PlaybackState.PLAYING }

        viewModel.toggleMiniPlayerPlayback()
        settleState { viewModel.uiState.value.miniPlayer?.session?.state == PlaybackState.PAUSED }

        assertEquals(null, viewModel.uiState.value.miniPlayerCommandError)
    }

    @Test
    fun `a failed mini player toggle surfaces a one-shot command error`() = runTest(dispatcher) {
        dispatchLibrarySessionAndSpeakers(
            session = { request ->
                if (request.path.orEmpty().endsWith("/pause")) {
                    MockResponse().setResponseCode(502)
                        .setBody("""{"code":"upstream_error","message":"Sonos is unavailable"}""")
                } else {
                    jsonResponse(WireFixtures.sessionJson(state = "playing"))
                }
            },
        )
        val connectionManager = trustedConnectionManager()
        val sessionManager = SessionManager(connectionManager)
        val viewModel = libraryViewModel(connectionManager, sessionManager)
        settleState { viewModel.uiState.value.items.isNotEmpty() }
        sessionManager.poll()
        settleState { viewModel.uiState.value.miniPlayer != null }

        viewModel.toggleMiniPlayerPlayback()
        settleState { viewModel.uiState.value.miniPlayerCommandError != null }

        val error = viewModel.uiState.value.miniPlayerCommandError
        assertEquals(
            "Sonos is unavailable",
            ((error as UiError.Domain).error as RatatoskrError.Upstream).message,
        )
        // The mini player itself keeps showing the (still playing) session - the failure is
        // only ever the one-shot snackbar, never a persisted error state on the card.
        assertEquals(PlaybackState.PLAYING, viewModel.uiState.value.miniPlayer?.session?.state)

        viewModel.clearMiniPlayerCommandError()
        assertEquals(null, viewModel.uiState.value.miniPlayerCommandError)
    }

    @Test
    fun `the active to none edge silently refetches the shelf`() = runTest(dispatcher) {
        val shelfFetches = AtomicInteger(0)
        val sessionEnded = AtomicBoolean(false)
        dispatchLibrarySessionAndSpeakers(
            shelf = {
                if (shelfFetches.incrementAndGet() == 1) {
                    defaultShelfResponse()
                } else {
                    jsonResponse(
                        WireFixtures.inProgressShelfJson(
                            items = listOf(WireFixtures.libraryItemSummaryJson(id = "s2", title = "just finished")),
                        ),
                    )
                }
            },
            session = {
                if (sessionEnded.get()) {
                    MockResponse().setResponseCode(404)
                        .setBody("""{"code":"no_active_session","message":"Nothing playing"}""")
                } else {
                    jsonResponse(WireFixtures.sessionJson(state = "playing"))
                }
            },
        )
        val connectionManager = trustedConnectionManager()
        val sessionManager = SessionManager(connectionManager)
        val viewModel = libraryViewModel(connectionManager, sessionManager)
        settleState { viewModel.uiState.value.shelfItems.isNotEmpty() }

        sessionManager.poll() // none -> active: not a trigger (only active -> none is)
        settleState { viewModel.uiState.value.miniPlayer != null }
        assertEquals(1, receivedShelfLimits.size)

        sessionEnded.set(true)
        sessionManager.poll() // active -> none
        settleState { viewModel.uiState.value.miniPlayer == null }
        settleState { viewModel.uiState.value.shelfItems.map { it.title } == listOf("just finished") }

        assertEquals(2, receivedShelfLimits.size)
        // Silent: no full-screen loading or pull-to-refresh state for this refetch.
        assertTrue(!viewModel.uiState.value.loading)
        assertTrue(!viewModel.uiState.value.refreshing)
    }

    @Test
    fun `the active to none edge during a search sets shelfStale, consumed when the query clears`() = runTest(dispatcher) {
        val shelfFetches = AtomicInteger(0)
        val sessionEnded = AtomicBoolean(false)
        dispatchLibrarySessionAndSpeakers(
            shelf = {
                if (shelfFetches.incrementAndGet() == 1) {
                    defaultShelfResponse()
                } else {
                    jsonResponse(
                        WireFixtures.inProgressShelfJson(
                            items = listOf(WireFixtures.libraryItemSummaryJson(id = "s2", title = "just finished")),
                        ),
                    )
                }
            },
            items = { request ->
                val q = request.requestUrl?.queryParameter("q")
                receivedQueries += q
                jsonResponse(WireFixtures.libraryPageJson(items = listOf(WireFixtures.libraryItemSummaryJson(title = q ?: "all"))))
            },
            session = {
                if (sessionEnded.get()) {
                    MockResponse().setResponseCode(404)
                        .setBody("""{"code":"no_active_session","message":"Nothing playing"}""")
                } else {
                    jsonResponse(WireFixtures.sessionJson(state = "playing"))
                }
            },
        )
        val connectionManager = trustedConnectionManager()
        val sessionManager = SessionManager(connectionManager)
        val viewModel = libraryViewModel(connectionManager, sessionManager)
        settleState { viewModel.uiState.value.shelfItems.isNotEmpty() }
        sessionManager.poll()
        settleState { viewModel.uiState.value.miniPlayer != null }

        viewModel.search("cat")
        settleState { viewModel.uiState.value.items.singleOrNull()?.title == "cat" }

        sessionEnded.set(true)
        sessionManager.poll() // active -> none fires mid-search: can't refetch the shelf now
        settleState { viewModel.uiState.value.miniPlayer == null }
        settleState { viewModel.uiState.value.shelfStale }
        assertEquals(1, receivedShelfLimits.size)

        viewModel.search("")
        settleState { viewModel.uiState.value.shelfItems.map { it.title } == listOf("just finished") }

        assertEquals(2, receivedShelfLimits.size)
        assertTrue(!viewModel.uiState.value.shelfStale)
    }

    @Test
    fun `the active to none edge while a search load is in flight still marks the shelf stale`() = runTest(dispatcher) {
        val shelfFetches = AtomicInteger(0)
        val sessionEnded = AtomicBoolean(false)
        val searchRequested = CountDownLatch(1)
        val searchBlocked = CountDownLatch(1)
        dispatchLibrarySessionAndSpeakers(
            shelf = {
                if (shelfFetches.incrementAndGet() == 1) {
                    defaultShelfResponse()
                } else {
                    jsonResponse(
                        WireFixtures.inProgressShelfJson(
                            items = listOf(WireFixtures.libraryItemSummaryJson(id = "s2", title = "just finished")),
                        ),
                    )
                }
            },
            items = { request ->
                val q = request.requestUrl?.queryParameter("q")
                if (q != null) {
                    searchRequested.countDown()
                    searchBlocked.await()
                }
                jsonResponse(WireFixtures.libraryPageJson(items = listOf(WireFixtures.libraryItemSummaryJson(title = q ?: "all"))))
            },
            session = {
                if (sessionEnded.get()) {
                    MockResponse().setResponseCode(404)
                        .setBody("""{"code":"no_active_session","message":"Nothing playing"}""")
                } else {
                    jsonResponse(WireFixtures.sessionJson(state = "playing"))
                }
            },
        )
        val connectionManager = trustedConnectionManager()
        val sessionManager = SessionManager(connectionManager)
        val viewModel = libraryViewModel(connectionManager, sessionManager)
        settleState { viewModel.uiState.value.shelfItems.isNotEmpty() }
        sessionManager.poll()
        settleState { viewModel.uiState.value.miniPlayer != null }

        viewModel.search("cat")
        settleState { searchRequested.count == 0L }

        sessionEnded.set(true)
        sessionManager.poll() // active -> none while the "cat" page is still on the wire
        settleState { viewModel.uiState.value.shelfStale }

        searchBlocked.countDown()
        settleState { viewModel.uiState.value.items.singleOrNull()?.title == "cat" }
        assertTrue(viewModel.uiState.value.shelfStale)

        viewModel.search("")
        settleState { viewModel.uiState.value.shelfItems.map { it.title } == listOf("just finished") }

        assertEquals(2, receivedShelfLimits.size)
        assertTrue(!viewModel.uiState.value.shelfStale)
    }

    @Test
    fun `the active to none edge while a full reload is in flight refetches the shelf once it lands`() = runTest(dispatcher) {
        val sessionEnded = AtomicBoolean(false)
        val reloadPageRequested = CountDownLatch(1)
        val reloadPageBlocked = CountDownLatch(1)
        val pageRequests = AtomicInteger(0)
        dispatchLibrarySessionAndSpeakers(
            // The shelf reflects the session's end only for a request that arrives after it.
            shelf = {
                if (sessionEnded.get()) {
                    jsonResponse(
                        WireFixtures.inProgressShelfJson(
                            items = listOf(WireFixtures.libraryItemSummaryJson(id = "s2", title = "just finished")),
                        ),
                    )
                } else {
                    defaultShelfResponse()
                }
            },
            items = {
                if (pageRequests.incrementAndGet() == 2) {
                    reloadPageRequested.countDown()
                    reloadPageBlocked.await()
                }
                jsonResponse(WireFixtures.libraryPageJson(items = listOf(WireFixtures.libraryItemSummaryJson(title = "all"))))
            },
            session = {
                if (sessionEnded.get()) {
                    MockResponse().setResponseCode(404)
                        .setBody("""{"code":"no_active_session","message":"Nothing playing"}""")
                } else {
                    jsonResponse(WireFixtures.sessionJson(state = "playing"))
                }
            },
        )
        val connectionManager = trustedConnectionManager()
        val sessionManager = SessionManager(connectionManager)
        val viewModel = libraryViewModel(connectionManager, sessionManager)
        settleState { viewModel.uiState.value.shelfItems.isNotEmpty() }
        sessionManager.poll()
        settleState { viewModel.uiState.value.miniPlayer != null }

        // Pull-to-refresh: its shelf request has already been answered with the pre-end shelf,
        // its page is still on the wire when the session ends.
        viewModel.refresh()
        settleState { reloadPageRequested.count == 0L && receivedShelfLimits.size == 2 }
        sessionEnded.set(true)
        sessionManager.poll()
        settleState { viewModel.uiState.value.miniPlayer == null }
        assertTrue(viewModel.uiState.value.refreshing)

        reloadPageBlocked.countDown()
        settleState { viewModel.uiState.value.shelfItems.map { it.title } == listOf("just finished") }

        assertEquals(3, receivedShelfLimits.size)
        assertTrue(!viewModel.uiState.value.refreshing)
        assertTrue(!viewModel.uiState.value.shelfStale)
    }
}
