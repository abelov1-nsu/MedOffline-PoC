package com.example.llama

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.FileOutputStream
import java.util.zip.GZIPInputStream

object ModelDatabase {
    private const val DB_NAME = "rag.db"

    /** Opens the bundled read-only RAG database, copying it out of assets on first run. */
    fun open(ctx: Context): SQLiteDatabase {
        val target = ctx.getDatabasePath(DB_NAME)
        if (!target.exists()) {
            target.parentFile?.mkdirs()
            val assetName = if (assetExists(ctx, "$DB_NAME.gz")) "$DB_NAME.gz" else DB_NAME
            ctx.assets.open(assetName).use { raw ->
                val stream = if (assetName.endsWith(".gz")) GZIPInputStream(raw) else raw
                FileOutputStream(target).use { out -> stream.copyTo(out) }
            }
        }
        return SQLiteDatabase.openDatabase(
            target.path, null, SQLiteDatabase.OPEN_READONLY
        )
    }

    private fun assetExists(ctx: Context, name: String): Boolean = try {
        ctx.assets.open(name).close(); true
    } catch (_: Exception) { false }
}