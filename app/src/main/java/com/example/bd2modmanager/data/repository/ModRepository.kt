package com.example.bd2modmanager.data.repository

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.chaquo.python.Python
import com.example.bd2modmanager.data.model.ModCacheInfo
import com.example.bd2modmanager.data.model.ModDetails
import com.example.bd2modmanager.data.model.ModFileListCacheEntry
import com.example.bd2modmanager.data.model.ModInfo
import com.example.bd2modmanager.data.model.ResolutionState
import com.example.bd2modmanager.service.ModdingService
import com.example.bd2modmanager.utils.ModEntryUtils
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipInputStream

class ModRepository(
    private val context: Context,
    private val characterRepository: CharacterRepository
) {

    companion object {
        // Bumped when the cached ModCacheInfo schema or resolution logic changes.
        const val MOD_CACHE_FILENAME = "mod_cache_v3.json"
        private const val MOD_FILELIST_CACHE_FILENAME = "mod_filelist_cache_v1.json"
        private const val CHARACTERS_JSON_FILENAME = "characters.json"
    }

    private fun shouldIgnoreModEntry(entryName: String?): Boolean {
        return ModEntryUtils.shouldIgnoreModEntry(entryName)
    }

    private val gson = Gson()

    private data class ScannedModCandidate(
        val uriString: String,
        val lastModified: Long,
        val name: String,
        val uri: Uri,
        val isDirectory: Boolean,
        val modDetails: ModDetails
    )

    suspend fun scanMods(dirUri: Uri): List<ModInfo> {
        return withContext(Dispatchers.IO) {
            val existingCache = loadModCache()
            val existingFileListCache = loadFileListCache()
            val newCache = mutableMapOf<String, ModCacheInfo>()
            val newFileListCache = mutableMapOf<String, ModFileListCacheEntry>()
            val tempModsList = mutableListOf<ModInfo>()
            val candidates = mutableListOf<ScannedModCandidate>()

            // Single ContentResolver query replaces DocumentFile.listFiles() + per-file queries.
            // DocumentFile does O(n*k) queries; this does O(1) regardless of file count.
            val treeDocId = DocumentsContract.getTreeDocumentId(dirUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(dirUri, treeDocId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )

            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val modifiedCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                while (cursor.moveToNext()) {
                    val documentId = cursor.getString(idCol) ?: continue
                    val displayName = cursor.getString(nameCol) ?: continue
                    val mimeType = cursor.getString(mimeCol) ?: ""
                    val lastModified = cursor.getLong(modifiedCol)

                    val isDirectory = mimeType == DocumentsContract.Document.MIME_TYPE_DIR
                    val isZip = displayName.endsWith(".zip", ignoreCase = true)
                    if (!isDirectory && !isZip) continue

                    val fileUri = DocumentsContract.buildDocumentUriUsingTree(dirUri, documentId)
                    val uriString = fileUri.toString()
                    val cachedFileList = existingFileListCache[uriString]
                    if (cachedFileList != null && cachedFileList.lastModified == lastModified) {
                        newFileListCache[uriString] = cachedFileList
                    }

                    val cachedInfo = existingCache[uriString]

                    if (cachedInfo != null && cachedInfo.lastModified == lastModified) {
                        newCache[uriString] = cachedInfo
                        tempModsList.add(
                            ModInfo(
                                name = cachedInfo.name,
                                character = cachedInfo.character,
                                costume = cachedInfo.costume,
                                type = cachedInfo.type,
                                isEnabled = false,
                                uri = fileUri,
                                targetHashedName = cachedInfo.targetHashedName,
                                isDirectory = cachedInfo.isDirectory,
                                resolutionState = cachedInfo.resolutionState,
                                targetHash = cachedInfo.targetHash,
                                resolvedFamilyKey = cachedInfo.resolvedFamilyKey,
                                unresolvedFiles = cachedInfo.unresolvedFiles,
                                errorReason = cachedInfo.errorReason,
                                alternativeHashes = cachedInfo.alternativeHashes
                            )
                        )
                    } else {
                        val modName = displayName.replace(Regex("\\.zip$", RegexOption.IGNORE_CASE), "")
                        val modDetails = if (cachedFileList != null && cachedFileList.lastModified == lastModified) {
                            ModDetails(cachedFileList.fileId, cachedFileList.fileNames)
                        } else {
                            val extracted = if (isDirectory) {
                                extractModDetailsFromDirectory(dirUri, fileUri)
                            } else {
                                extractModDetailsFromUri(fileUri)
                            }
                            newFileListCache[uriString] = ModFileListCacheEntry(
                                lastModified = lastModified,
                                name = modName,
                                isDirectory = isDirectory,
                                fileId = extracted.fileId,
                                fileNames = extracted.fileNames
                            )
                            extracted
                        }
                        candidates.add(
                            ScannedModCandidate(
                                uriString = uriString,
                                lastModified = lastModified,
                                name = modName,
                                uri = fileUri,
                                isDirectory = isDirectory,
                                modDetails = modDetails
                            )
                        )
                    }
                }
            }

            if (candidates.isNotEmpty()) {
                if (!Python.isStarted()) {
                    Python.start(com.chaquo.python.android.AndroidPlatform(context))
                }

                val batchPayload = JSONArray().apply {
                    candidates.forEachIndexed { index, candidate ->
                        put(JSONObject().apply {
                            put("id", index)
                            put("fileNames", JSONArray(candidate.modDetails.fileNames))
                        })
                    }
                }

                val prefs = context.getSharedPreferences("app_settings", android.content.Context.MODE_PRIVATE)
                val selectedQuality = prefs.getString("selected_quality", "HD") ?: "HD"

                val (batchSuccess, batchResults) = ModdingService.resolveModBatch(
                    batchPayload.toString(),
                    context.filesDir.absolutePath,
                    selectedQuality
                ) { }

                val resultsById = mutableMapOf<Int, JSONObject>()
                if (batchSuccess && batchResults != null) {
                    for (i in 0 until batchResults.length()) {
                        val item = batchResults.optJSONObject(i) ?: continue
                        val id = item.optInt("id", -1)
                        val result = item.optJSONObject("result") ?: continue
                        if (id >= 0) resultsById[id] = result
                    }
                }

                candidates.forEachIndexed { index, candidate ->
                    val resolvePayload = resultsById[index] ?: buildResolverFallback(candidate.modDetails.fileNames)
                    val resolutionState = parseResolutionState(resolvePayload)
                    val targetHash = resolvePayload.optNullableString("targetHash")
                    val resolvedFamilyKey = resolvePayload.optNullableString("resolvedFamilyKey")
                    val unresolvedFiles = jsonArrayToStringList(resolvePayload.optJSONArray("unresolvedFiles"))
                    val errorReason = resolvePayload.optNullableString("errorReason")
                    val alternativeHashes = jsonArrayToStringList(resolvePayload.optJSONArray("candidateHashes"))
                        .filter { it != targetHash }
                    val bestMatch = characterRepository.findBestMatch(candidate.modDetails.fileId, candidate.modDetails.fileNames)

                    val displayCharacter: String
                    val displayCostume: String
                    val displayType: String
                    when {
                        resolutionState == ResolutionState.INVALID -> {
                            displayCharacter = "Invalid Mod"
                            displayCostume = "Split Required"
                            displayType = "invalid"
                        }
                        resolutionState == ResolutionState.UNKNOWN -> {
                            displayCharacter = "Unknown"
                            displayCostume = "Unknown"
                            displayType = "unknown"
                        }
                        bestMatch != null -> {
                            displayCharacter = bestMatch.character
                            displayCostume = bestMatch.costume
                            displayType = bestMatch.type
                        }
                        else -> {
                            val fallbackType = inferFallbackType(resolvedFamilyKey, candidate.modDetails.fileNames)
                            val fallbackLabel = (resolvedFamilyKey ?: candidate.modDetails.fileId)?.uppercase()
                            displayCharacter = fallbackLabel ?: "Other"
                            displayCostume = if (fallbackLabel != null) "New / Unlisted" else "Other"
                            displayType = fallbackType
                        }
                    }

                    val resolvedHash = targetHash
                    val newCacheInfo = ModCacheInfo(
                        uriString = candidate.uriString,
                        lastModified = candidate.lastModified,
                        name = candidate.name,
                        character = displayCharacter,
                        costume = displayCostume,
                        type = displayType,
                        targetHashedName = resolvedHash,
                        isDirectory = candidate.isDirectory,
                        resolutionState = resolutionState,
                        targetHash = resolvedHash,
                        resolvedFamilyKey = resolvedFamilyKey,
                        unresolvedFiles = unresolvedFiles,
                        errorReason = errorReason,
                        alternativeHashes = alternativeHashes
                    )
                    newCache[candidate.uriString] = newCacheInfo

                    tempModsList.add(
                        ModInfo(
                            name = candidate.name,
                            character = displayCharacter,
                            costume = displayCostume,
                            type = displayType,
                            isEnabled = false,
                            uri = candidate.uri,
                            targetHashedName = resolvedHash,
                            isDirectory = candidate.isDirectory,
                            resolutionState = resolutionState,
                            targetHash = resolvedHash,
                            resolvedFamilyKey = resolvedFamilyKey,
                            unresolvedFiles = unresolvedFiles,
                            errorReason = errorReason,
                            alternativeHashes = alternativeHashes
                        )
                    )
                }
            }

            saveModCache(newCache)
            saveFileListCache(newFileListCache)
            tempModsList.sortedBy { it.name }
        }
    }

    private fun getModCacheFile(): File {
        return File(context.filesDir, MOD_CACHE_FILENAME)
    }

    private fun getFileListCacheFile(): File {
        return File(context.filesDir, MOD_FILELIST_CACHE_FILENAME)
    }

    private fun loadFileListCache(): Map<String, ModFileListCacheEntry> {
        val cacheFile = getFileListCacheFile()
        if (!cacheFile.exists()) return emptyMap()
        return try {
            val json = cacheFile.readText()
            val type = object : TypeToken<Map<String, ModFileListCacheEntry>>() {}.type
            gson.fromJson(json, type) ?: emptyMap()
        } catch (e: Exception) {
            e.printStackTrace()
            emptyMap()
        }
    }

    private fun saveFileListCache(cache: Map<String, ModFileListCacheEntry>) {
        try {
            val cacheFile = getFileListCacheFile()
            cacheFile.writeText(gson.toJson(cache))
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun JSONObject.optNullableString(key: String): String? {
        if (isNull(key)) return null
        return optString(key).ifBlank { null }
    }

    private fun loadModCache(): Map<String, ModCacheInfo> {
        val cacheFile = getModCacheFile()
        if (!cacheFile.exists()) return emptyMap()

        val charactersFile = File(context.filesDir, CHARACTERS_JSON_FILENAME)
        if (charactersFile.exists() && charactersFile.lastModified() > cacheFile.lastModified()) {
            return emptyMap()
        }

        // If the catalog index was rebuilt (game update), cached resolutions are stale.
        val indexFile = context.filesDir.listFiles { file ->
            file.name.startsWith("catalog_index_") && file.name.endsWith(".json")
        }?.maxByOrNull { it.lastModified() }
        if (indexFile != null && indexFile.lastModified() > cacheFile.lastModified()) {
            return emptyMap()
        }

        return try {
            val json = cacheFile.readText()
            val type = object : TypeToken<Map<String, ModCacheInfo>>() {}.type
            gson.fromJson(json, type) ?: emptyMap()
        } catch (e: Exception) {
            e.printStackTrace()
            emptyMap()
        }
    }

    private fun saveModCache(cache: Map<String, ModCacheInfo>) {
        try {
            val cacheFile = getModCacheFile()
            val json = gson.toJson(cache)
            cacheFile.writeText(json)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun extractModDetailsFromUri(zipUri: Uri): ModDetails {
        val fileNames = mutableListOf<String>()
        var fileId: String? = null
        try {
            context.contentResolver.openInputStream(zipUri)?.use {
                ZipInputStream(it).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && !shouldIgnoreModEntry(entry.name)) {
                            fileNames.add(entry.name)
                            if (fileId == null) fileId = characterRepository.extractFileId(entry.name)
                        }
                        entry = zis.nextEntry
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return ModDetails(fileId, fileNames)
    }

    private fun extractModDetailsFromDirectory(treeUri: Uri, dirUri: Uri): ModDetails {
        val fileNames = mutableListOf<String>()
        var fileId: String? = null
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )

        fun collectRecursive(currentDirUri: Uri, relativePrefix: String, depth: Int) {
            if (depth > 5) return
            try {
                val docId = DocumentsContract.getDocumentId(currentDirUri)
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
                context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    while (cursor.moveToNext()) {
                        val childDocId = cursor.getString(idCol) ?: continue
                        val entryName = cursor.getString(nameCol) ?: continue
                        val mimeType = cursor.getString(mimeCol) ?: ""
                        val relativePath = if (relativePrefix.isEmpty()) entryName else "$relativePrefix/$entryName"
                        val isDir = mimeType == DocumentsContract.Document.MIME_TYPE_DIR
                        if (isDir) {
                            if (shouldIgnoreModEntry("$relativePath/placeholder")) continue
                            val childDirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childDocId)
                            collectRecursive(childDirUri, relativePath, depth + 1)
                        } else {
                            if (shouldIgnoreModEntry(relativePath)) continue
                            fileNames.add(relativePath)
                            if (fileId == null) {
                                fileId = characterRepository.extractFileId(entryName)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        collectRecursive(dirUri, "", 0)
        return ModDetails(fileId, fileNames)
    }

    private fun buildResolverFallback(fileNames: List<String>): JSONObject {
        return JSONObject().apply {
            put("resolutionState", ResolutionState.UNKNOWN.name)
            put("errorReason", "Resolver failed")
            put("unresolvedFiles", JSONArray(fileNames))
        }
    }

    private fun parseResolutionState(payload: JSONObject): ResolutionState {
        return try {
            ResolutionState.valueOf(payload.optString("resolutionState", ResolutionState.UNKNOWN.name))
        } catch (_: Exception) {
            ResolutionState.UNKNOWN
        }
    }

    private fun inferFallbackType(resolvedFamilyKey: String?, fileNames: List<String>): String {
        val hasCutsceneKey = resolvedFamilyKey?.contains("cutscene", ignoreCase = true) == true
        val hasCutsceneFile = fileNames.any { it.contains("cutscene", ignoreCase = true) }
        if (hasCutsceneKey || hasCutsceneFile) return "cutscene"

        val family = resolvedFamilyKey?.lowercase() ?: ""
        if (family.startsWith("char") ||
            family.startsWith("npc") ||
            family.startsWith("illust_") ||
            family.startsWith("specialillust")
        ) {
            return "idle"
        }
        return "misc"
    }

    private fun jsonArrayToStringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val item = if (array.isNull(i)) "" else array.optString(i)
                if (item.isNotBlank()) add(item)
            }
        }
    }
}
