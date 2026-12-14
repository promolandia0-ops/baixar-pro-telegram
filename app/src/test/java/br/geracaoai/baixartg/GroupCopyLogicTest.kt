package br.geracaoai.baixartg

import br.geracaoai.baixartg.core.GroupCopyLogic
import br.geracaoai.baixartg.core.GroupCopyLogic.Item
import br.geracaoai.baixartg.core.GroupCopyLogic.MediaType
import org.junit.Assert.*
import org.junit.Test

class GroupCopyLogicTest {
    private fun solo(id: Long, t: MediaType = MediaType.PHOTO) = Item(id, 0, t)

    @Test fun typeFilter() {
        val sel = setOf(MediaType.PHOTO, MediaType.VIDEO)
        assertTrue(GroupCopyLogic.wanted(MediaType.PHOTO, sel))
        assertTrue(GroupCopyLogic.wanted(MediaType.VIDEO, sel))
        assertFalse(GroupCopyLogic.wanted(MediaType.FILE, sel))
        assertFalse(GroupCopyLogic.wanted(MediaType.AUDIO, sel))
        assertFalse(GroupCopyLogic.wanted(null, sel))   // texto/serviço nunca
        assertEquals(MediaType.entries.toSet(), GroupCopyLogic.ALL_TYPES)   // padrão: tudo marcado
    }

    @Test fun typesRoundTrip() {
        val t = setOf(MediaType.VIDEO, MediaType.AUDIO)
        assertEquals(t, GroupCopyLogic.typesFromString(GroupCopyLogic.typesToString(t)))
        assertEquals(GroupCopyLogic.ALL_TYPES, GroupCopyLogic.typesFromString(""))
        assertEquals(GroupCopyLogic.ALL_TYPES, GroupCopyLogic.typesFromString(null))
    }

    @Test fun resumeFilterSkipsCopiedSortsAndDedupes() {
        val items = listOf(solo(50), solo(10), solo(30), solo(30), solo(20), solo(60))
        assertEquals(listOf(10L, 20L, 30L, 50L, 60L), GroupCopyLogic.pending(items, 0).map { it.id })
        assertEquals(listOf(50L, 60L), GroupCopyLogic.pending(items, 30).map { it.id })
        assertTrue(GroupCopyLogic.pending(items, 60).isEmpty())
    }

    @Test fun batchesAreFullHundreds() {
        val items = (1L..250L).map { solo(it) }
        val b = GroupCopyLogic.batches(items)
        assertEquals(listOf(100, 100, 50), b.map { it.size })
        assertEquals(items, b.flatten())   // ordem preservada, nada perdido nem repetido
    }

    @Test fun albumNeverSplit() {
        // 98 soltas + álbum de 5 (ids 99..103) + 10 soltas: o lote 1 fecha com 98 e o álbum vai inteiro no lote 2
        val items = (1L..98L).map { solo(it) } + (99L..103L).map { Item(it, 777, MediaType.PHOTO) } + (104L..113L).map { solo(it) }
        val b = GroupCopyLogic.batches(items)
        assertEquals(listOf(98, 15), b.map { it.size })
        assertTrue(b[1].take(5).all { it.albumId == 777L })
        assertEquals(items, b.flatten())
        // álbum que cabe exatamente fica no mesmo lote
        val fit = (1L..95L).map { solo(it) } + (96L..100L).map { Item(it, 5, MediaType.VIDEO) } + listOf(solo(101))
        assertEquals(listOf(100, 1), GroupCopyLogic.batches(fit).map { it.size })
    }

    @Test fun adjacentAlbumsAndMixedTypes() {
        val items = listOf(Item(1, 1, MediaType.PHOTO), Item(2, 1, MediaType.VIDEO), Item(3, 2, MediaType.PHOTO), Item(4, 2, MediaType.PHOTO), solo(5))
        val b = GroupCopyLogic.batches(items, max = 3)
        assertEquals(listOf(listOf(1L, 2L), listOf(3L, 4L, 5L)), b.map { l -> l.map { it.id } })
    }

    @Test fun oversizedAlbumIsChunked() {
        val items = (1L..7L).map { Item(it, 9, MediaType.PHOTO) }
        assertEquals(listOf(3, 3, 1), GroupCopyLogic.batches(items, max = 3).map { it.size })
        assertTrue(GroupCopyLogic.batches(emptyList()).isEmpty())
    }

    @Test fun floodParsing() {
        assertEquals(7L, GroupCopyLogic.floodSeconds(429, "Too Many Requests: retry after 7"))
        assertEquals(30L, GroupCopyLogic.floodSeconds(420, "FLOOD_WAIT_30"))
        assertEquals(5L, GroupCopyLogic.floodSeconds(429, "Too Many Requests"))
        assertNull(GroupCopyLogic.floodSeconds(400, "Bad Request: message not found"))
    }

    @Test fun forbiddenErrors() {
        assertTrue(GroupCopyLogic.isCopyForbidden("Message can't be forwarded"))
        assertTrue(GroupCopyLogic.isCopyForbidden("Bad Request: CHAT_FORWARDS_RESTRICTED"))
        assertTrue(GroupCopyLogic.isCopyForbidden("Message has protected content and can't be copied"))
        assertFalse(GroupCopyLogic.isCopyForbidden("Too Many Requests: retry after 5"))
        assertFalse(GroupCopyLogic.isCopyForbidden(null))
    }

    @Test fun alreadyDeliveredAfterKill() {
        assertEquals(0, GroupCopyLogic.alreadyDelivered(100, 0))
        assertEquals(40, GroupCopyLogic.alreadyDelivered(100, 40))
        assertEquals(100, GroupCopyLogic.alreadyDelivered(100, 130))
        assertEquals(0, GroupCopyLogic.alreadyDelivered(100, -1))
    }

    @Test fun etaAndText() {
        assertEquals(-1L, GroupCopyLogic.etaSeconds(0, 1000, 10))
        assertEquals(100L, GroupCopyLogic.etaSeconds(100, 100_000, 100))
        assertEquals("calculando…", GroupCopyLogic.fmtEta(-1))
        assertEquals("~2 min", GroupCopyLogic.fmtEta(100))
        assertEquals("~1 h 30 min", GroupCopyLogic.fmtEta(5400))
        assertEquals("Lote 12 de 50 • 1.200 de 5.000", GroupCopyLogic.progressLine(12, 50, 1200, 5000))
        assertEquals("Salvos", GroupCopyLogic.topicName("  ", ""))
        assertEquals("Grupo X", GroupCopyLogic.topicName("", " Grupo X "))
        assertTrue(GroupCopyLogic.sameTopicName("Fotos do Grupo ", "fotos do grupo"))
    }
}
