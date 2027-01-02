package com.fearmikey.camera.domain.model

/** Shared folders Android lets an app save both photos and videos in without a permission. */
enum class SaveParent(val directory: String) {
    DCIM("DCIM"), PICTURES("Pictures")
}

/**
 * A folder new photos and videos can go to (Settings > General > Save folder), one level below
 * DCIM or Pictures; [SaveFolders] says which one each kind uses. Astro sessions and Night test
 * data keep folders of their own.
 *
 * Only [of] and [fromStored] make one, so its name is always one that MediaStore takes unchanged.
 * Stored as [relativePath] (string key save_folder).
 */
@ConsistentCopyVisibility
data class SaveFolder private constructor(val parent: SaveParent, val name: String) {

    /** MediaStore's RELATIVE_PATH, also how the settings show the folder. */
    val relativePath: String get() = "${parent.directory}/$name"

    /** Neither of the two folders offered by name. */
    val isCustom: Boolean get() = this !in presets

    /** Why a folder name can't be used. */
    enum class NameProblem { EMPTY, SLASH, DOT, CHARACTER, TOO_LONG }

    companion object {
        /** Android's file systems take 255 bytes; this many characters fit in any script. */
        const val MAX_NAME_LENGTH = 64

        val CAMERA = SaveFolder(SaveParent.DCIM, "Camera")
        val ASPICIO = SaveFolder(SaveParent.PICTURES, "Aspicio")
        val DEFAULT = CAMERA
        val presets = listOf(CAMERA, ASPICIO)

        /** What is wrong with the typed [name] (spaces around it don't count), or null. */
        fun problem(name: String): NameProblem? {
            val trimmed = name.trim()
            return when {
                trimmed.isEmpty() -> NameProblem.EMPTY
                trimmed.any { it == '/' || it == '\\' } -> NameProblem.SLASH
                // Also "." and ".."; a leading dot hides the folder, a trailing one is dropped on some file systems.
                trimmed.startsWith('.') || trimmed.endsWith('.') -> NameProblem.DOT
                trimmed.any { it in "\"*:<>?|" || it.isISOControl() } -> NameProblem.CHARACTER
                trimmed.length > MAX_NAME_LENGTH -> NameProblem.TOO_LONG
                else -> null
            }
        }

        /**
         * The folder [name] in [parent], or null when the name can't be used. Shared storage ignores
         * case, so "camera" in DCIM is the folder that is already there.
         */
        fun of(parent: SaveParent, name: String): SaveFolder? {
            if (problem(name) != null) return null
            val folder = SaveFolder(parent, name.trim())
            return presets.firstOrNull { it.relativePath.equals(folder.relativePath, ignoreCase = true) } ?: folder
        }

        /** The stored folder; [DEFAULT] when nothing (or nothing usable) is stored. */
        fun fromStored(stored: String?): SaveFolder = parse(stored) ?: DEFAULT

        /** The folder with this [relativePath], or null when nothing (or nothing usable) is stored. */
        fun parse(stored: String?): SaveFolder? {
            val parent = SaveParent.entries.firstOrNull { it.directory == stored?.substringBefore('/') } ?: return null
            return of(parent, stored.orEmpty().substringAfter('/', ""))
        }
    }
}

/**
 * What a new file is, as far as its folder goes. The capture code says which one it saves
 * (MediaSaver has no default), so a new save path has to choose.
 * [key] is the suffix of the preference that stores the type's own folder (save_folder_portrait...).
 */
enum class MediaKind(val key: String) {
    /** Everything taken in Photo mode except Night shots: single, HDR, burst, RAW, Zoom Enhance; also photos taken during a video. */
    PHOTO("photo"),
    /** Portrait photos and the originals kept with them. */
    PORTRAIT("portrait"),
    /** Night mode, and Photo mode shots that Auto Night took over. */
    NIGHT("night"),
    SLOW_MOTION("slow_motion"),
    TIME_LAPSE("time_lapse"),
    VIDEO("video"),
    PANORAMA("panorama"),
    LONG_EXPOSURE("long_exposure"),
    SCAN("scan");

    /** The mode the kind is named after. */
    val mode: CameraMode
        get() = when (this) {
            PHOTO -> CameraMode.PHOTO
            PORTRAIT -> CameraMode.PORTRAIT
            NIGHT -> CameraMode.NIGHT_SIGHT
            SLOW_MOTION -> CameraMode.SLOW_MO
            TIME_LAPSE -> CameraMode.TIME_LAPSE
            VIDEO -> CameraMode.VIDEO
            PANORAMA -> CameraMode.PANORAMA
            LONG_EXPOSURE -> CameraMode.LONG_EXPOSURE
            SCAN -> CameraMode.SCAN
        }

    companion object {
        /** Kinds that can have a folder of their own; plain photos always go to the main one. */
        val withOwnFolder = entries - PHOTO
    }
}

/** The [main] save folder and the kinds that have their [own]; all others go to [main]. All are on the same [storage]. */
data class SaveFolders(
    val main: SaveFolder = SaveFolder.DEFAULT,
    val own: Map<MediaKind, SaveFolder> = emptyMap(),
    val storage: SaveStorage = SaveStorage.PHONE,
) {
    fun folderFor(kind: MediaKind): SaveFolder = own[kind] ?: main

    /** What the settings offer: the two presets, then the folders of the user's own that are in use. */
    val choices: List<SaveFolder> get() = (SaveFolder.presets + main + own.values).distinct()

    /**
     * The folder a new [kind] file is saved in. Where a plain file [isBlocked]s the chosen folder's
     * place, the main folder is used, then DCIM/Camera.
     */
    fun usableFolder(kind: MediaKind, isBlocked: (SaveFolder) -> Boolean): SaveFolder =
        listOf(folderFor(kind), main).firstOrNull { !isBlocked(it) } ?: SaveFolder.DEFAULT

    companion object {
        /** [storedFor]: the stored folder of a kind. Missing or unusable ones follow the main folder. */
        fun fromStored(main: String?, storage: String? = null, storedFor: (MediaKind) -> String?): SaveFolders = SaveFolders(
            main = SaveFolder.fromStored(main),
            own = MediaKind.withOwnFolder.mapNotNull { kind -> SaveFolder.parse(storedFor(kind))?.let { kind to it } }.toMap(),
            storage = SaveStorage.fromStored(storage),
        )
    }
}
