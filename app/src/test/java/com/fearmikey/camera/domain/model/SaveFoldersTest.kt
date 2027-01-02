package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SaveFoldersTest {

    private val trip = SaveFolder.of(SaveParent.PICTURES, "Trip")!!
    private val faces = SaveFolder.of(SaveParent.DCIM, "Faces")!!

    @Test
    fun everythingGoesToTheMainFolderByDefault() {
        MediaKind.entries.forEach { assertEquals(SaveFolder.CAMERA, UserPreferences().saveFolders.folderFor(it)) }
        val folders = SaveFolders(main = trip)
        MediaKind.entries.forEach { assertEquals(trip, folders.folderFor(it)) }
    }

    @Test
    fun aFolderStoredByAnOlderVersionStaysTheFolderOfEveryKind() {
        val folders = SaveFolders.fromStored("Pictures/Trip") { null }
        assertEquals(SaveFolders(main = trip), folders)
    }

    @Test
    fun onlyTheKindWithItsOwnFolderLeavesTheMainOne() {
        MediaKind.withOwnFolder.forEach { kind ->
            val folders = SaveFolders(trip, mapOf(kind to faces))
            MediaKind.entries.forEach { assertEquals(if (it == kind) faces else trip, folders.folderFor(it)) }
        }
    }

    @Test
    fun plainPhotosHaveNoFolderOfTheirOwn() {
        assertFalse(MediaKind.PHOTO in MediaKind.withOwnFolder)
        val folders = SaveFolders.fromStored("DCIM/Camera") { "DCIM/Faces" }
        assertEquals(SaveFolder.CAMERA, folders.folderFor(MediaKind.PHOTO))
        assertEquals(MediaKind.withOwnFolder.toSet(), folders.own.keys)
    }

    @Test
    fun anUnusableStoredFolderFollowsTheMainOne() {
        val stored = mapOf(
            MediaKind.PORTRAIT to "DCIM/Faces", MediaKind.NIGHT to "Music/Night",
            MediaKind.SCAN to "DCIM/", MediaKind.VIDEO to "DCIM/a/b",
        )
        assertEquals(mapOf(MediaKind.PORTRAIT to faces), SaveFolders.fromStored(null) { stored[it] }.own)
    }

    @Test
    fun aKindSetToTheMainFoldersPathKeepsItWhenTheMainFolderChanges() {
        val folders = SaveFolders(main = faces, own = mapOf(MediaKind.PORTRAIT to faces))
        assertEquals(faces, folders.copy(main = trip).folderFor(MediaKind.PORTRAIT))
    }

    @Test
    fun aFileInTheWayFallsBackToTheMainFolderThenToTheCameraFolder() {
        val folders = SaveFolders(trip, mapOf(MediaKind.PORTRAIT to faces))
        assertEquals(faces, folders.usableFolder(MediaKind.PORTRAIT) { false })
        assertEquals(trip, folders.usableFolder(MediaKind.PORTRAIT) { it == faces })
        assertEquals(SaveFolder.CAMERA, folders.usableFolder(MediaKind.PORTRAIT) { it == faces || it == trip })
        assertEquals(SaveFolder.CAMERA, folders.usableFolder(MediaKind.VIDEO) { it == trip })
    }

    @Test
    fun storageKeysAreUniqueAndNeverChange() {
        // Part of the stored preferences: a changed key would lose the user's folder.
        assertEquals(
            listOf("photo", "portrait", "night", "slow_motion", "time_lapse", "video", "panorama", "long_exposure", "scan"),
            MediaKind.entries.map { it.key },
        )
        assertTrue(MediaKind.entries.map { it.mode }.toSet().size == MediaKind.entries.size)
    }

    @Test
    fun theSettingsOfferThePresetsAndEachFolderInUseOnce() {
        assertEquals(SaveFolder.presets, SaveFolders().choices)
        val clips = SaveFolder.of(SaveParent.PICTURES, "Clips")!!
        val trip = SaveFolder.of(SaveParent.DCIM, "Trip")!!
        val folders = SaveFolders(trip, mapOf(MediaKind.VIDEO to clips, MediaKind.SLOW_MOTION to clips, MediaKind.NIGHT to SaveFolder.CAMERA))
        assertEquals(SaveFolder.presets + trip + clips, folders.choices)
    }
}
