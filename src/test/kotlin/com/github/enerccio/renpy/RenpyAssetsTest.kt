package com.github.enerccio.renpy

import com.github.enerccio.renpy.assets.RenpyAssets
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RenpyAssetsTest : BasePlatformTestCase() {
    fun testImagesDeclaredAndAutomatic() {
        myFixture.addFileToProject("game/script.rpy", "image eileen happy = \"eileen_happy.png\"\nimage bg dusk = Solid(\"#000\")\nlabel start:\n    return\n")
        myFixture.addFileToProject("game/images/eileen_happy.png", "x")
        myFixture.addFileToProject("game/images/bg room.png", "x")
        myFixture.addFileToProject("game/images/chars/Sylvie Smile.webp", "x")
        val images = RenpyAssets.images(project).map { "${it.name}|${it.where}|${it.file?.name}|${it.isDeclared}" }
        assertEquals(
            listOf(
                "bg dusk|script.rpy:2|null|true",
                "bg room|images/bg room.png|bg room.png|false",
                "eileen happy|script.rpy:1|eileen_happy.png|true",
                "eileen_happy|images/eileen_happy.png|eileen_happy.png|false",
                "sylvie smile|images/chars/Sylvie Smile.webp|Sylvie Smile.webp|false",
            ),
            images,
        )
    }

    /** As renpy/common/00audio.rpy: files under game/audio get `audio.<lowercased name>`, the first one keeping a name. */
    fun testAudioNamesAsRenpyGivesThem() {
        myFixture.addFileToProject("game/script.rpy", "label start:\n    return\n")
        myFixture.addFileToProject("game/audio/Theme.ogg", "x")
        myFixture.addFileToProject("game/audio/sfx/click.WAV", "x")
        myFixture.addFileToProject("game/audio/x/theme.opus", "x")
        myFixture.addFileToProject("game/audio/my song.mp3", "x")
        myFixture.addFileToProject("game/music/other.flac", "x")
        myFixture.addFileToProject("game/audio/notes.txt", "x")
        val audio = RenpyAssets.audio(project)
        assertEquals(
            listOf("audio/Theme.ogg=theme", "audio/my song.mp3=my song", "audio/sfx/click.WAV=click", "audio/x/theme.opus=null", "music/other.flac=null"),
            audio.map { "${it.path}=${it.audioName}" },
        )
        assertEquals(
            listOf("play music theme", "play music \"audio/my song.mp3\"", "play music \"music/other.flac\""),
            audio.filter { it.path in setOf("audio/Theme.ogg", "audio/my song.mp3", "music/other.flac") }.map { "play music " + RenpyAssets.audioReference(it) },
        )
    }
}
