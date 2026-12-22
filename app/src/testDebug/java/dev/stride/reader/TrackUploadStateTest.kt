package dev.stride.reader

import dev.stride.reader.upload.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class TrackUploadStateTest {
    @Test fun pollingSurvivesAChangeOfObserverAndRejectsDuplicateStarts() = runBlocking {
        var posts = 0
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val state = TrackUploadState(object : TrackUploadRequests {
            override suspend fun startUpload(file: UploadFile): TrackUploadProgress {
                posts++
                return TrackUploadParser.parseUploadResponse("""[{"id":"11","progress":12,"workflow":"new"}]""")
            }
            override suspend fun uploadProgress(id: String): TrackUploadProgress {
                started.complete(Unit)
                finish.await()
                return TrackUploadParser.parseProgressResponse(
                    """[{"id":"11","workflow":"success","activity":{"id":"55"}}]""")
            }
        }) {}
        val file = UploadFile("a", "sample.fit", 1) { byteArrayOf(1).inputStream() }
        val running = async { state.upload(file) }
        started.await()
        assertEquals(12, (state["a"] as UploadUiState.Uploading).progress)
        assertNull(state.upload(file))
        finish.complete(Unit)
        assertEquals("55", running.await()?.activityId)
        assertEquals("55", (state["a"] as UploadUiState.Uploaded).activityId)
        assertEquals(1, posts)
    }

    @Test fun knownAndUnknownLengthsEachPostAndRefreshOnlyOnceDespitePollFailure() = runBlocking {
        for (size in listOf(3L, -1L)) {
            var posts = 0
            var refreshes = 0
            var polls = 0
            var opens = 0
            val state = TrackUploadState(object : TrackUploadRequests {
                override suspend fun startUpload(file: UploadFile): TrackUploadProgress {
                    posts++
                    file.body().writeTo(Buffer())
                    return TrackUploadParser.parseUploadResponse("""[{"id":"19","workflow":"new","progress":"?"}]""")
                }
                override suspend fun uploadProgress(id: String): TrackUploadProgress {
                    assertEquals("19", id)
                    if (++polls == 1) throw java.io.IOException("offline")
                    return TrackUploadParser.parseProgressResponse(
                        """[{"id":"19","workflow":"success","activity":{"id":"55"}}]""")
                }
            }) {}
            val file = UploadFile("file", "track.fit", size) { opens++; byteArrayOf(1, 2, 3).inputStream() }
            try {
                state.upload(file) { refreshes++ }
                fail("Expected a polling failure")
            } catch (_: java.io.IOException) { }
            assertEquals(0, refreshes)
            val failed = state[file.key] as UploadUiState.Failed
            assertTrue(failed.canCheckAgain)
            assertEquals("55", state.upload(file, failed) { refreshes++ }?.activityId)
            assertNull(state.upload(file, failed) { refreshes++ })
            assertEquals(1, posts)
            assertEquals(1, opens)
            assertEquals(2, polls)
            assertEquals(1, refreshes)
        }
    }

    @Test fun bodyReadsOnlyOnWriteAndChecksTheSize() {
        var opens = 0
        val file = UploadFile("b", "track.fit", 2) { opens++; byteArrayOf(1).inputStream() }
        val body = file.body()
        assertEquals(2L, body.contentLength())
        assertEquals(0, opens)
        assertThrows(TrackUploadException::class.java) { body.writeTo(Buffer()) }
        assertEquals(1, opens)
    }
}
