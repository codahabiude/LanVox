package com.example.wifip2pchat

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LanVoxConnectionTest {

    private lateinit var context: Context
    private lateinit var testMasterKey: SecretKey

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("lanvox_crypto_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        testMasterKey = SecretKeySpec(ByteArray(32) { 7 }, "AES")
        CryptoManager.injectTestMasterKey(testMasterKey)
        CryptoManager.ensureInitialized(context)
        PeerRegistry.clear()
        PeerRegistry.selfId = "node_alice"
        PendingMessageQueue.clear()
        ConnectionStateBus.clearAll()
    }

    @After
    fun tearDown() {
        PendingMessageQueue.clear()
        ConnectionStateBus.clearAll()
        PeerRegistry.clear()
    }

    @Test
    fun testExponentialReconnectBackoffSchedule() {
        val expected = listOf(
            2_000L,
            4_000L,
            8_000L,
            16_000L,
            30_000L,
            30_000L,
            30_000L
        )
        expected.forEachIndexed { attempt, ms ->
            assertEquals("Attempt $attempt backoff mismatch", ms, ConnectionStateBus.computeReconnectBackoffMs(attempt))
        }
    }

    @Test
    fun testHeartbeatEvaluatorPingAndDeadTimeout() {
        val t0 = 100_000L
        // Immediately after RX and ping -> OK
        assertEquals(
            HeartbeatAction.OK,
            HeartbeatEvaluator.evaluate(lastRxMs = t0, lastPingSentMs = t0, nowMs = t0 + 4_000L)
        )

        // 10s elapsed since last ping (RX is within 25s) -> SEND_PING
        assertEquals(
            HeartbeatAction.SEND_PING,
            HeartbeatEvaluator.evaluate(lastRxMs = t0, lastPingSentMs = t0, nowMs = t0 + 10_000L)
        )

        // 24.9s since RX with recent ping -> OK
        assertEquals(
            HeartbeatAction.OK,
            HeartbeatEvaluator.evaluate(lastRxMs = t0, lastPingSentMs = t0 + 20_000L, nowMs = t0 + 24_999L)
        )

        // 25s elapsed with no RX -> DEAD_TIMEOUT (even if a ping was just sent)
        assertEquals(
            HeartbeatAction.DEAD_TIMEOUT,
            HeartbeatEvaluator.evaluate(lastRxMs = t0, lastPingSentMs = t0 + 20_000L, nowMs = t0 + 25_000L)
        )

        // New RX resets idle clock back to OK
        val newRx = t0 + 24_500L
        assertEquals(
            HeartbeatAction.OK,
            HeartbeatEvaluator.evaluate(lastRxMs = newRx, lastPingSentMs = t0 + 20_000L, nowMs = t0 + 26_000L)
        )
    }

    @Test
    fun testBoundedLineReaderParsesLinesAndRejectsOversizedLines() {
        val stream = ByteArrayInputStream("HELLO|1\r\nPING:123\nLAST_NO_NL".toByteArray(Charsets.UTF_8))
        assertEquals("HELLO|1", LineReaderUtil.readLineBounded(stream, maxBytes = 64))
        assertEquals("PING:123", LineReaderUtil.readLineBounded(stream, maxBytes = 64))
        assertEquals("LAST_NO_NL", LineReaderUtil.readLineBounded(stream, maxBytes = 64))
        assertNull(LineReaderUtil.readLineBounded(stream, maxBytes = 64))

        // Small bound overflow
        val tooLongSmall = ByteArrayInputStream("0123456789ABCDEFG\n".toByteArray(Charsets.UTF_8))
        var threwSmall = false
        try {
            LineReaderUtil.readLineBounded(tooLongSmall, maxBytes = 16)
        } catch (_: LineTooLongException) {
            threwSmall = true
        }
        assertTrue("Expected LineTooLongException for >16 bytes", threwSmall)

        // Default 1 MB bound overflow
        val overOneMb = ByteArray(LineReaderUtil.DEFAULT_MAX_LINE_BYTES + 8) { 'A'.code.toByte() }
        var threwDefault = false
        try {
            LineReaderUtil.readLineBounded(ByteArrayInputStream(overOneMb))
        } catch (_: LineTooLongException) {
            threwDefault = true
        }
        assertTrue("Expected LineTooLongException for >1MB line", threwDefault)
    }

    @Test
    fun testHandshakeFailureLimiterBlocksAfterThreeFailuresAndExpires() {
        var fakeNow = 10_000L
        val limiter = HandshakeFailureLimiter(maxFailures = 3, windowMs = 60_000L, nowProvider = { fakeNow })

        assertFalse(limiter.recordFailureAndCheckBlocked("node_bob"))
        fakeNow += 5_000L
        assertFalse(limiter.recordFailureAndCheckBlocked("node_bob"))
        fakeNow += 5_000L
        assertTrue(limiter.recordFailureAndCheckBlocked("node_bob"))
        assertTrue(limiter.isBlocked("node_bob"))

        // Advance past the 60s window for the earliest failures
        fakeNow = 71_000L
        assertFalse(limiter.isBlocked("node_bob"))

        limiter.reset("node_bob")
        assertFalse(limiter.recordFailureAndCheckBlocked("node_bob"))
    }

    @Test
    fun testConnectionStateBusChipLabels() {
        ConnectionStateBus.updateState("peer_1", ConnectionStateBus.PeerLinkState.DISCOVERING, "lan")
        assertEquals("Discovering", ConnectionStateBus.statusFor("peer_1")?.displayChipLabel())

        ConnectionStateBus.updateState("peer_1", ConnectionStateBus.PeerLinkState.CONNECTING, "p2p")
        assertEquals("Connecting", ConnectionStateBus.statusFor("peer_1")?.displayChipLabel())

        ConnectionStateBus.updateState("peer_1", ConnectionStateBus.PeerLinkState.SECURING, "p2p")
        assertEquals("Securing", ConnectionStateBus.statusFor("peer_1")?.displayChipLabel())

        ConnectionStateBus.markConnected("peer_1", "p2p")
        assertEquals("Connected (P2P)", ConnectionStateBus.statusFor("peer_1")?.displayChipLabel())

        ConnectionStateBus.markConnected("peer_1", "lan")
        assertEquals("Connected (LAN)", ConnectionStateBus.statusFor("peer_1")?.displayChipLabel())

        ConnectionStateBus.markReconnecting("peer_1", "lan")
        assertEquals("Reconnecting (#1)", ConnectionStateBus.statusFor("peer_1")?.displayChipLabel())

        ConnectionStateBus.markFailed("peer_1", "lan", "Handshake rejected")
        assertEquals("Failed: Handshake rejected", ConnectionStateBus.statusFor("peer_1")?.displayChipLabel())
    }

    @Test
    fun testPendingMessageQueueDrainAndFail() {
        PendingMessageQueue.enqueue("m1", "peer_a", "peer_a", "TXT:hello A")
        // Duplicate msgId + recipient should not enqueue twice
        PendingMessageQueue.enqueue("m1", "peer_a", "peer_a", "TXT:hello A")
        PendingMessageQueue.enqueue("m2", Constants.GROUP_PEER_ID, Constants.RECIPIENT_BROADCAST, "TXT:hello group")
        PendingMessageQueue.enqueue("m3", "peer_b", "peer_b", "TXT:hello B")

        assertEquals(3, PendingMessageQueue.size())
        assertTrue(PendingMessageQueue.hasPendingFor("peer_a"))
        assertTrue(PendingMessageQueue.hasPendingFor(Constants.GROUP_PEER_ID))

        val drainedA = PendingMessageQueue.drainForPeer("peer_a")
        assertEquals(listOf("m1", "m2"), drainedA.map { it.msgId })
        assertFalse(PendingMessageQueue.hasPendingFor("peer_a"))
        assertTrue(PendingMessageQueue.hasPendingFor("peer_b"))

        val failedB = PendingMessageQueue.failAllForPeer("peer_b")
        assertEquals(listOf("m3"), failedB.map { it.msgId })
        assertEquals(0, PendingMessageQueue.size())
    }

    @Test
    fun testRoomMessageStatusTransitionsAndMigration5To6() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, LanvoxDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = ChatRepository(context, db.chatMessageDao())
            val queued = ChatMessage(
                text = "Queued hello",
                isSentByMe = true,
                status = MessageStatus.QUEUED,
                messageId = "msg_q_1"
            )
            repo.insertMessage(queued, "peer_bob", "Bob")

            var history = repo.loadHistory("peer_bob")
            assertEquals(1, history.size)
            assertEquals(MessageStatus.QUEUED, history[0].status)
            assertNull(history[0].failureReason)

            // QUEUED -> SENT
            repo.updateOutgoingStatusAndReasonByMessageId("peer_bob", "msg_q_1", MessageStatus.SENT, null)
            history = repo.loadHistory("peer_bob")
            assertEquals(MessageStatus.SENT, history[0].status)

            // SENT -> DELIVERED -> READ
            repo.markMessagesDelivered("peer_bob", listOf("msg_q_1"))
            assertEquals(MessageStatus.DELIVERED, repo.loadHistory("peer_bob")[0].status)

            repo.markMessagesRead("peer_bob", listOf("msg_q_1"))
            assertEquals(MessageStatus.READ, repo.loadHistory("peer_bob")[0].status)

            // Failed state with explicit reason
            val failing = ChatMessage(
                text = "Blocked send",
                isSentByMe = true,
                status = MessageStatus.QUEUED,
                messageId = "msg_q_2"
            )
            repo.insertMessage(failing, "peer_bob", "Bob")
            repo.updateOutgoingStatusAndReasonByMessageId(
                "peer_bob",
                "msg_q_2",
                MessageStatus.FAILED,
                "Identity handshake failed"
            )
            val failedLoaded = repo.loadHistory("peer_bob").first { it.messageId == "msg_q_2" }
            assertEquals(MessageStatus.FAILED, failedLoaded.status)
            assertEquals("Identity handshake failed", failedLoaded.failureReason)
        } finally {
            db.close()
        }

        // Verify MIGRATION_5_6 executes cleanly on a v5 schema SQLite database
        val factory = FrameworkSQLiteOpenHelperFactory()
        val helper = factory.create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(null) // in-memory SQLite
                .callback(object : SupportSQLiteOpenHelper.Callback(5) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS messages (
                                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                text TEXT NOT NULL,
                                is_sent INTEGER NOT NULL,
                                timestamp INTEGER NOT NULL,
                                peer_id TEXT,
                                peer_name TEXT,
                                sender_name TEXT,
                                status TEXT NOT NULL,
                                attachment_name TEXT,
                                attachment_mime TEXT,
                                attachment_size INTEGER NOT NULL DEFAULT 0,
                                attachment_path TEXT,
                                attachment_state TEXT NOT NULL DEFAULT 'NONE',
                                transfer_id TEXT,
                                message_id TEXT,
                                reply_to_id TEXT,
                                reply_to_sender TEXT,
                                reply_to_text TEXT,
                                reactions TEXT,
                                is_starred INTEGER NOT NULL DEFAULT 0,
                                is_pinned INTEGER NOT NULL DEFAULT 0,
                                edited_at INTEGER,
                                expires_at INTEGER,
                                message_type TEXT NOT NULL DEFAULT 'STANDARD'
                            )
                            """.trimIndent()
                        )
                    }

                    override fun onUpgrade(
                        db: androidx.sqlite.db.SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int
                    ) = Unit
                })
                .build()
        )
        helper.writableDatabase.use { sqlDb ->
            sqlDb.execSQL(
                "INSERT INTO messages (text, is_sent, timestamp, peer_id, status) VALUES ('hi', 1, 1000, 'p1', 'SENT')"
            )
            LanvoxDatabase.MIGRATION_5_6.migrate(sqlDb)
            sqlDb.query("SELECT text, status, failure_reason FROM messages").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("hi", cursor.getString(0))
                assertEquals("SENT", cursor.getString(1))
                assertTrue(cursor.isNull(2))
            }
        }
        helper.close()
    }
}
