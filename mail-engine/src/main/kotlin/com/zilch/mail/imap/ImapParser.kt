package com.zilch.mail.imap

/**
 * ImapParser — Funciones puras para parsear respuestas IMAP4rev1.
 *
 * Extraídas del cliente para poder testearlas sin red.
 */
object ImapParser {

    /**
     * Extrae el valor de una cabecera concreta de un bloque de
     * cabeceras devuelto por BODY[HEADER.FIELDS (...)].
     *
     * @param headerBlock Texto de cabeceras (una por línea)
     * @param name Nombre de cabecera (case-insensitive)
     * @return Valor recortado, o null si no está presente
     */
    fun headerValue(headerBlock: String, name: String): String? {
        val lines = headerBlock.lines()
        var idx = 0
        while (idx < lines.size) {
            val line = lines[idx]
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().equals(name, ignoreCase = true)) {
                var value = line.substring(colon + 1).trim()
                // Unfold: continuation lines empezando por espacio/tab (RFC 5322)
                var next = idx + 1
                while (next < lines.size && (lines[next].startsWith(" ") || lines[next].startsWith("\t"))) {
                    value += " ${lines[next].trim()}"
                    next++
                }
                return value.trim()
            }
            idx++
        }
        return null
    }

    /**
     * Sanea una dirección de correo para mostrarla:
     * "Nombre Apellido <user@host>" → "user@host".
     */
    fun extractAddress(headerValue: String): String {
        val lt = headerValue.lastIndexOf('<')
        val gt = headerValue.lastIndexOf('>')
        return if (lt in 0 until gt) headerValue.substring(lt + 1, gt).trim()
        else headerValue.trim()
    }

    /**
     * Extrae el texto de un literal IMAP de una línea de respuesta.
     *
     * Línea típica: * 1 FETCH (UID 42 BODY[HEADER.FIELDS (FROM SUBJECT DATE)] {256}
     * El valor entre llaves es el tamaño del literal que sigue.
     *
     * @param line Línea FETCH
     * @return Tamaño del literal, o null si la línea no abre literal
     */
    fun literalSize(line: String): Int? {
        val open = line.lastIndexOf('{')
        val close = line.lastIndexOf('}')
        if (open < 0 || close <= open) return null
        return line.substring(open + 1, close).toIntOrNull()
    }

    /**
     * Extrae el UID de una línea de respuesta FETCH.
     *
     * @param line Línea "* n FETCH (UID 42 ...)"
     * @return UID, o null si no aparece
     */
    fun extractUid(line: String): String? {
        val match = Regex("""UID (\d+)""").find(line) ?: return null
        return match.groupValues[1]
    }

    /**
     * Extrae la lista de UIDs de una respuesta UID SEARCH.
     *
     * @param lines Líneas de respuesta (incluye la tagged)
     * @return UIDs en orden
     */
    fun parseSearchUids(lines: List<String>): List<String> {
        return lines
            .filter { it.startsWith("* SEARCH") }
            .flatMap { it.removePrefix("* SEARCH").trim().split(Regex("\\s+")) }
            .filter { it.isNotEmpty() }
    }
}
