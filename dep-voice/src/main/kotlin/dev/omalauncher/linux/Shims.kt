package dev.omalauncher.linux

object Proot {
    const val GUEST_HOME = "/root"
}

fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
