package quay.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.data.model.EpisodeId
import quay.data.model.TitleId
import quay.data.repository.OfflineFirstProgressRepository
import quay.data.sync.ProfileSyncStore
import java.io.File
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Path
import java.util.UUID
import kotlin.time.Clock

internal data class DesktopPlaybackRequest(
    val titleId: String,
    val episodeId: String?,
    val videoId: String,
    val title: String,
    val subtitle: String?,
)

internal object DesktopIinaLauncher {
    private val dataNumberRegex = Regex(""""data"\s*:\s*([0-9]+(?:\.[0-9]+)?)""")

    private val iinaCandidates = listOf(
        "/Applications/IINA.app/Contents/MacOS/iina-cli",
        "${System.getProperty("user.home")}/Applications/IINA.app/Contents/MacOS/iina-cli",
        "/opt/homebrew/bin/iina",
        "/usr/local/bin/iina",
    )

    private const val SKIP_INTRO_LUA = """
local mp = require 'mp'

local function find_intro_end()
    local chapters = mp.get_property_native("chapter-list") or {}
    local pos = mp.get_property_number("time-pos") or 0
    for i, ch in ipairs(chapters) do
        local title = (ch.title or ""):lower()
        local start_t = ch.time or 0
        local end_t = chapters[i + 1] and chapters[i + 1].time or nil
        if (title:find("intro") or title:find("opening") or title == "op") and end_t then
            if pos >= start_t and pos < end_t - 1 then
                return end_t
            end
        end
    end
    return nil
end

mp.observe_property("time-pos", "number", function(_, pos)
    if not pos then return end
    if find_intro_end() then
        mp.osd_message("Skip Intro  [S]", 1.2)
    end
end)

mp.add_forced_key_binding("s", "quay-skip-intro", function()
    local target = find_intro_end()
    if target then
        mp.set_property_number("time-pos", target)
        mp.osd_message("Skipped Intro", 1.5)
    else
        mp.commandv("seek", "85", "relative")
        mp.osd_message("Skipped Intro (+85s)", 1.5)
    end
end)
"""

    fun findIinaCli(): String? = iinaCandidates.firstOrNull { File(it).canExecute() }

    suspend fun launch(
        request: DesktopPlaybackRequest,
        store: ProfileSyncStore,
        auth: DesktopAuth,
        scope: CoroutineScope,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val iinaCli = findIinaCli()
                ?: throw IOException("IINA is not installed. Install IINA.app in /Applications to play videos.")

            val localUri = DesktopDownloads.localPlaylistUri(request.videoId)
            val playback = if (localUri != null) {
                localUri to 0.0
            } else {
                val body = auth.startPlayback(request.videoId)
                body.streamUrl to body.positionSeconds
            }

            val id = UUID.randomUUID().toString().take(8)
            val socketFile = File("/tmp/quay-iina-$id.sock")
            socketFile.delete()
            val luaFile = File("/tmp/quay-iina-skip-$id.lua").apply {
                writeText(SKIP_INTRO_LUA)
                deleteOnExit()
            }

            val mediaTitle = listOfNotNull(request.title, request.subtitle).joinToString(" — ")
            val cmd = mutableListOf(
                iinaCli,
                "--no-stdin",
                "--mpv-input-ipc-server=${socketFile.absolutePath}",
                "--mpv-force-media-title=$mediaTitle",
                "--mpv-script=${luaFile.absolutePath}",
            )
            if (playback.second > 5.0) {
                cmd += "--mpv-start=${playback.second.toInt()}"
            }
            cmd += playback.first

            // Offline downloads share the connection with the stream; hold them until playback ends.
            val streamHold = if (localUri == null) DesktopDownloads.gate.holdForStream() else null
            val process = runCatching { ProcessBuilder(cmd).redirectErrorStream(true).start() }
                .onFailure { streamHold?.release() }
                .getOrThrow()

            scope.launch(Dispatchers.IO) {
                trackProgress(
                    process = process,
                    socketPath = socketFile.toPath(),
                    luaFile = luaFile,
                    request = request,
                    store = store,
                )
            }.invokeOnCompletion { streamHold?.release() }
            Unit
        }
    }

    private suspend fun trackProgress(
        process: Process,
        socketPath: Path,
        luaFile: File,
        request: DesktopPlaybackRequest,
        store: ProfileSyncStore,
    ) {
        val repo = OfflineFirstProgressRepository(store.session.database)
        var lastPos = 0.0
        var lastDur = 0.0

        suspend fun persist(pos: Double, dur: Double) {
            if (dur <= 0.0 || pos < 0.0) return
            runCatching {
                repo.saveProgress(
                    profileId = store.profileId,
                    titleId = TitleId(request.titleId),
                    episodeId = request.episodeId?.let(::EpisodeId),
                    positionSeconds = pos,
                    durationSeconds = dur,
                    watched = pos / dur >= 0.9,
                    now = Clock.System.now(),
                )
            }
        }

        try {
            // Wait up to 10s for IINA/mpv to create the IPC socket.
            var waited = 0
            while (!socketPath.toFile().exists() && waited < 20) {
                delay(500)
                waited++
            }

            while (socketPath.toFile().exists()) {
                val pos = queryMpvDouble(socketPath, "time-pos")
                val dur = queryMpvDouble(socketPath, "duration")
                if (pos == null && dur == null && !process.isAlive) break
                if (pos != null && dur != null && dur > 0.0) {
                    lastPos = pos
                    lastDur = dur
                    persist(pos, dur)
                }
                delay(5_000)
            }
            persist(lastPos, lastDur)
        } finally {
            socketPath.toFile().delete()
            luaFile.delete()
        }
    }

    private fun queryMpvDouble(socketPath: Path, property: String): Double? = runCatching {
        val addr = UnixDomainSocketAddress.of(socketPath)
        SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
            channel.connect(addr)
            val req = """{"command":["get_property","$property"]}""" + "\n"
            channel.write(ByteBuffer.wrap(req.toByteArray(Charsets.UTF_8)))
            val buf = ByteBuffer.allocate(1024)
            val n = channel.read(buf)
            if (n <= 0) return@use null
            val line = String(buf.array(), 0, n, Charsets.UTF_8).lineSequence().firstOrNull() ?: return@use null
            dataNumberRegex.find(line)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        }
    }.getOrNull()
}
