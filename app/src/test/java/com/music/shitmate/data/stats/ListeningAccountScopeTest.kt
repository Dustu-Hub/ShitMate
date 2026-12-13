package com.music.shitmate.data.stats

import com.music.shitmate.data.model.Song
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.YearMonth

class ListeningAccountScopeTest {

    @Rule
    @JvmField
    val tmp = TemporaryFolder()

    private fun song(id: String, title: String = "Track $id") = Song(
        videoId = id,
        title = title,
        artist = "Artist",
        thumbnailUrl = null,
    )

    private fun bucketBytes(month: String, trackId: String, ms: Long, plays: Int): ByteArray =
        BucketMath.canonicalBytes(
            StoredBucket(
                month = month,
                tracks = listOf(TrackEntry(id = trackId, title = "Track $trackId", artist = "Artist", ms = ms, plays = plays)),
                artists = listOf(NameEntry(name = "Artist", ms = ms, plays = plays)),
            ),
        )

    @Test
    fun normalizeEmail_ignoresHandlesAndNormalizesCase() {
        assertEquals("user@gmail.com", ListeningAccountScope.normalizeEmail("  User@Gmail.COM "))
        assertNull(ListeningAccountScope.normalizeEmail("@channelHandle"))
        assertNull(ListeningAccountScope.normalizeEmail("   "))
        assertNull(ListeningAccountScope.normalizeEmail(null))
        assertEquals(
            ListeningAccountScope.keyFor("User@Gmail.com"),
            ListeningAccountScope.keyFor("user@gmail.com"),
        )
    }

    @Test
    fun accountsStayIsolated_andPeersMergeSymmetrically() = runBlocking {
        val dir = tmp.newFolder("files")
        val month = YearMonth.now().toString()

        ListeningStats.initForDir(dir, "alice@gmail.com")
        ListeningStats.record(song("s1"), playedMs = 1_800_000L, countsAsPlay = true) // 30m local
        PeerListening.putMonthFor(
            accountEmail = "alice@gmail.com",
            deviceId = "device-b",
            name = "Tablet",
            updatedAt = 100L,
            month = month,
            bytes = bucketBytes(month, "s2", 3_600_000L, 1), // 60m peer
            md5 = "md5-b",
        )
        ListeningStats.peersChanged("alice@gmail.com")

        val aliceSummary = ListeningStats.summary(ReplayPeriod.ALL_TIME)
        assertEquals(5_400_000L, aliceSummary.totalMs)
        assertEquals(90L, aliceSummary.minutes)

        // Switching to Bob gives Bob a clean slate without leaking Alice's hours.
        ListeningStats.setAccount("bob@gmail.com")
        val bobSummary = ListeningStats.summary(ReplayPeriod.ALL_TIME)
        assertEquals(0L, bobSummary.totalMs)
        assertEquals(0, ListeningStats.exportAll().size)

        // Switching back to Alice restores Alice's full merged hours.
        ListeningStats.setAccount("alice@gmail.com")
        val aliceAgain = ListeningStats.summary(ReplayPeriod.ALL_TIME)
        assertEquals(5_400_000L, aliceAgain.totalMs)

        // Simulate Device B (owns s2=60m locally and has s1=30m as peer): same total!
        val dirB = tmp.newFolder("files-device-b")
        ListeningStats.initForDir(dirB, "alice@gmail.com")
        ListeningStats.importAllFor(
            "alice@gmail.com",
            listOf(BucketMath.decode(bucketBytes(month, "s2", 3_600_000L, 1))),
        )
        PeerListening.putMonthFor(
            accountEmail = "alice@gmail.com",
            deviceId = "device-a",
            name = "Phone",
            updatedAt = 100L,
            month = month,
            bytes = bucketBytes(month, "s1", 1_800_000L, 1),
            md5 = "md5-a",
        )
        ListeningStats.peersChanged("alice@gmail.com")
        val deviceBSummary = ListeningStats.summary(ReplayPeriod.ALL_TIME)
        assertEquals(aliceAgain.totalMs, deviceBSummary.totalMs)
        assertEquals(aliceAgain.minutes, deviceBSummary.minutes)
    }

    @Test
    fun legacyFilesMigrateOnce_intoFirstSignedInAccountOnly() = runBlocking {
        val dir = tmp.newFolder("files-legacy")
        val month = YearMonth.now().toString()
        val legacyDir = File(dir, "listening").apply { mkdirs() }
        File(legacyDir, "$month.json").writeBytes(bucketBytes(month, "legacy1", 7_200_000L, 2)) // 120m

        // User upgrades while signed out, then signs into Alice first.
        ListeningStats.initForDir(dir, accountEmail = null)
        assertEquals(7_200_000L, ListeningStats.summary(ReplayPeriod.ALL_TIME).totalMs)

        ListeningStats.setAccount("alice@gmail.com")
        assertEquals(7_200_000L, ListeningStats.summary(ReplayPeriod.ALL_TIME).totalMs)

        // Second account must not claim Alice's migrated legacy listening.
        ListeningStats.setAccount("second@gmail.com")
        assertEquals(0L, ListeningStats.summary(ReplayPeriod.ALL_TIME).totalMs)
    }
}
