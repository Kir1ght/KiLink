package com.csqtt.client.ui.v2.components

import com.csqtt.client.direct.Stage
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import java.security.MessageDigest

class ConnectionPortraitTest {
    @Test fun vkNeedsAWorkingPathNotJustARunningProcess() {
        for (bits in 0 until 128) for (workers in listOf(0, 1, 30)) {
            fun bit(n: Int) = bits and (1 shl n) != 0
            // The service must be running, the interface ready, and no suspension or transition pending.
            val visual = vkConfirmed(bit(0),bit(1),bit(2),bit(3),bit(4),bit(5), workers,bit(6))
            assertEquals("flags=$bits workers=$workers", bits == 97 && workers > 0, visual)
        }
    }

    @Test fun directAndAutoNeverSmileBeforeVerificationOrWhileSwitching() {
        for (stage in Stage.entries) for (requested in listOf(false, true)) {
            assertEquals(stage == Stage.ONLINE && !requested, directConfirmed(stage,requested))
        }
    }

    @Test fun atlasContainsTheWholeForwardExpressionWithoutTheReturnLoop() {
        val image = ImageIO.read(File("src/main/res/drawable-nodpi/kiri_expression.png"))
        assertEquals(1600,image.width)
        assertEquals(1600,image.height)
        val frames = (0..24).map { i ->
            image.getRGB(i % 5 * 320, i / 5 * 320, 320,320, null,0,320).contentHashCode()
        }
        assertEquals(25, frames.toSet().size)
        assertNotEquals(frames.first(), frames.last())
    }

    @Test fun atlasStartsWithTheOldGrayscaleTextureAndEndsWithTheOwnersExactColourReference() {
        val atlas = ImageIO.read(File("src/main/res/drawable-nodpi/kiri_expression.png"))
        var lastChroma = -1L
        for (frame in 0..24) {
            val tile = atlas.getRGB(frame % 5 * 320, frame / 5 * 320, 320, 320, null, 0, 320)
            var chroma = 0L
            val md = MessageDigest.getInstance("SHA-256")
            for (p in tile) {
                val r = p ushr 16 and 255
                val g = p ushr 8 and 255
                val b = p and 255
                chroma += maxOf(r,g,b) - minOf(r,g,b)
                md.update(r.toByte()); md.update(g.toByte()); md.update(b.toByte())
            }
            assertTrue("No colour jump backwards at frame $frame", chroma > lastChroma)
            lastChroma = chroma
            if (frame == 0 || frame == 24) {
                val digest = md.digest().joinToString("") { "%02x".format(it) }
                assertEquals(if (frame == 0)
                    "f526c04f6f54c3c578298672ba5165e60dc970193fc871a23a752fc7616a959f"
                    else "673a6ff9415c47111fdc443ee64d933a0447bef33cc592786385529275a4f579", digest)
            }
        }
    }
}
