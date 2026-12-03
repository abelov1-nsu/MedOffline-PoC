package com.example.llama

import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import com.arm.aichat.gguf.GgufMetadata
import com.arm.aichat.gguf.GgufMetadataReader
import com.google.android.material.floatingactionbutton.FloatingActionButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID

class MainActivity : AppCompatActivity() {

    // Views
    private lateinit var modelInfoHeader: View
    private lateinit var modelInfoLabel: TextView
    private lateinit var messagesRv: RecyclerView
    private lateinit var userInputEt: EditText
    private lateinit var userActionFab: FloatingActionButton

    // Model-info state
    private var ggufMetadataText: String = ""

    // Engine
    private lateinit var engine: InferenceEngine
    private var generationJob: Job? = null

    // RAG database
    private lateinit var db: SQLiteDatabase

    // Conversation
    private var isModelReady = false
    private val messages = mutableListOf<Message>()
    private val lastAssistantMsg = StringBuilder()
    private val messageAdapter = MessageAdapter(messages)

    // System prompt (Russian, includes <think> suppression + no-repetition instruction)
    private val systemPrompt = """
        Ты — полезный ИИ-помощник. Отвечай на русском языке.

        ПРАВИЛА:
        1. Если ниже предоставлены справочные материалы, используй их для ответа.
           Не упоминай, что материалы были предоставлены.
        2. Не повторяй одну и ту же фразу или предложение дважды.
           Если чувствуешь, что начинаешь повторяться, перефразируй или заверши ответ.
        3. Не выводи теги <think> или </think>. Думай молча, выдавай только финальный ответ.
    """.trimIndent()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        onBackPressedDispatcher.addCallback { Log.w(TAG, "Ignore back press for simplicity") }

        ggufMetadataText = savedInstanceState?.getString(KEY_GGUF_TEXT).orEmpty()

        modelInfoHeader = findViewById(R.id.model_info_header)
        modelInfoLabel  = findViewById(R.id.model_info_label)
        modelInfoHeader.setOnClickListener { showModelInfoDialog() }

        messagesRv = findViewById(R.id.messages)
        messagesRv.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        messagesRv.adapter = messageAdapter
        userInputEt = findViewById(R.id.user_input)
        userActionFab = findViewById(R.id.fab)

