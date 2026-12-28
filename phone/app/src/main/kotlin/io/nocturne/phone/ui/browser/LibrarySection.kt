package io.nocturne.phone.ui.browser

/**
 * What the Library tab shows. `persistedKey` is written to DataStore: do not
 * change existing values.
 */
enum class LibrarySection(val persistedKey: String, val label: String) {
    Albums("albums", "albums"),
    Artists("artists", "artists"),
    Genres("genres", "genres"),
    ;

    companion object {
        fun fromPersistedKey(key: String?): LibrarySection =
            entries.firstOrNull { it.persistedKey == key } ?: Albums
    }
}
