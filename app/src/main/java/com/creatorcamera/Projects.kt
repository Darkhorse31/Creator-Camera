package com.creatorcamera

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class Project(val id: String, val name: String) {
    val folder: String
        get() = if (id == "library") "Movies/Creator Camera/" else
            "Movies/Creator Camera/${name.replace(Regex("[^a-zA-Z0-9 _-]"), "_").take(36).trim()}-$id/"
}

internal data class Clip(val uri: Uri, val name: String, val bytes: Long, val duration: Long)

internal class Projects(private val context: Context) {
    private val prefs = context.getSharedPreferences("studio_projects", Context.MODE_PRIVATE)
    private val legacy = Project("library", "Previous takes")

    fun list(): List<Project> {
        val entries = JSONArray(prefs.getString("projects", "[]"))
        return (0 until entries.length()).map {
            val entry = entries.getJSONObject(it)
            Project(entry.getString("id"), entry.getString("name"))
        } + legacy
    }

    fun current(): Project? = list().firstOrNull { it.id == prefs.getString("active", null) }

    fun select(project: Project) {
        prefs.edit().putString("active", project.id).apply()
    }

    fun create(name: String): Project {
        val project = Project(UUID.randomUUID().toString().take(8), name.trim().take(48))
        val entries = JSONArray(prefs.getString("projects", "[]"))
        entries.put(JSONObject().put("id", project.id).put("name", project.name))
        prefs.edit().putString("projects", entries.toString()).putString("active", project.id).apply()
        return project
    }

    fun clips(project: Project): List<Clip> {
        val media = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val columns = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE, MediaStore.Video.Media.DURATION)
        return context.contentResolver.query(media, columns,
            "${MediaStore.Video.Media.RELATIVE_PATH} = ? AND ${MediaStore.Video.Media.OWNER_PACKAGE_NAME} = ? AND ${MediaStore.Video.Media.IS_PENDING} = 0",
            arrayOf(project.folder, context.packageName), "${MediaStore.Video.Media._ID} DESC")?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1) ?: continue
                    val bytes = cursor.getLong(2)
                    if (bytes > 0) add(Clip(ContentUris.withAppendedId(media, cursor.getLong(0)),
                        name, bytes, cursor.getLong(3)))
                }
            }
        }.orEmpty()
    }
}
