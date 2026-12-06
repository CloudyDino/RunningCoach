package com.runningcoach

// Java's UTF-8 encoder replaces unpaired UTF-16 surrogates with '?'; Wasm otherwise uses U+FFFD.
internal fun desktopCompatibleUtf8(text: String): ByteArray =
    buildString {
        var index = 0
        while (index < text.length) {
            val char = text[index]
            when {
                char.code in 0xD800..0xDBFF && index + 1 < text.length && text[index + 1].code in 0xDC00..0xDFFF -> {
                    append(char)
                    append(text[++index])
                }
                char.code in 0xD800..0xDFFF -> append('?')
                else -> append(char)
            }
            index++
        }
    }.encodeToByteArray()