        // RAG DB (cheap — open lazily off the main thread since it may copy an asset)
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                db = ModelDatabase.open(applicationContext)
                debugDumpDb()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to open RAG DB", e)
            }
        }

        // Engine
        lifecycleScope.launch(Dispatchers.Default) {
            engine = AiChat.getInferenceEngine(applicationContext)
        }

        userActionFab.setOnClickListener {
            if (isModelReady) handleUserInput() else getContent.launch(arrayOf("*/*"))
        }
    }

    private val getContent = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        Log.i(TAG, "Selected file uri:\n $uri")
        uri?.let { handleSelectedModel(it) }
    }

    private fun showModelInfoDialog() {
        val body = if (ggufMetadataText.isBlank()) {
            "Модель не загружена, нажмите кнопку для выбора .gguf файла."
        } else {
            ggufMetadataText
        }

        val padding = (16 * resources.displayMetrics.density).toInt()
        val scroll = ScrollView(this).apply { setPadding(padding, padding, padding, padding) }
        val text = TextView(this).apply {
            this.text = body
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
        }
        scroll.addView(text)

        AlertDialog.Builder(this)
            .setTitle("Model info")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun handleSelectedModel(uri: Uri) {
        userActionFab.isEnabled = false
        userInputEt.hint = "Parsing GGUF..."

        ggufMetadataText = "Parsing metadata from selected file\n$uri"
        modelInfoLabel.text = "Model info — parsing…"

        lifecycleScope.launch(Dispatchers.IO) {
            Log.i(TAG, "Parsing GGUF metadata...")
            contentResolver.openInputStream(uri)?.use {
                GgufMetadataReader.create().readStructuredMetadata(it)
            }?.let { metadata ->
                Log.i(TAG, "GGUF parsed: \n$metadata")

                ggufMetadataText = metadata.toString()
                val modelName = metadata.filename() + FILE_EXTENSION_GGUF

                withContext(Dispatchers.Main) {
                    modelInfoLabel.text = "Model info — $modelName"
                }

                contentResolver.openInputStream(uri)?.use { input ->
                    ensureModelFile(modelName, input)
                }?.let { modelFile ->
                    loadModel(modelName, modelFile)

                    // Set system prompt once, after model is loaded, before any user turn
                    try {
                        engine.setSystemPrompt(systemPrompt)
                    } catch (e: Exception) {
                        Log.w(TAG, "setSystemPrompt failed; falling back to prepending", e)
                    }

                    withContext(Dispatchers.Main) {
                        isModelReady = true
                        userInputEt.hint = "Напишите ваш медицинский запрос"
                        userInputEt.isEnabled = true
                        userActionFab.setImageResource(R.drawable.outline_send_24)
                        userActionFab.isEnabled = true
                    }
                }
            }
        }
    }

    private suspend fun ensureModelFile(modelName: String, input: InputStream) =
        withContext(Dispatchers.IO) {
            File(ensureModelsDirectory(), modelName).also { file ->
                if (!file.exists()) {
                    Log.i(TAG, "Start copying file to $modelName")
                    withContext(Dispatchers.Main) { userInputEt.hint = "Copying file..." }
                    FileOutputStream(file).use { input.copyTo(it) }
                    Log.i(TAG, "Finished copying file to $modelName")
                } else {
                    Log.i(TAG, "File already exists $modelName")
                }
            }
        }

    private suspend fun loadModel(modelName: String, modelFile: File) =
        withContext(Dispatchers.IO) {
            Log.i(TAG, "Loading model $modelName")
            withContext(Dispatchers.Main) { userInputEt.hint = "Loading model..." }
            engine.loadModel(modelFile.path)
        }

    /**
     * Intercept → FTS search → augment prompt → generate → filter <think> → prepend citations.
     * Streaming is intentionally disabled: <think> filtering needs the full text.
     */
    private fun handleUserInput() {
        val userMsg = userInputEt.text.toString().trim()
        if (userMsg.isEmpty()) {
            Toast.makeText(this, "Input message is empty!", Toast.LENGTH_SHORT).show()
            return
        }

        userInputEt.text = null
        userInputEt.isEnabled = false
        userActionFab.isEnabled = false

        // Show original user message — invisibility preserved
        messages.add(Message(UUID.randomUUID().toString(), userMsg, true))
        messageAdapter.notifyItemInserted(messages.size - 1)

        generationJob = lifecycleScope.launch(Dispatchers.Default) {
            // 1. Retrieve
            val hits: List<RagHelper.Hit> = if (::db.isInitialized) {
                withContext(Dispatchers.IO) {
                    try { RagHelper.search(db, userMsg) }
                    catch (e: Exception) { Log.e(TAG, "search failed", e); emptyList() }
                }
            } else emptyList()

            // 2. Augment
            val augmented = RagHelper.buildAugmentedPrompt(userMsg, hits)
            Log.d(TAG, "PROMPT (${augmented.length} chars):\n$augmented")

            // 3. Generate (no UI updates during streaming)
            val sb = StringBuilder()
            try {
                engine.sendUserPrompt(augmented)
                    .onCompletion {
                        val raw = sb.toString()
                        Log.d(TAG, "RAW MODEL (${raw.length} chars): ${raw.take(500)}…")
                        Log.d(TAG, "RAW contains <think>: ${raw.contains("<think")}")

                        // 4. Filter <think>
                        val clean = RagHelper.stripThinkTags(raw)
                        Log.d(TAG, "CLEAN MODEL (${clean.length} chars): ${clean.take(500)}…")

                        // 5. Citations banner
                        val banner = RagHelper.citationBanner(hits)
                        val finalText = if (banner != null) "$banner\n\n$clean" else clean
                        Log.d(TAG, "FINAL (${finalText.length} chars)")

                        withContext(Dispatchers.Main) {
                            messages.add(Message(UUID.randomUUID().toString(), finalText, false))
                            messageAdapter.notifyItemInserted(messages.size - 1)
                            messagesRv.scrollToPosition(messages.size - 1)
                            userInputEt.isEnabled = true
                            userActionFab.isEnabled = true
                        }
                    }
                    .collect { token -> sb.append(token) }
            } catch (e: Exception) {
                Log.e(TAG, "generation failed", e)
                withContext(Dispatchers.Main) {
                    messages.add(Message(
                        UUID.randomUUID().toString(),
                        "Ошибка генерации: ${e.message}",
                        false
                    ))
                    messageAdapter.notifyItemInserted(messages.size - 1)
                    userInputEt.isEnabled = true
                    userActionFab.isEnabled = true
                }
            }
        }
    }

    /** One-shot DB sanity dump, debug builds only. */
    private fun debugDumpDb() {
        if (!BuildConfig.DEBUG) return
        try {
            db.rawQuery("SELECT COUNT(*) FROM chunks", null).use { c ->
                if (c.moveToFirst()) Log.d(TAG, "DB: chunks=${c.getInt(0)}")
            }
            db.rawQuery("SELECT COUNT(*) FROM chunks_fts", null).use { c ->
                if (c.moveToFirst()) Log.d(TAG, "DB: chunks_fts=${c.getInt(0)}")
            }
            db.rawQuery(
                "SELECT doc_id, doc_title, COUNT(*) FROM chunks GROUP BY doc_id", null
            ).use { c ->
                while (c.moveToNext()) {
                    Log.d(TAG, "DB: doc=${c.getString(0)} title=${c.getString(1)} chunks=${c.getInt(2)}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "DB dump failed", e)
        }
    }

    private fun ensureModelsDirectory() =
        File(filesDir, DIRECTORY_MODELS).also {
            if (it.exists() && !it.isDirectory) { it.delete() }
            if (!it.exists()) { it.mkdir() }
        }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_GGUF_TEXT, ggufMetadataText)
    }

    override fun onStop() {
        generationJob?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        if (::engine.isInitialized) engine.destroy()
        if (::db.isInitialized) db.close()
        super.onDestroy()
    }

    companion object {
        private val TAG = MainActivity::class.java.simpleName
        private const val DIRECTORY_MODELS = "models"
        private const val FILE_EXTENSION_GGUF = ".gguf"
        private const val KEY_GGUF_TEXT = "gguf_metadata"
    }
}

fun GgufMetadata.filename() = when {
    basic.name != null -> {
        basic.name?.let { name ->
            basic.sizeLabel?.let { size -> "$name-$size" } ?: name
        }
    }
    architecture?.architecture != null -> {
        architecture?.architecture?.let { arch ->
            basic.uuid?.let { uuid -> "$arch-$uuid" }
                ?: "$arch-${System.currentTimeMillis()}"
        }
    }
    else -> "model-${System.currentTimeMillis().toHexString()}"
}