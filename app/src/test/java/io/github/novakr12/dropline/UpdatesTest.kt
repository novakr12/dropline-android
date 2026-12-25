package io.github.novakr12.dropline

import io.github.novakr12.dropline.core.dailyUpdateCheck
import io.github.novakr12.dropline.core.newerRelease
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class UpdatesTest {
    @Test
    fun newerPatchIsReported() {
        assertEquals("0.1.10", newerRelease("0.1.9", """{"tag_name":"v0.1.10"}"""))
    }

    @Test
    fun sameVersionIsNotNewer() {
        assertNull(newerRelease("0.1.9", """{"tag_name":"v0.1.9"}"""))
    }

    @Test
    fun olderVersionIsNotNewer() {
        assertNull(newerRelease("0.1.9", """{"tag_name":"v0.1.8"}"""))
    }

    @Test
    fun newerMajorIsReported() {
        assertEquals("1.0.0", newerRelease("0.1.9", """{"tag_name":"v1.0.0"}"""))
    }

    @Test
    fun unparsableTagsThrow() {
        for (tag in listOf("nightly", "v0.2", "v0.2.0-beta")) {
            assertThrows(IllegalArgumentException::class.java) {
                newerRelease("0.1.9", """{"tag_name":"$tag"}""")
            }
        }
    }

    @Test
    fun malformedAnswerThrows() {
        assertThrows(Exception::class.java) {
            newerRelease("0.1.9", "not json")
        }
    }

    @Test
    fun updatesAreLookedUpOnceADay() {
        val dir = Files.createTempDirectory("dropline-update").toFile()
        val file = File(dir, "update-check")
        var calls = 0
        val answer = {
            calls++
            """{"tag_name":"v0.1.10"}"""
        }
        try {
            assertEquals("0.1.10", dailyUpdateCheck(file, "0.1.9", answer))
            assertEquals("0.1.10", dailyUpdateCheck(file, "0.1.9", answer))
            assertEquals(1, calls)
            assertNull(dailyUpdateCheck(file, "0.1.10", answer))
            assertEquals(1, calls)
            file.setLastModified(System.currentTimeMillis() - 25 * 60 * 60_000L)
            assertEquals("0.1.10", dailyUpdateCheck(file, "0.1.9") { throw IOException("offline") })
            assertNull(dailyUpdateCheck(file, "0.1.9") { """{"tag_name":"v0.1.9"}""" })
        } finally {
            dir.deleteRecursively()
        }
    }
}
