package com.gba.emulator.shell

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PushedRomLoaderTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun debugCacheUsesTheSameHeaderValidation() {
        val file = temporary.newFile(PushedRomLoader.CACHE_ROM_NAME)
        val image = SyntheticRom.buildPersistenceTestRomWithValidHeader()
        file.writeBytes(image)
        val loaded = PushedRomLoader.loadFile(file).getOrThrow()
        assertArrayEquals(image, loaded.bytes)
        assertEquals("PERSISTTEST", loaded.title)
        image[0xBD]++
        file.writeBytes(image)
        assertTrue(PushedRomLoader.loadFile(file).isFailure)
    }

    @Test fun rejectsOversizedOrChangingCacheBeforeAcceptingValidBytes() {
        val file = temporary.newFile()
        file.writeBytes(SyntheticRom.buildPersistenceTestRomWithValidHeader())
        fun declared(size: Long) = object : File(file.path) {
            override fun length() = size
        }
        val over = PushedRomLoader.loadFile(declared(RomLoader.MAX_ROM_BYTES.toLong() + 2))
        assertEquals(RomValidator.ValidationError.TooLarge(32).message, over.exceptionOrNull()?.message)
        val changing = PushedRomLoader.loadFile(declared(file.length() - 2))
        assertTrue(changing.exceptionOrNull() is IOException)
    }

    @Test fun providerSizeIsCheckedAgainstActualBytes() {
        val rom = SyntheticRom.buildPersistenceTestRom()
        with(RomLoader) {
            for (size in listOf(null, -1L, rom.size.toLong())) {
                val shortReads = object : ByteArrayInputStream(rom) {
                    override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 7))
                }
                assertArrayEquals(rom, shortReads.readBytesUpTo(300, size))
            }
            for (size in listOf(254L, 258L, Long.MAX_VALUE)) {
                assertThrows(IOException::class.java) { ByteArrayInputStream(rom).readBytesUpTo(300, size) }
            }
            val stalled = object : ByteArrayInputStream(rom) {
                override fun read(b: ByteArray, off: Int, len: Int) = 0
            }
            assertThrows(IOException::class.java) { stalled.readBytesUpTo(300) }
            assertThrows(IOException::class.java) { stalled.readBytesUpTo(300, 256L) }
        }
    }

    @Test fun titleIsSafeAsciiUpToTheFirstNul() {
        val rom = SyntheticRom.buildPersistenceTestRom()
        byteArrayOf(65, -1, 13, 32, 0, 66).copyInto(rom, 0xA0)
        assertEquals("A??", RomLoader.readCartridgeTitle(rom))
    }

    @Test fun streamingLimitReadsAtMostOneExtraByte() {
        val exact = ByteArray(8192) { it.toByte() }
        val oversized = ByteArrayInputStream(exact + byteArrayOf(1, 2, 3))
        with(RomLoader) {
            assertArrayEquals(exact, ByteArrayInputStream(exact).readBytesUpTo(exact.size))
            assertThrows(IOException::class.java) { oversized.readBytesUpTo(exact.size) }
        }
        assertEquals(2, oversized.available())
    }
}
