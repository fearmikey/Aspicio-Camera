package com.fearmikey.camera.domain.model

/** Where the save folders are (Settings > General > Save to). Persisted by name (string key save_storage). */
enum class SaveStorage {
    PHONE, SD_CARD;

    companion object {
        fun fromStored(stored: String?): SaveStorage = entries.firstOrNull { it.name == stored } ?: PHONE
    }
}

/**
 * The SD card in the phone (SdCards reads it). [volume]: its MediaStore volume name. [fileSystem]:
 * as in the mount table ("vfat", "exfat"), null when that can't be read.
 */
data class SdCard(val volume: String, val writable: Boolean, val freeBytes: Long, val fileSystem: String?) {

    /**
     * The size at which a video on this card has to stop. FAT32 ends every file at 4 GB, a full card
     * ends it anywhere, and a video cut off like that has no index and can't be played.
     */
    val videoSizeLimit: Long
        get() = (freeBytes - RESERVED_BYTES).coerceIn(1, if (fileSystem in LARGE_FILE_SYSTEMS) Long.MAX_VALUE else FAT32_VIDEO_LIMIT)

    companion object {
        /** Less free space than this counts as a full card: room for the largest RAW photo or a few seconds of 4K. */
        const val MIN_FREE_BYTES = 100_000_000L

        /** What a video leaves free, for its index and the files around it. */
        const val RESERVED_BYTES = 50_000_000L

        /** 4 GB less room for the video's index, which is written last. */
        const val FAT32_VIDEO_LIMIT = 4_000_000_000L
        private val LARGE_FILE_SYSTEMS = setOf("exfat", "sdfat", "texfat", "ext4", "f2fs", "ntfs", "ntfs3")
    }
}

/** Why a file goes to the phone although the SD card is chosen; the viewfinder says so. */
enum class CardProblem { MISSING, READ_ONLY, FULL, FAILED }

/** Where one new file goes: the [card], or the phone (null), because of a [problem] or by choice. */
data class SaveTarget(val card: SdCard?, val problem: CardProblem? = null) {
    companion object {
        fun choose(storage: SaveStorage, card: SdCard?): SaveTarget = when {
            storage == SaveStorage.PHONE -> SaveTarget(null)
            card == null -> SaveTarget(null, CardProblem.MISSING)
            !card.writable -> SaveTarget(null, CardProblem.READ_ONLY)
            card.freeBytes < SdCard.MIN_FREE_BYTES -> SaveTarget(null, CardProblem.FULL)
            else -> SaveTarget(card)
        }

        /**
         * Runs [write] for [first]; when that is the card and fails, once more for the phone.
         * Null when the phone fails too. [onProblem] hears why a file misses the card, once it is
         * safe on the phone.
         */
        fun <T : Any> write(first: SaveTarget, onProblem: (CardProblem) -> Unit, write: (SdCard?) -> T?): T? {
            if (first.card != null) write(first.card)?.let { return it }
            val problem = if (first.card != null) CardProblem.FAILED else first.problem
            return write(null)?.also { if (problem != null) onProblem(problem) }
        }
    }
}

/** The mount table (/proc/self/mountinfo) read for one card. */
object MountTable {
    /** File system of the volume whose mount point ends in [volumeId] (e.g. 8946-1900), not counting FUSE views of it. */
    fun fileSystemOf(volumeId: String, mountInfo: Sequence<String>): String? = mountInfo.firstNotNullOfOrNull { line ->
        // "36 35 98:0 /root /mount/point options optional... - fstype source options"
        val mountPoint = line.split(' ').getOrNull(4) ?: return@firstNotNullOfOrNull null
        val type = line.substringAfter(" - ", "").substringBefore(' ')
        type.takeIf { it.isNotEmpty() && it != "fuse" && it != "sdcardfs" && mountPoint.substringAfterLast('/').equals(volumeId, ignoreCase = true) }
    }
}
