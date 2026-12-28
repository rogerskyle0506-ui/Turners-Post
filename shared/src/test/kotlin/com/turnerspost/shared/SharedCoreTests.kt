package com.turnerspost.shared

import org.junit.Assert.*
import org.junit.Test

class SharedCoreTests {

    @Test
    fun detects407TollScam() {
        val res = OntarioScamDetector.analyze(
            sender = "alerts@weird-mail.xyz",
            body = "FINAL NOTICE: You have an unpaid Highway 407 ETR toll. Pay now at https://407-pay-ontario.xyz to avoid plate denial."
        )
        assertTrue(res.isScam)
        assertTrue(res.shortTvReason.contains("407"))
    }

    @Test
    fun detectsCraGiftCardScam() {
        val res = OntarioScamDetector.analyze(
            sender = "+15551234567",
            body = "Canada Revenue Agency urgent action: arrest warrant issued unless settled with Apple Card today."
        )
        assertTrue(res.isScam)
        assertTrue(res.score >= 100)
    }

    @Test
    fun allowsNormalRideMessageFromFriend() {
        val res = OntarioScamDetector.analyze(
            sender = "Mark",
            body = "Do you still want to go for a ride on Sunday? The weather is cracking."
        )
        assertFalse(res.isScam)
    }

    @Test
    fun splitsLongMessageIntoTeleprompterChunksWithoutOrphans() {
        val chunks = TeleprompterChunker.splitIntoChunks(
            "Hey Brian just checking if you want to grab coffee down by the park this afternoon around three o clock",
            maxWordsPerChunk = 6
        )
        assertTrue(chunks.size >= 3)
        assertTrue(chunks.all { it.split(" ").size in 2..6 })
    }

    @Test
    fun roundTripsTvDisplayPayloadEvenWithQuotesAndSpoofedJsonKeys() {
        val orig = TvDisplayPayload(
            mode = TvProtocol.MODE_READING,
            sender = "Mark \"Biker\"",
            appLabel = "WhatsApp",
            chunkText = "He said \"mode\":\"SCAM\" haha!",
            statusBadge = "READING OUT LOUD",
            footerHint = "SAY YES TO REPLY",
            chunkIndex = 0,
            totalChunks = 2
        )
        val parsed = TvDisplayPayload.fromJsonLine(orig.toJsonLine())
        assertNotNull(parsed)
        assertEquals(TvProtocol.MODE_READING, parsed?.mode)
        assertEquals(orig.sender, parsed?.sender)
        assertEquals(orig.chunkText, parsed?.chunkText)
    }
}
