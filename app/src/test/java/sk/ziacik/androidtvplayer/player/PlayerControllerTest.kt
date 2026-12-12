package sk.ziacik.androidtvplayer.player

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import sk.ziacik.androidtvplayer.channel.TvChannel
import sk.ziacik.androidtvplayer.epg.EpgRepository
import sk.ziacik.androidtvplayer.resolver.ProgramMetadata
import sk.ziacik.androidtvplayer.resolver.StreamResolution
import sk.ziacik.androidtvplayer.resolver.StreamSource

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerControllerTest {
    @Test
    fun `last channel toggles between two distinct selected channels`() = runTest {
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { channel -> fallbackResolution(channel) },
            playerPort = FakePlayerPort(),
        )
        controller.start()
        advanceUntilIdle()
        assertTrue(!controller.lastChannel())
        controller.selectChannel(TvChannel.DVOJKA)
        advanceUntilIdle()
        controller.selectChannel(TvChannel.DVOJKA)
        assertTrue(controller.lastChannel())
        advanceUntilIdle()
        assertEquals(TvChannel.JEDNOTKA, controller.state.value.channel)
        assertTrue(controller.lastChannel())
        advanceUntilIdle()
        assertEquals(TvChannel.DVOJKA, controller.state.value.channel)
        controller.selectChannel(TvChannel.MARKIZA)
        advanceUntilIdle()
        assertTrue(controller.lastChannel())
        advanceUntilIdle()
        assertEquals(TvChannel.DVOJKA, controller.state.value.channel)
    }

    @Test
    fun `EPG lookup starts before media becomes ready`() = runTest {
        var requests = 0
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.MARKIZA,
            resolve = { fallbackResolution(TvChannel.MARKIZA) },
            playerPort = player,
            epgRepository = EpgRepository { _, _ ->
                requests += 1
                ProgramMetadata("EPG relácia", 1_000L, 2_000L, true)
            },
        )

        controller.start()
        advanceUntilIdle()

        assertEquals(1, requests)
        assertTrue(controller.state.value is PlayerUiState.Preparing)
    }

    @Test
    fun `ready playback is not delayed and receives EPG metadata when it arrives`() = runTest {
        val player = FakePlayerPort()
        val epgResult = CompletableDeferred<ProgramMetadata?>()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { fallbackResolution() },
            playerPort = player,
            epgRepository = EpgRepository { _, _ -> epgResult.await() },
        )

        controller.start()
        advanceUntilIdle()
        player.registeredListener.onReady(player.latestLoadId, isPlaying = true)
        runCurrent()

        assertEquals("JEDNOTKA", (controller.state.value as PlayerUiState.Ready).program.title)

        epgResult.complete(ProgramMetadata("EPG relácia", 1_000L, 2_000L, true))
        advanceUntilIdle()

        assertEquals("EPG relácia", (controller.state.value as PlayerUiState.Ready).program.title)
    }

    @Test
    fun `late EPG result cannot replace metadata after a channel switch`() = runTest {
        val player = FakePlayerPort()
        val firstResult = CompletableDeferred<ProgramMetadata?>()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { channel -> fallbackResolution(channel) },
            playerPort = player,
            epgRepository = EpgRepository { channel, _ ->
                if (channel == TvChannel.JEDNOTKA) firstResult.await() else null
            },
        )

        controller.start()
        advanceUntilIdle()
        player.registeredListener.onReady(player.latestLoadId, isPlaying = true)
        runCurrent()
        controller.selectChannel(TvChannel.DVOJKA)
        advanceUntilIdle()
        player.registeredListener.onReady(player.latestLoadId, isPlaying = true)
        firstResult.complete(ProgramMetadata("Stará relácia", 1_000L, 2_000L, true))
        advanceUntilIdle()

        val ready = controller.state.value as PlayerUiState.Ready
        assertEquals(TvChannel.DVOJKA, ready.channel)
        assertEquals("DVOJKA", ready.program.title)
    }

    @Test
    fun `native programme interval does not request EPG`() = runTest {
        var requests = 0
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { playableResolution() },
            playerPort = player,
            epgRepository = EpgRepository { _, _ ->
                requests += 1
                null
            },
        )

        controller.start()
        advanceUntilIdle()
        player.registeredListener.onReady(player.latestLoadId, isPlaying = true)
        runCurrent()

        assertEquals(0, requests)
    }

    @Test
    fun `missing EPG is requested once per media load`() = runTest {
        var requests = 0
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.MARKIZA,
            resolve = { fallbackResolution(TvChannel.MARKIZA) },
            playerPort = player,
            epgRepository = EpgRepository { _, _ ->
                requests += 1
                null
            },
        )

        controller.start()
        advanceUntilIdle()
        player.registeredListener.onReady(player.latestLoadId, isPlaying = true)
        advanceUntilIdle()
        player.registeredListener.onPlayingChanged(player.latestLoadId, isPlaying = true)
        advanceUntilIdle()

        assertEquals(1, requests)
    }

    @Test
    fun `refreshing playback after an EPG programme ends loads the next programme`() = runTest {
        var nowMs = 1_500L
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.MARKIZA,
            resolve = { fallbackResolution(TvChannel.MARKIZA) },
            playerPort = player,
            nowMs = { nowMs },
            epgRepository = EpgRepository { _, currentMs ->
                if (currentMs < 2_000L) {
                    ProgramMetadata("Prvá relácia", 1_000L, 2_000L, true)
                } else {
                    ProgramMetadata("Druhá relácia", 2_000L, 3_000L, true)
                }
            },
        )

        controller.start()
        advanceUntilIdle()
        player.registeredListener.onReady(player.latestLoadId, isPlaying = true)
        advanceUntilIdle()
        assertEquals("Prvá relácia", (controller.state.value as PlayerUiState.Ready).program.title)

        nowMs = 2_000L
        controller.refreshPlaybackSnapshot()
        advanceUntilIdle()

        assertEquals("Druhá relácia", (controller.state.value as PlayerUiState.Ready).program.title)
    }

    @Test
    fun `expired STVR metadata is refreshed through its native resolver`() = runTest {
        var nowMs = 50_000L
        var resolveCalls = 0
        var epgRequests = 0
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = {
                resolveCalls += 1
                if (resolveCalls == 1) {
                    playableResolution("first")
                } else {
                    StreamResolution.Playable(
                        ProgramMetadata("Nová relácia", 100_000L, 200_000L, true),
                        StreamSource("https://cdn.example/second.m3u8", "ua"),
                    )
                }
            },
            playerPort = player,
            nowMs = { nowMs },
            epgRepository = EpgRepository { _, _ ->
                epgRequests += 1
                ProgramMetadata("Nesprávny zdroj", 100_000L, 200_000L, true)
            },
        )

        controller.start()
        advanceUntilIdle()
        player.registeredListener.onReady(player.latestLoadId, isPlaying = true)
        nowMs = 100_000L
        controller.refreshPlaybackSnapshot()
        runCurrent()
        player.registeredListener.onReady(player.latestLoadId, isPlaying = true)
        advanceUntilIdle()

        assertEquals(2, resolveCalls)
        assertEquals(0, epgRequests)
        assertEquals("Nová relácia", (controller.state.value as PlayerUiState.Ready).program.title)
    }

    @Test
    fun `expired STVR programme stops the old stream when the next programme is unavailable`() = runTest {
        var nowMs = 50_000L
        var resolveCalls = 0
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = {
                resolveCalls += 1
                if (resolveCalls == 1) {
                    playableResolution("first")
                } else {
                    StreamResolution.Unavailable(
                        ProgramMetadata("Obmedzená relácia", 100_000L, 200_000L, false),
                    )
                }
            },
            playerPort = player,
            nowMs = { nowMs },
        )

        controller.start()
        advanceUntilIdle()
        player.registeredListener.onReady(player.latestLoadId, isPlaying = true)
        nowMs = 100_000L
        controller.refreshPlaybackSnapshot()
        runCurrent()

        assertEquals(1, player.stopCalls)
        assertEquals(2, resolveCalls)
        assertEquals(
            PlayerUiState.Unavailable(
                TvChannel.JEDNOTKA,
                ProgramMetadata("Obmedzená relácia", 100_000L, 200_000L, false),
                nextRetryAtMs = 202_000L,
            ),
            controller.state.value,
        )
        controller.release()
    }

    @Test
    fun `initial channel is retained from resolving through ready`() = runTest {
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.DVOJKA,
            resolve = { playableResolution() },
            playerPort = player,
        )

        assertEquals(
            PlayerUiState.Resolving(TvChannel.DVOJKA),
            controller.state.value,
        )

        controller.start()
        advanceUntilIdle()
        player.registeredListener.onReady(player.latestLoadId, isPlaying = true)

        val ready = controller.state.value as PlayerUiState.Ready
        assertEquals(TvChannel.DVOJKA, ready.channel)
    }

    @Test
    fun `seek back is exactly ten seconds and clamps to zero`() = runTest {
        val player = FakePlayerPort(
            snapshot = playback(currentPositionMs = 5_000L),
        )
        val controller = controller(player, this)

        controller.seekBack()

        assertEquals(listOf(0L), player.seekPositions)
    }

    @Test
    fun `seek forward is exactly ten seconds and clamps to duration`() = runTest {
        val player = FakePlayerPort(
            snapshot = playback(
                currentPositionMs = 95_000L,
                durationMs = 100_000L,
            ),
        )
        val controller = controller(player, this)

        controller.seekForward()

        assertEquals(listOf(100_000L), player.seekPositions)
    }

    @Test
    fun `seek does nothing when item is not seekable`() = runTest {
        val player = FakePlayerPort(snapshot = playback(isSeekable = false))
        val controller = controller(player, this)

        controller.seekBack()
        controller.seekForward()

        assertTrue(player.seekPositions.isEmpty())
    }

    @Test
    fun `go live delegates to default live position`() = runTest {
        val player = FakePlayerPort()
        val controller = controller(player, this)

        controller.goLive()

        assertEquals(1, player.goLiveCalls)
    }

    @Test
    fun `retry performs a fresh resolve and reload`() = runTest {
        var resolveCalls = 0
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { _ ->
                resolveCalls += 1
                StreamResolution.Playable(
                    program = PROGRAM,
                    source = StreamSource(
                        url = "https://cdn.example/$resolveCalls.m3u8",
                        userAgent = "ua",
                    ),
                )
            },
            playerPort = player,
        )

        controller.start()
        advanceUntilIdle()
        controller.retry()
        advanceUntilIdle()

        assertEquals(2, resolveCalls)
        assertEquals(
            listOf(
                "https://cdn.example/1.m3u8",
                "https://cdn.example/2.m3u8",
            ),
            player.loadedSources.map(StreamSource::url),
        )
    }

    @Test
    fun `SWEET TV playback failure resolves and loads a fresh stream`() = runTest {
        var resolveCalls = 0
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.SVET_NARUBY,
            resolve = { _ ->
                resolveCalls += 1
                playableResolution("sweet-$resolveCalls")
            },
            playerPort = player,
        )

        controller.start()
        advanceUntilIdle()
        player.registeredListener.onError(player.latestLoadId, "HTTP 403")
        advanceUntilIdle()

        assertEquals(2, resolveCalls)
        assertEquals(
            listOf(
                "https://cdn.example/sweet-1.m3u8",
                "https://cdn.example/sweet-2.m3u8",
            ),
            player.loadedSources.map(StreamSource::url),
        )
        assertEquals(
            PlayerUiState.Preparing(TvChannel.SVET_NARUBY, PROGRAM),
            controller.state.value,
        )
    }

    @Test
    fun `resolve failure exposes error state`() = runTest {
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { throw IOException("offline") },
            playerPort = FakePlayerPort(),
        )

        controller.start()
        runCurrent()

        val error = controller.state.value as PlayerUiState.Error
        assertEquals(TvChannel.JEDNOTKA, error.channel)
        assertEquals("Stream sa nepodarilo načítať", error.message)
        assertEquals("Sieťové pripojenie nie je dostupné", error.reason)
        controller.release()
    }

    @Test
    fun `ordinary resolve failures retry with exponential backoff`() = runTest {
        var resolveCalls = 0
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = {
                resolveCalls += 1
                throw IOException("offline")
            },
            playerPort = FakePlayerPort(),
            nowMs = { testScheduler.currentTime },
        )

        controller.start()
        runCurrent()

        assertEquals(1, resolveCalls)
        assertEquals(1_000L, (controller.state.value as PlayerUiState.Error).nextRetryAtMs)
        advanceTimeBy(999L)
        runCurrent()
        assertEquals(1, resolveCalls)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(2, resolveCalls)
        assertEquals(3_000L, (controller.state.value as PlayerUiState.Error).nextRetryAtMs)
        controller.release()
    }

    @Test
    fun `manual retry replaces the pending ordinary retry`() = runTest {
        var resolveCalls = 0
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = {
                resolveCalls += 1
                throw IOException("offline")
            },
            playerPort = FakePlayerPort(),
            nowMs = { testScheduler.currentTime },
        )

        controller.start()
        runCurrent()
        controller.retry()
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(3, resolveCalls)
        controller.release()
    }

    @Test
    fun `resolve failure exposes a safe network reason`() = runTest {
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { throw IOException("https://cdn.example/private-token.m3u8") },
            playerPort = FakePlayerPort(),
        )

        controller.start()
        runCurrent()

        assertTrue(
            controller.state.value.toString().contains(
                "reason=Sieťové pripojenie nie je dostupné",
            ),
        )
        controller.release()
    }

    @Test
    fun `resolve failure records its diagnostic cause`() = runTest {
        val failure = IOException("offline")
        val diagnostics = mutableListOf<Pair<String, Throwable?>>()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { throw failure },
            playerPort = FakePlayerPort(),
            diagnostics = { message, cause -> diagnostics += message to cause },
        )

        controller.start()
        runCurrent()

        assertEquals("Stream resolve failed for JEDNOTKA", diagnostics.single().first)
        assertSame(failure, diagnostics.single().second)
        controller.release()
    }

    @Test
    fun `player failure records Media3 diagnostic without a stream URL`() = runTest {
        val diagnostics = mutableListOf<Pair<String, Throwable?>>()
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { playableResolution() },
            playerPort = player,
            diagnostics = { message, cause -> diagnostics += message to cause },
        )

        controller.start()
        advanceUntilIdle()
        player.registeredListener.onError(
            player.latestLoadId,
            "ERROR_CODE_IO_BAD_HTTP_STATUS",
        )

        assertEquals(
            "Media3 playback failed: ERROR_CODE_IO_BAD_HTTP_STATUS",
            diagnostics.single().first,
        )
        assertEquals(null, diagnostics.single().second)
    }

    @Test
    fun `playback HTTP failure exposes its response code without a stream URL`() = runTest {
        val player = FakePlayerPort()
        val controller = controller(player, this)

        controller.start()
        advanceUntilIdle()
        player.registeredListener.onError(player.latestLoadId, "HTTP 403")

        val error = controller.state.value as PlayerUiState.Error
        assertTrue(error.toString().contains("reason=Server stream odmietol (HTTP 403)"))
        assertTrue(!error.toString().contains("cdn.example"))
    }

    @Test
    fun `malformed HLS manifest explains that the source is not a playlist`() = runTest {
        val player = FakePlayerPort()
        val controller = controller(player, this)

        controller.start()
        advanceUntilIdle()
        player.registeredListener.onError(
            player.latestLoadId,
            "ERROR_CODE_PARSING_MANIFEST_MALFORMED",
        )

        val error = controller.state.value as PlayerUiState.Error
        assertTrue(error.toString().contains("reason=Zdroj neposlal platný HLS playlist"))
    }

    @Test
    fun `ready state contains program and latest playback snapshot`() = runTest {
        val player = FakePlayerPort(
            snapshot = playback(
                currentPositionMs = 40_000L,
                durationMs = 100_000L,
                liveOffsetMs = 60_000L,
                isSeekable = true,
                isPlaying = true,
            ),
        )
        val controller = controller(player, this)

        controller.start()
        advanceUntilIdle()
        player.registeredListener.onReady(player.latestLoadId, isPlaying = true)
        controller.refreshPlaybackSnapshot()

        assertEquals(PROGRAM, (controller.state.value as PlayerUiState.Ready).program)
        assertEquals(player.snapshot, (controller.state.value as PlayerUiState.Ready).playback)
    }

    @Test
    fun `playing callback refreshes ready playback state`() = runTest {
        val player = FakePlayerPort(snapshot = playback(isPlaying = false))
        val controller = controller(player, this)
        controller.start()
        advanceUntilIdle()
        player.registeredListener.onReady(player.latestLoadId, isPlaying = false)

        player.snapshot = player.snapshot.copy(isPlaying = true)
        player.registeredListener.onPlayingChanged(player.latestLoadId, isPlaying = true)

        assertTrue((controller.state.value as PlayerUiState.Ready).playback.isPlaying)
    }

    @Test
    fun `restricted program retries two seconds after announced end`() = runTest {
        val resolvedChannels = mutableListOf<TvChannel>()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { channel ->
                resolvedChannels += channel
                if (resolvedChannels.size == 1) {
                    StreamResolution.Unavailable(PROGRAM.copy(endsAtMs = 20_000L))
                } else {
                    playableResolution()
                }
            },
            playerPort = FakePlayerPort(),
            nowMs = { 10_000L },
        )

        controller.start()
        runCurrent()
        assertTrue(controller.state.value is PlayerUiState.Unavailable)
        advanceTimeBy(11_999L)
        runCurrent()
        assertEquals(listOf(TvChannel.JEDNOTKA), resolvedChannels)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(TvChannel.JEDNOTKA, TvChannel.JEDNOTKA), resolvedChannels)
    }

    @Test
    fun `unavailable programme without end time uses ordinary retry`() = runTest {
        var resolveCalls = 0
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { _ ->
                resolveCalls += 1
                StreamResolution.Unavailable(PROGRAM.copy(endsAtMs = null))
            },
            playerPort = FakePlayerPort(),
            nowMs = { 10_000L },
        )

        controller.start()
        runCurrent()
        advanceTimeBy(999L)
        runCurrent()
        assertEquals(1, resolveCalls)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(2, resolveCalls)
        controller.release()
    }

    @Test
    fun `manual retry cancels scheduled restricted retry`() = runTest {
        val resolvedChannels = mutableListOf<TvChannel>()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { channel ->
                resolvedChannels += channel
                if (resolvedChannels.size == 1) {
                    StreamResolution.Unavailable(PROGRAM.copy(endsAtMs = 70_000L))
                } else {
                    playableResolution()
                }
            },
            playerPort = FakePlayerPort(),
            nowMs = { 10_000L },
        )

        controller.start()
        runCurrent()
        controller.retry()
        runCurrent()
        advanceTimeBy(62_000L)
        runCurrent()

        assertEquals(listOf(TvChannel.JEDNOTKA, TvChannel.JEDNOTKA), resolvedChannels)
    }

    @Test
    fun `release cancels scheduled retry and releases player`() = runTest {
        var resolveCalls = 0
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { _ ->
                resolveCalls += 1
                StreamResolution.Unavailable(PROGRAM.copy(endsAtMs = null))
            },
            playerPort = player,
        )
        controller.start()
        runCurrent()

        controller.release()
        advanceTimeBy(60_000L)
        runCurrent()

        assertEquals(1, resolveCalls)
        assertEquals(1, player.releaseCalls)
    }

    @Test
    fun `channel up pauses old source loads Dvojka and persists it`() = runTest {
        val resolvedChannels = mutableListOf<TvChannel>()
        val savedChannels = mutableListOf<TvChannel>()
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { channel ->
                resolvedChannels += channel
                playableResolution(channel.storageKey)
            },
            playerPort = player,
            onChannelSelected = savedChannels::add,
        )

        controller.start()
        advanceUntilIdle()
        controller.channelUp()
        advanceUntilIdle()

        assertEquals(listOf(TvChannel.JEDNOTKA, TvChannel.DVOJKA), resolvedChannels)
        assertEquals(listOf(TvChannel.DVOJKA), savedChannels)
        assertEquals(1, player.pauseCalls)
        assertEquals(0, player.stopCalls)
        assertEquals(TvChannel.DVOJKA, controller.state.value.channel)
        assertEquals("https://cdn.example/dvojka.m3u8", player.loadedSources.last().url)
    }

    @Test
    fun `direct selection pauses old source loads requested channel and persists it`() = runTest {
        val resolvedChannels = mutableListOf<TvChannel>()
        val savedChannels = mutableListOf<TvChannel>()
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { channel ->
                resolvedChannels += channel
                playableResolution(channel.storageKey)
            },
            playerPort = player,
            onChannelSelected = savedChannels::add,
        )

        controller.start()
        advanceUntilIdle()
        controller.selectChannel(TvChannel.entries[11])
        advanceUntilIdle()

        assertEquals(listOf(TvChannel.JEDNOTKA, TvChannel.entries[11]), resolvedChannels)
        assertEquals(listOf(TvChannel.entries[11]), savedChannels)
        assertEquals(1, player.pauseCalls)
        assertEquals(0, player.stopCalls)
        assertEquals(TvChannel.entries[11], controller.state.value.channel)
    }

    @Test
    fun `channel down wraps from Jednotka to the last channel`() = runTest {
        val controller = controller(FakePlayerPort(), this)

        controller.channelDown()
        advanceUntilIdle()

        assertEquals(TvChannel.SVET_NARUBY, controller.state.value.channel)
    }

    @Test
    fun `stale cancelled resolve cannot replace latest channel`() = runTest {
        val jednotka = CompletableDeferred<StreamResolution>()
        val dvojka = CompletableDeferred<StreamResolution>()
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { channel ->
                if (channel == TvChannel.JEDNOTKA) jednotka.await() else dvojka.await()
            },
            playerPort = player,
        )

        controller.start()
        runCurrent()
        controller.channelUp()
        runCurrent()
        dvojka.complete(playableResolution("dvojka"))
        advanceUntilIdle()
        jednotka.complete(playableResolution("jednotka"))
        advanceUntilIdle()

        assertEquals(TvChannel.DVOJKA, controller.state.value.channel)
        assertEquals(
            listOf("https://cdn.example/dvojka.m3u8"),
            player.loadedSources.map(StreamSource::url),
        )
    }

    @Test
    fun `old player callbacks cannot overwrite a channel being resolved`() = runTest {
        val dvojka = CompletableDeferred<StreamResolution>()
        val diagnostics = mutableListOf<String>()
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { channel ->
                if (channel == TvChannel.JEDNOTKA) {
                    playableResolution("jednotka")
                } else {
                    dvojka.await()
                }
            },
            playerPort = player,
            diagnostics = { message, _ -> diagnostics += message },
        )

        controller.start()
        advanceUntilIdle()
        val oldLoadId = player.latestLoadId
        player.registeredListener.onReady(oldLoadId, isPlaying = true)
        controller.channelUp()
        runCurrent()
        player.registeredListener.onReady(oldLoadId, isPlaying = true)
        player.registeredListener.onError(oldLoadId, "OLD_SOURCE_ERROR")

        assertEquals(PlayerUiState.Resolving(TvChannel.DVOJKA), controller.state.value)
        assertTrue(diagnostics.isEmpty())
        dvojka.complete(playableResolution("dvojka"))
        advanceUntilIdle()
    }

    @Test
    fun `switching cancels restricted retry for old channel`() = runTest {
        val calls = mutableListOf<TvChannel>()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { channel ->
                calls += channel
                if (channel == TvChannel.JEDNOTKA) {
                    StreamResolution.Unavailable(PROGRAM.copy(endsAtMs = null))
                } else {
                    playableResolution("dvojka")
                }
            },
            playerPort = FakePlayerPort(),
        )

        controller.start()
        runCurrent()
        controller.channelUp()
        runCurrent()
        advanceTimeBy(60_000L)
        runCurrent()

        assertEquals(listOf(TvChannel.JEDNOTKA, TvChannel.DVOJKA), calls)
    }

    @Test
    fun `callbacks from replaced load are ignored after Dvojka loads`() = runTest {
        val diagnostics = mutableListOf<String>()
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { channel -> playableResolution(channel.storageKey) },
            playerPort = player,
            diagnostics = { message, _ -> diagnostics += message },
        )

        controller.start()
        advanceUntilIdle()
        val jednotkaLoadId = player.latestLoadId
        controller.channelUp()
        advanceUntilIdle()
        val dvojkaLoadId = player.latestLoadId

        player.registeredListener.onReady(jednotkaLoadId, isPlaying = true)
        player.registeredListener.onError(jednotkaLoadId, "OLD_SOURCE_ERROR")

        assertEquals(PlayerUiState.Preparing(TvChannel.DVOJKA, PROGRAM), controller.state.value)
        assertTrue(diagnostics.isEmpty())
        player.registeredListener.onReady(dvojkaLoadId, isPlaying = true)
        assertEquals(TvChannel.DVOJKA, controller.state.value.channel)
        assertTrue(controller.state.value is PlayerUiState.Ready)
    }

    @Test
    fun `callbacks from first Jednotka load are ignored after a full channel cycle`() = runTest {
        val diagnostics = mutableListOf<String>()
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = { channel -> playableResolution(channel.storageKey) },
            playerPort = player,
            diagnostics = { message, _ -> diagnostics += message },
        )

        controller.start()
        advanceUntilIdle()
        val firstJednotkaLoadId = player.latestLoadId
        repeat(TvChannel.entries.size) {
            controller.channelUp()
            advanceUntilIdle()
        }
        val latestJednotkaLoadId = player.latestLoadId

        player.registeredListener.onReady(firstJednotkaLoadId, isPlaying = true)
        player.registeredListener.onError(firstJednotkaLoadId, "VERY_OLD_SOURCE_ERROR")

        assertEquals(PlayerUiState.Preparing(TvChannel.JEDNOTKA, PROGRAM), controller.state.value)
        assertTrue(diagnostics.isEmpty())
        player.registeredListener.onReady(latestJednotkaLoadId, isPlaying = true)
        assertTrue(controller.state.value is PlayerUiState.Ready)
    }

    @Test
    fun `release is terminal and idempotent`() = runTest {
        var resolveCalls = 0
        val savedChannels = mutableListOf<TvChannel>()
        val diagnostics = mutableListOf<String>()
        val player = FakePlayerPort()
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.JEDNOTKA,
            resolve = {
                resolveCalls += 1
                playableResolution()
            },
            playerPort = player,
            onChannelSelected = savedChannels::add,
            diagnostics = { message, _ -> diagnostics += message },
        )

        controller.start()
        advanceUntilIdle()
        val releasedLoadId = player.latestLoadId
        val stateAtRelease = controller.state.value
        controller.release()
        controller.release()

        controller.start()
        controller.retry()
        controller.channelUp()
        controller.channelDown()
        controller.refreshPlaybackSnapshot()
        controller.seekBack()
        controller.seekForward()
        controller.togglePlayback()
        controller.goLive()
        player.registeredListener.onReady(releasedLoadId, isPlaying = true)
        player.registeredListener.onPlayingChanged(releasedLoadId, isPlaying = false)
        player.registeredListener.onError(releasedLoadId, "AFTER_RELEASE")
        advanceUntilIdle()

        assertEquals(1, resolveCalls)
        assertEquals(1, player.releaseCalls)
        assertEquals(0, player.stopCalls)
        assertTrue(player.seekPositions.isEmpty())
        assertEquals(0, player.playCalls)
        assertEquals(0, player.pauseCalls)
        assertEquals(0, player.goLiveCalls)
        assertTrue(savedChannels.isEmpty())
        assertTrue(diagnostics.isEmpty())
        assertEquals(stateAtRelease, controller.state.value)
    }

    @Test
    fun `synchronous player load failure emits channel error and rejects callbacks`() = runTest {
        val failure = IllegalStateException("https://cdn.example/secret-token.m3u8")
        val diagnostics = mutableListOf<Pair<String, Throwable?>>()
        val player = FakePlayerPort(loadFailure = failure)
        val controller = PlayerController(
            scope = this,
            initialChannel = TvChannel.DVOJKA,
            resolve = { playableResolution("secret-token") },
            playerPort = player,
            diagnostics = { message, cause -> diagnostics += message to cause },
        )

        controller.start()
        runCurrent()
        val failedLoadId = player.latestLoadId

        val error = controller.state.value as PlayerUiState.Error
        assertEquals(TvChannel.DVOJKA, error.channel)
        assertEquals("Stream sa nepodarilo načítať", error.message)
        assertEquals("Prehrávač nedokázal pripraviť stream", error.reason)
        assertEquals("Media3 load failed", diagnostics.single().first)
        assertEquals(null, diagnostics.single().second)
        assertTrue(!diagnostics.single().first.contains("secret-token"))

        player.registeredListener.onReady(failedLoadId, isPlaying = true)
        player.registeredListener.onError(failedLoadId, "LATE_LOAD_CALLBACK")

        assertEquals(error, controller.state.value)
        assertEquals(1, diagnostics.size)
        controller.release()
    }

    private fun controller(
        player: FakePlayerPort,
        scope: CoroutineScope,
        initialChannel: TvChannel = TvChannel.JEDNOTKA,
    ) = PlayerController(
        scope = scope,
        initialChannel = initialChannel,
        resolve = { playableResolution() },
        playerPort = player,
    )

    private fun playableResolution(suffix: String = "live") = StreamResolution.Playable(
        program = PROGRAM,
        source = StreamSource("https://cdn.example/$suffix.m3u8", "ua"),
    )

    private fun fallbackResolution(channel: TvChannel = TvChannel.JEDNOTKA) = StreamResolution.Playable(
        program = ProgramMetadata(channel.displayName, null, null, true),
        source = StreamSource("https://cdn.example/${channel.storageKey}.m3u8", "ua"),
    )

    private fun playback(
        currentPositionMs: Long = 30_000L,
        durationMs: Long? = 100_000L,
        liveOffsetMs: Long? = 70_000L,
        isSeekable: Boolean = true,
        isPlaying: Boolean = true,
    ) = PlaybackSnapshot(
        currentPositionMs = currentPositionMs,
        durationMs = durationMs,
        liveOffsetMs = liveOffsetMs,
        isSeekable = isSeekable,
        isPlaying = isPlaying,
    )

    private class FakePlayerPort(
        var snapshot: PlaybackSnapshot = PlaybackSnapshot(
            currentPositionMs = 30_000L,
            durationMs = 100_000L,
            liveOffsetMs = 70_000L,
            isSeekable = true,
            isPlaying = true,
        ),
        var loadFailure: Throwable? = null,
    ) : PlayerPort {
        lateinit var registeredListener: PlayerPort.Listener
        val loadedSources = mutableListOf<StreamSource>()
        val loadIds = mutableListOf<Long>()
        val seekPositions = mutableListOf<Long>()
        var goLiveCalls = 0
        var playCalls = 0
        var pauseCalls = 0
        var stopCalls = 0
        var releaseCalls = 0

        override fun snapshot() = snapshot

        val latestLoadId: Long
            get() = loadIds.last()

        override fun load(loadId: Long, source: StreamSource) {
            loadIds += loadId
            loadedSources += source
            loadFailure?.let { throw it }
        }

        override fun play() {
            playCalls += 1
            snapshot = snapshot.copy(isPlaying = true)
        }

        override fun pause() {
            pauseCalls += 1
            snapshot = snapshot.copy(isPlaying = false)
        }

        override fun seekTo(positionMs: Long) {
            seekPositions += positionMs
        }

        override fun goLive() {
            goLiveCalls += 1
        }

        override fun stop() {
            stopCalls += 1
        }

        override fun release() {
            releaseCalls += 1
        }

        override fun setListener(listener: PlayerPort.Listener) {
            registeredListener = listener
        }
    }

    private companion object {
        val PROGRAM = ProgramMetadata(
            title = "Večerný program",
            startsAtMs = 1_000L,
            endsAtMs = 100_000L,
            internetAllowed = true,
        )
    }
}
