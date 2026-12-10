package com.github.enerccio.renpy

import com.github.enerccio.renpy.sdk.RenpyReleases
import com.github.enerccio.renpy.sdk.RenpySdkLayout
import com.github.enerccio.renpy.sdk.RenpyVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class RenpyReleasesTest {
    private fun resource(name: String) = javaClass.getResource("/releases/$name")!!.readText()

    @Test
    fun indexKeepsVersionFoldersOnlyNewestFirst() {
        val versions = RenpyReleases.parseIndex(resource("dl-index.html")).map { it.text }
        assertEquals(listOf("8.10.0", "8.6.10", "8.6.2", "6.99.14.3", "4.0"), versions)
    }

    @Test
    fun versionsCompareNumerically() {
        assertTrue(RenpyVersion("8.10.0") > RenpyVersion("8.9.9"))
        assertTrue(RenpyVersion("8.6.2") > RenpyVersion("8.6"))
        assertEquals(0, RenpyVersion("8.6.0").compareTo(RenpyVersion("8.6")))
    }

    @Test
    fun sha256IsReadFromTheSha256SectionOnly() {
        val checksums = resource("checksums-8.6.2.txt")
        assertEquals(
            "a740bb9c3268ebf9d78ea5f121c63ea6bcdfd7bd4ff6e5b139b8a8dbc56b6e97",
            RenpyReleases.parseSha256(checksums, "renpy-8.6.2-sdk.zip"),
        )
        assertEquals(
            "cf715fcca66992c8dc5c2e2b485c39e60ea7c964b2fad19e8fe8cc3c5be4cffd",
            RenpyReleases.parseSha256(checksums, "renpy-8.6.2-sdkarm.tar.bz2"),
        )
        assertNull(RenpyReleases.parseSha256(checksums, "renpy-9.9.9-sdk.zip"))
    }

    @Test
    fun sha256OfFile() {
        val f = Files.createTempFile("renpy", ".txt")
        try {
            Files.writeString(f, "abc")
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", RenpyReleases.sha256(f))
        } finally {
            Files.delete(f)
        }
    }

    @Test
    fun sdkLayoutReadsVersion() {
        val home = Files.createTempDirectory("renpy-sdk")
        try {
            Files.writeString(home.resolve("renpy.py"), "")
            Files.createDirectories(home.resolve("renpy"))
            Files.writeString(home.resolve("renpy/vc_version.py"), "branch = 'fix'\nversion = '8.6.2.26112614'\n")
            assertTrue(RenpySdkLayout.isSdkHome(home))
            assertEquals("8.6.2.26112614", RenpySdkLayout.readFullVersion(home))
            assertEquals("8.6.2", RenpySdkLayout.shortVersion("8.6.2.26112614"))
        } finally {
            home.toFile().deleteRecursively()
        }
    }
}
