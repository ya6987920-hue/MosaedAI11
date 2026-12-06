package com.mosaed.app.domain

import com.mosaed.app.data.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageCodecTest {
    @Test fun roundTrip() {
        val list = listOf(ChatMessage("كيفك؟", true, id = 1), ChatMessage("منيح، وإنت؟", false, id = 2))
        assertEquals(list, MessageCodec.decode(MessageCodec.encode(list)))
    }

    @Test fun pendingReplyRestoresAsFailed() {
        val list = listOf(ChatMessage("سؤال", true, id = 1), ChatMessage("نص الرد", false, id = 2, pending = true))
        val back = MessageCodec.decode(MessageCodec.encode(list))
        assertTrue(back[1].failed)
        assertEquals(false, back[1].pending)
    }

    @Test fun badInputGivesEmpty() {
        assertEquals(emptyList<ChatMessage>(), MessageCodec.decode(null))
        assertEquals(emptyList<ChatMessage>(), MessageCodec.decode("not json"))
    }
}
