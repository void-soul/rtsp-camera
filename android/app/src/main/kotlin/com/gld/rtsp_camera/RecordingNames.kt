package com.gld.rtsp_camera

import android.app.AlertDialog
import android.content.Context
import android.widget.EditText
import java.io.File
import java.text.Normalizer

internal object RecordingNames {
    private val reserved = Regex("CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]", RegexOption.IGNORE_CASE)

    // One portable component, never a relative path. Leave space for segment suffixes.
    fun parse(value: Any?): String? {
        if (value !is String) return null
        val name = Normalizer.normalize(value.trim(), Normalizer.Form.NFC)
        if (name.codePointCount(0, name.length) !in 1..40 || name.startsWith('.') || name.endsWith('.') ||
            reserved.matches(name.substringBefore('.').trimEnd()) ||
            name.any { it.isISOControl() || it in "/\\:*?\"<>|" || it == '\uFFFD' } ||
            !Charsets.UTF_8.newEncoder().canEncode(name)) return null
        return name
    }

    fun filename(camera: String, number: Int) = camera + (if (number == 1) "" else "_$number") + ".mp4"

    fun reserve(root: File, match: String, camera: String, part: Int): File {
        require(parse(match) == match && parse(camera) == camera)
        val directory = File(root.canonicalFile, match)
        check(directory.canonicalFile == directory && (directory.mkdir() || directory.isDirectory))
        var number = part
        while (true) {
            val file = File(directory, filename(camera, number++))
            if (file.createNewFile()) return file
        }
    }
}

internal fun Context.editRecordingName(title: String, current: String, hint: String, save: (String) -> Unit) {
    val input = EditText(this).apply {
        setSingleLine()
        setText(current)
        setSelection(current.length)
        this.hint = hint
    }
    val dialog = AlertDialog.Builder(this).setTitle(title).setView(input)
        .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok, null).show()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val raw = input.text.toString()
        val name = if (raw.isBlank()) "" else RecordingNames.parse(raw)
        if (name == null) {
            input.error = tr("请输入有效文件名，最多 40 个字符", "Use a valid file name of up to 40 characters")
        } else {
            save(name)
            dialog.dismiss()
        }
    }
}
