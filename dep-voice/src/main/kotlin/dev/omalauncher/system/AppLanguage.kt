package dev.omalauncher.system

object AppLanguage {
    fun short(language: String): String = if (language == "in") "id" else language.lowercase()
}
