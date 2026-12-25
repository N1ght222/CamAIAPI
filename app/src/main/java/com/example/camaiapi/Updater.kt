package com.example.camaiapi

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/** Обновление приложения из релизов GitHub, которые создаёт ActionBuild. */
object Updater {

    private fun toast(activity: AppCompatActivity, message: String) =
        activity.runOnUiThread { Toast.makeText(activity, message, Toast.LENGTH_LONG).show() }

    fun check(activity: AppCompatActivity, manual: Boolean) {
        // адрес репозитория записывает сборка (см. build.yml)
        val repo = try {
            activity.assets.open("repo.txt").bufferedReader().use { it.readText().trim() }
        } catch (e: Exception) {
            if (manual) toast(activity, "Эта сборка не знает, откуда обновляться")
            return
        }
        thread {
            try {
                val connection = URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                connection.connectTimeout = 15_000
                connection.readTimeout = 15_000
                val release = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                val build = release.getString("tag_name").substringAfterLast('-').toLong()
                val current = PackageInfoCompat.getLongVersionCode(
                    activity.packageManager.getPackageInfo(activity.packageName, 0)
                )
                val assets = release.getJSONArray("assets")
                var link: String? = null
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    if (asset.getString("name").endsWith(".apk")) link = asset.getString("browser_download_url")
                }
                val url = link
                if (build > current && url != null) {
                    activity.runOnUiThread {
                        if (!activity.isFinishing) {
                            AlertDialog.Builder(activity)
                                .setTitle("Доступна сборка $build")
                                .setMessage("Сейчас установлена $current")
                                .setPositiveButton("Обновить") { _, _ -> download(activity, url) }
                                .setNegativeButton("Позже", null)
                                .show()
                        }
                    }
                } else if (manual) {
                    toast(activity, "Установлена последняя сборка ($current)")
                }
            } catch (e: Exception) {
                if (manual) toast(activity, "Не удалось проверить обновления: ${e.message}")
            }
        }
    }

    private fun download(activity: AppCompatActivity, url: String) {
        val dialog = AlertDialog.Builder(activity).setTitle("Обновление").setMessage("Скачиваю…").setCancelable(false).show()
        thread {
            try {
                val file = File(activity.cacheDir, "update/caa.apk")
                file.parentFile?.mkdirs()
                val connection = URL(url).openConnection() as HttpURLConnection
                val total = connection.contentLengthLong
                connection.inputStream.use { input ->
                    file.outputStream().use { out ->
                        val buffer = ByteArray(1 shl 18)
                        var done = 0L
                        var shown = -1L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            done += n
                            val percent = if (total > 0) done * 100 / total else 0L
                            if (percent != shown) {
                                shown = percent
                                activity.runOnUiThread { dialog.setMessage("Скачиваю… $percent%") }
                            }
                        }
                    }
                }
                activity.runOnUiThread {
                    dialog.dismiss()
                    install(activity, file)
                }
            } catch (e: Exception) {
                activity.runOnUiThread { dialog.dismiss() }
                toast(activity, "Не скачалось: ${e.message}")
            }
        }
    }

    private fun install(activity: AppCompatActivity, file: File) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            activity.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            )
            toast(activity, "Разреши установку, потом снова нажми «Проверить обновления»")
            return
        }
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", file)
        activity.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
