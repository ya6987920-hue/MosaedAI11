package com.mosaed.app.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamEventsTest {
    @Test fun text() = assertEquals(StreamEvent.Text("أهلين"), StreamEvents.parse("""{"t":"أهلين"}"""))
    @Test fun done() = assertEquals(StreamEvent.Done, StreamEvents.parse("""{"done":true}"""))
    @Test fun error() = assertEquals(
        StreamEvent.Error("overloaded"),
        StreamEvents.parse("""{"error":{"code":"upstream_error","message":"overloaded"}}"""),
    )
    @Test fun garbageIsIgnored() {
        assertEquals(StreamEvent.Ignore, StreamEvents.parse(""))
        assertEquals(StreamEvent.Ignore, StreamEvents.parse("{not json"))
        assertEquals(StreamEvent.Ignore, StreamEvents.parse("""{"t":""}"""))
    }
}
