package com.akashic.shell

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executor

/** Keep trace contents and file paths out of both WebViews. Export only after a system picker. */
internal class TraceFiles(private val activity: Activity) {
    companion object { const val EXPORT = 12 }
    private var pending: File? = null

    private fun notice(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()

    fun show() {
        val directory = traceDirectory(activity)
        if (!directory.exists()) return notice("还没有本地回放记录")
        val files = directory.listFiles { file -> file.isFile && file.name.endsWith(".jsonl.gz") }
            ?.sortedByDescending { it.lastModified() } ?: return notice("无法读取回放目录")
        if (files.isEmpty()) return notice("还没有本地回放记录")
        val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
        val labels = files.map {
            date.format(Date(it.lastModified())) + " · " + Formatter.formatFileSize(activity, it.length())
        }.toTypedArray()
        AlertDialog.Builder(activity).setTitle("本地回放文件")
            .setItems(labels) { _, index -> options(files[index], labels[index]) }
            .setNegativeButton("关闭", null).show()
    }

    private fun options(file: File, label: String) {
        AlertDialog.Builder(activity).setTitle(label).setMessage("文件可能含私人消息和可见输入结果。请保存在可信位置。")
            .setPositiveButton("导出") { _, _ -> export(file) }
            .setNegativeButton("取消", null)
            .setNeutralButton("删除") { _, _ ->
                AlertDialog.Builder(activity).setTitle("永久删除这份本地记录？").setMessage(label)
                    .setNegativeButton("取消", null)
                    .setPositiveButton("删除") { _, _ ->
                        notice(if (file.delete()) "已删除本机记录" else "未能删除本机记录")
                    }.show()
            }.show()
    }

    private fun export(file: File) {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/gzip").putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            .putExtra(Intent.EXTRA_TITLE, "akashic-${file.name}")
        try {
            pending = file
            activity.startActivityForResult(intent, EXPORT)
        } catch (_: ActivityNotFoundException) {
            pending = null
            notice("设备上没有文件选择器")
        }
    }

    /** Copy just the file that the user selected, preserving the original on export failure. */
    fun save(uri: Uri, worker: Executor) {
        val file = pending ?: return notice("导出已中断，请重新选择文件")
        pending = null
        if (uri.scheme != "content") return notice("无法写入该位置")
        worker.execute {
            val message = try {
                val stream = activity.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("No output stream")
                stream.use { out -> file.inputStream().use { it.copyTo(out) } }
                "已导出回放文件"
            } catch (_: IOException) {
                "导出失败，原记录仍在手机上"
            } catch (_: SecurityException) {
                "目标位置不可写，请重新选择"
            }
            activity.runOnUiThread { notice(message) }
        }
    }
}
