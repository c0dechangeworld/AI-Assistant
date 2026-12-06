package com.example.core.session

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SessionUiStateTest {

    @Test
    fun `queue approvals and expanded state survive a restart`(@TempDir dir: Path) {
        val store = JsonlChatSessionStore(dir)
        val meta = store.createSession("Chat 1")
        store.writeUiState(
            meta.id,
            SessionUiState(
                queue = listOf(
                    QueuedTurnDraft(
                        id = 7,
                        text = "第一个问题",
                        mode = "Craft",
                        mentionNames = listOf("Foo.kt"),
                    ),
                    QueuedTurnDraft(
                        id = 8,
                        text = "第二个问题",
                        mode = "Plan",
                        answersAskUser = true,
                    ),
                ),
                queuePaused = true,
                approvals = listOf(
                    StoredApproval(
                        id = "req-1",
                        callId = "call-1",
                        command = "rm -rf build",
                        cwd = "/tmp",
                        reason = "危险命令",
                        decision = "SKIP",
                    ),
                ),
                expanded = mapOf(
                    "tool:call-1:expanded" to true,
                    "user:0:process" to true,
                ),
            ),
        )
        store.close()

        val reopened = JsonlChatSessionStore(dir)
        val state = reopened.readUiState(meta.id)!!
        assertEquals(2, state.queue.size)
        assertEquals(7L, state.queue[0].id)
        assertEquals("第一个问题", state.queue[0].text)
        assertEquals(listOf("Foo.kt"), state.queue[0].mentionNames)
        assertTrue(state.queue[1].answersAskUser)
        assertTrue(state.queuePaused)
        assertEquals("SKIP", state.approvals.single().decision)
        assertEquals(true, state.expanded["tool:call-1:expanded"])
        assertEquals(true, state.expanded["user:0:process"])
        reopened.close()
    }

    @Test
    fun `empty snapshot is treated as never saved`(@TempDir dir: Path) {
        val store = JsonlChatSessionStore(dir)
        val meta = store.createSession("Chat 1")
        assertNull(store.readUiState(meta.id))

        store.writeUiState(meta.id, SessionUiState())
        assertNull(store.readUiState(meta.id))
        store.close()
    }

    @Test
    fun `paused for answer is kept apart from paused by stop`(@TempDir dir: Path) {
        // 两种暂停的解除条件不同：合并成一个布尔，重启后那张提问卡的保护就没了
        //（卡片出现之前排队的消息会被当成答案发出去）。
        val store = JsonlChatSessionStore(dir)
        val meta = store.createSession("Chat 1")
        store.writeUiState(meta.id, SessionUiState(pausedForAnswer = true))
        store.close()

        val reopened = JsonlChatSessionStore(dir)
        val state = reopened.readUiState(meta.id)!!
        assertTrue(state.pausedForAnswer)
        // 停过（queuePaused）不能反推成等回答。
        assertFalse(state.queuePaused)
        reopened.close()
    }

    @Test
    fun `clear and delete remove ui state with the session`(@TempDir dir: Path) {
        val store = JsonlChatSessionStore(dir)
        val meta = store.createSession("Chat 1")
        val state = SessionUiState(
            queue = listOf(QueuedTurnDraft(id = 1, text = "待发送")),
            queuePaused = true,
        )
        store.writeUiState(meta.id, state)
        assertTrue(store.readUiState(meta.id) != null)

        store.clearMessages(meta.id)
        assertNull(store.readUiState(meta.id))

        store.writeUiState(meta.id, state)
        store.deleteSession(meta.id)
        assertNull(store.readUiState(meta.id))
        assertFalse(store.listSessions().any { it.id == meta.id })
        store.close()
    }
}
