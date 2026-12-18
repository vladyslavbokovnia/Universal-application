package dev.omalauncher.widgets.lang

fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
