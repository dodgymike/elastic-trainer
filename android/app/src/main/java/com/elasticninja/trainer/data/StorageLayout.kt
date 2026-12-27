package com.elasticninja.trainer.data

/**
 * Where everything lives under app storage (filesDir). Backup rules cannot use wildcards, so temp files and
 * quarantined copies get their own folders and never sit next to the data (D14).
 */
object StorageLayout {
    /** v1 programme bundle and user state, at the root. */
    const val BUNDLE_FILE = FileTrainerRepository.BUNDLE_FILE
    const val USER_FILE = FileTrainerRepository.USER_FILE
    /** The import journal, at the root (excluded from backup by name). */
    const val IMPORT_JOURNAL = FileTrainerRepository.IMPORT_JOURNAL
    /** Selection and per-programme progress files. */
    const val PROGRAMMES_DIR = "programmes"
    /** Temp files before their atomic rename (same volume, so the rename stays atomic). */
    const val TMP_DIR = "tmp"
    /** Corrupt files moved aside as <name>.corrupt-<epochMillis>, at most [AtomicFiles.MAX_QUARANTINED] per name. */
    const val QUARANTINE_DIR = "quarantine"
}
