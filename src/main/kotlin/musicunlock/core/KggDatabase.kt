package musicunlock.core

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 未在默认或已配置路径中找到酷狗数据库时抛出。 */
class KggDatabaseNotFoundException(message: String) : IllegalStateException(message)

/** 数据库页头有效但主密钥不匹配时抛出（通常意味着酷狗版本更新了数据库主密钥）。 */
class KggMasterKeyMismatchException(
    val dbPath: String,
    message: String = "数据库密钥已更新，无法使用旧密钥解锁，请联系仓库作者或填入已知的新密钥",
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** 数据库读取成功，但未收录目标歌曲的密钥记录时抛出。 */
class KggKeyNotFoundException(
    val audioHash: String,
    val dbPath: String,
    message: String = "在数据库 ${File(dbPath).name} 中未找到曲目密钥 ($audioHash)，请先用酷狗客户端播放或重新下载该歌曲后再试",
) : IllegalStateException(message)

/** 保存新数据库主密钥到环境变量的结果。 */
data class MasterKeySaveResult(
    val normalizedHex: String,
    val persistedToOsEnv: Boolean,
    val keyCount: Int?,
)

/**
 * 酷狗 `KGMusicV3.db` 自动探测、页级 AES-128-CBC 解密与 `ekey` 查询。
 *
 * 注意：不写死任何本机用户名路径，优先读取用户设置或常见系统目录；
 * 若未找到则交由上层 UI/CLI 提示用户手动选择 `.db` 文件。
 */
object KggDatabase {

    const val MASTER_KEY_ENV = "KGG_DB_MASTER_KEY"

    private const val PAGE_SIZE = 1024
    private const val DB_KEY_MAGIC = 0x546C4173
    private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    private val DEFAULT_MASTER_KEY = byteArrayOf(
        0x1D, 0x61, 0x31, 0x45, 0xB2.toByte(), 0x47, 0xBF.toByte(), 0x7F,
        0x3D, 0x18, 0x96.toByte(), 0x72, 0x14, 0x4F, 0xE4.toByte(), 0xBF.toByte(),
    )

    @Volatile
    var runtimeMasterKeyHex: String? = null

    private data class CacheEntry(
        val signature: String,
        val keys: Map<String, String>,
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val loadLock = Any()

    /**
     * 按“已配置路径 -> 环境变量 -> 常见默认路径”的顺序探测可用的 `.db` 文件。
     * 找不到时返回 null，不写死任何特定用户目录。
     */
    fun resolveDbFile(
        configuredPath: String? = null,
        envProvider: (String) -> String? = System::getenv,
        homeProvider: () -> String? = { System.getProperty("user.home") },
        osNameProvider: () -> String? = { System.getProperty("os.name") },
        workingDir: File = File("."),
    ): File? {
        val candidates = buildList {
            configuredPath?.trim()?.takeIf(String::isNotEmpty)?.let { add(File(it)) }
            envProvider("KUGOU_DB_PATH")?.trim()?.takeIf(String::isNotEmpty)?.let { add(File(it)) }
            addAll(normalCandidateFiles(envProvider, homeProvider, osNameProvider, workingDir))
        }
        return candidates.firstOrNull { isReadableDbFile(it) }
    }

    /** 列出当前系统下酷狗数据库常见的默认安装/数据路径（仅作自动探测用）。 */
    fun normalCandidateFiles(
        envProvider: (String) -> String? = System::getenv,
        homeProvider: () -> String? = { System.getProperty("user.home") },
        osNameProvider: () -> String? = { System.getProperty("os.name") },
        workingDir: File = File("."),
    ): List<File> {
        val out = LinkedHashSet<File>()
        val os = osNameProvider().orEmpty().lowercase(Locale.ROOT)
        val home = homeProvider()?.takeIf(String::isNotBlank)?.let(::File)

        if (os.contains("win")) {
            envProvider("APPDATA")?.takeIf(String::isNotBlank)?.let { appData ->
                out += File(appData, "KuGou8/KGMusicV3.db")
                out += File(appData, "KuGou/KGMusicV3.db")
            }
            envProvider("LOCALAPPDATA")?.takeIf(String::isNotBlank)?.let { localAppData ->
                out += File(localAppData, "KuGou8/KGMusicV3.db")
                out += File(localAppData, "KuGou/KGMusicV3.db")
            }
            if (home != null) {
                out += File(home, "AppData/Roaming/KuGou8/KGMusicV3.db")
                out += File(home, "AppData/Roaming/KuGou/KGMusicV3.db")
                out += File(home, "AppData/Local/KuGou8/KGMusicV3.db")
                out += File(home, "AppData/Local/KuGou/KGMusicV3.db")
            }
        } else if (os.contains("mac")) {
            if (home != null) {
                out += File(home, "Library/Containers/com.kugou.mac/Data/Library/Application Support/KuGou/KGMusicV3.db")
                out += File(home, "Library/Application Support/KuGou/KGMusicV3.db")
                out += File(home, "Library/Application Support/KuGou8/KGMusicV3.db")
            }
        } else {
            if (home != null) {
                out += File(home, ".config/KuGou8/KGMusicV3.db")
                out += File(home, ".config/KuGou/KGMusicV3.db")
            }
        }

        out += File(workingDir, "KGMusicV3.db")
        out += File(workingDir, "tools/KGMusicV3.db")
        return out.toList()
    }

    /** 判断文件是否为可读的非空 `.db` 文件。 */
    fun isReadableDbFile(file: File): Boolean =
        file.isFile &&
            file.canRead() &&
            file.length() > 0L &&
            file.extension.equals("db", ignoreCase = true)

    /** 校验用户手动选择的 `.db` 文件是否可正常解密并包含 `ShareFileItems` 表，返回密钥条数。 */
    fun validateAndCount(dbFile: File): Int {
        require(dbFile.isFile) { "数据库文件不存在：${dbFile.absolutePath}" }
        require(dbFile.extension.equals("db", ignoreCase = true)) { "请选择后缀为 .db 的酷狗数据库文件" }
        return loadKeyMap(dbFile).size
    }

    /** 根据 `audioHash` 查找对应的 `EncryptionKey`（即 `ekey`）。 */
    fun lookupEkey(audioHash: String, dbFile: File): String {
        val map = loadKeyMap(dbFile)
        return map[audioHash] ?: map[audioHash.lowercase(Locale.ROOT)] ?: throw KggKeyNotFoundException(
            audioHash = audioHash,
            dbPath = dbFile.absolutePath,
        )
    }

    /** 读取并缓存指定数据库文件中的 `EncryptionKeyId -> EncryptionKey` 映射。 */
    fun loadKeyMap(dbFile: File): Map<String, String> {
        if (!isReadableDbFile(dbFile)) {
            throw KggDatabaseNotFoundException("酷狗数据库无效或不可读：${dbFile.absolutePath}")
        }
        val canonical = runCatching { dbFile.canonicalPath }.getOrElse { dbFile.absolutePath }
        val signature = "${dbFile.length()}:${dbFile.lastModified()}"
        val cached = cache[canonical]
        if (cached != null && cached.signature == signature) {
            return cached.keys
        }

        return synchronized(loadLock) {
            val doubleChecked = cache[canonical]
            if (doubleChecked != null && doubleChecked.signature == signature) {
                doubleChecked.keys
            } else {
                val raw = Files.readAllBytes(dbFile.toPath())
                val decrypted = decryptDatabaseBytes(raw, dbFile.absolutePath)
                val keys = readShareFileItems(decrypted)
                cache[canonical] = CacheEntry(signature, keys)
                keys
            }
        }
    }

    /** 规范化并校验 16 字节（32 位十六进制）数据库主密钥。 */
    fun normalizeMasterKeyHex(input: String): String {
        val cleaned = input.trim()
            .replace("0x", "", ignoreCase = true)
            .replace(Regex("[\\s,:-]+"), "")
        require(cleaned.length == 32 && cleaned.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            "密钥格式无效：请输入 32 位十六进制字符串（16 字节）"
        }
        return cleaned.lowercase(Locale.ROOT)
    }

    /**
     * 校验新主密钥能否解锁目标数据库（若提供），然后应用到当前进程环境变量
     * 并持久化写入用户环境变量 `KGG_DB_MASTER_KEY`（Windows 下通过 `setx`）。
     */
    fun applyAndPersistMasterKey(
        rawInput: String,
        dbFile: File? = null,
        persistToOsEnv: Boolean = true,
    ): MasterKeySaveResult {
        val normalized = normalizeMasterKeyHex(rawInput)
        val keyBytes = decodeHex(normalized)
        val keyCount = dbFile?.let { file ->
            if (!isReadableDbFile(file)) {
                throw KggDatabaseNotFoundException("酷狗数据库无效或不可读：${file.absolutePath}")
            }
            val raw = Files.readAllBytes(file.toPath())
            val decrypted = try {
                decryptDatabaseBytes(raw, file.absolutePath, listOf(keyBytes))
            } catch (e: KggMasterKeyMismatchException) {
                throw IllegalArgumentException("填入的新密钥仍无法解锁该数据库，请确认输入是否正确", e)
            }
            readShareFileItems(decrypted).size
        }

        runtimeMasterKeyHex = normalized
        System.setProperty(MASTER_KEY_ENV, normalized)
        clearCache()

        val persisted = if (persistToOsEnv) persistEnvVar(MASTER_KEY_ENV, normalized) else false
        return MasterKeySaveResult(
            normalizedHex = normalized,
            persistedToOsEnv = persisted,
            keyCount = keyCount,
        )
    }

    internal fun clearCache() {
        cache.clear()
    }

    /** 在内存中将加密的 `KGMusicV3.db` 还原为标准 SQLite 字节数组。 */
    internal fun decryptDatabaseBytes(
        raw: ByteArray,
        dbPath: String = "KGMusicV3.db",
        candidates: List<ByteArray> = masterKeyCandidates(),
    ): ByteArray {
        if (isPlainSqlite(raw)) return raw
        if (raw.isEmpty() || raw.size % PAGE_SIZE != 0) {
            throw IllegalArgumentException("酷狗数据库格式无效：文件大小 (${raw.size}) 不是 1024 字节页的整数倍")
        }

        val pages = raw.size / PAGE_SIZE
        val out = raw.copyOf()
        val chosenMaster = chooseMasterKeyAndDecryptPage1(out, dbPath, candidates)
        for (pageNo in 2..pages) {
            val offset = (pageNo - 1) * PAGE_SIZE
            val page = out.copyOfRange(offset, offset + PAGE_SIZE)
            val plain = aesCbcDecrypt(page, derivePageKey(pageNo, chosenMaster), derivePageIv(pageNo))
            System.arraycopy(plain, 0, out, offset, PAGE_SIZE)
        }
        return out
    }

    private fun chooseMasterKeyAndDecryptPage1(
        buffer: ByteArray,
        dbPath: String,
        candidates: List<ByteArray>,
    ): ByteArray {
        val page1 = buffer.copyOfRange(0, PAGE_SIZE)
        if (!isValidPage1Header(page1)) {
            throw IllegalArgumentException("无法识别该 .db 文件：不是有效的酷狗加密数据库（页头校验失败）")
        }
        val expectedHdr = page1.copyOfRange(0x10, 0x18)
        var lastError: Exception? = null
        for (master in candidates) {
            try {
                val trial = page1.copyOf()
                System.arraycopy(trial, 0x08, trial, 0x10, 8)
                val encryptedBody = trial.copyOfRange(0x10, PAGE_SIZE)
                val plainBody = aesCbcDecrypt(encryptedBody, derivePageKey(1, master), derivePageIv(1))
                if (plainBody.copyOfRange(0, 8).contentEquals(expectedHdr)) {
                    System.arraycopy(SQLITE_HEADER, 0, buffer, 0, SQLITE_HEADER.size)
                    System.arraycopy(plainBody, 0, buffer, 0x10, plainBody.size)
                    return master
                }
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw KggMasterKeyMismatchException(dbPath = dbPath, cause = lastError)
    }

    private fun masterKeyCandidates(): List<ByteArray> = buildList {
        listOfNotNull(
            runtimeMasterKeyHex,
            System.getProperty(MASTER_KEY_ENV),
            System.getenv(MASTER_KEY_ENV),
        ).forEach { raw ->
            runCatching { decodeHex(normalizeMasterKeyHex(raw)) }.getOrNull()?.let { add(it) }
        }
        add(DEFAULT_MASTER_KEY)
    }

    private fun persistEnvVar(name: String, value: String): Boolean {
        val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
        if (!os.contains("win")) return false
        return runCatching {
            val process = ProcessBuilder("setx", name, value)
                .redirectErrorStream(true)
                .start()
            process.inputStream.bufferedReader().readText()
            process.waitFor() == 0
        }.getOrDefault(false)
    }

    private fun isPlainSqlite(data: ByteArray): Boolean {
        if (data.size < SQLITE_HEADER.size) return false
        for (i in SQLITE_HEADER.indices) {
            if (data[i] != SQLITE_HEADER[i]) return false
        }
        return true
    }

    internal fun isValidPage1Header(page1: ByteArray): Boolean {
        if (page1.size < 0x18) return false
        val o10 = readUInt32LE(page1, 0x10)
        val o14 = readUInt32LE(page1, 0x14)
        val v6 = ((o10 and 0xFFL) shl 8) or ((o10 and 0xFF00L) shl 16)
        return o14 == 0x20204000L && v6 in 0x200L..0x10000L && ((v6 - 1L) and v6) == 0L
    }

    private fun derivePageKey(pageNo: Int, masterKey: ByteArray): ByteArray {
        val buf = ByteArray(24)
        System.arraycopy(masterKey, 0, buf, 0, 16)
        writeUInt32LE(buf, 16, pageNo.toLong() and 0xFFFFFFFFL)
        writeUInt32LE(buf, 20, DB_KEY_MAGIC.toLong() and 0xFFFFFFFFL)
        return MessageDigest.getInstance("MD5").digest(buf)
    }

    private fun derivePageIv(pageNo: Int): ByteArray {
        val iv = ByteArray(16)
        var seed = (pageNo.toLong() + 1L) and 0xFFFFFFFFL
        for (i in 0 until 16 step 4) {
            seed = nextPageIv(seed)
            writeUInt32LE(iv, i, seed)
        }
        return MessageDigest.getInstance("MD5").digest(iv)
    }

    private fun nextPageIv(seed: Long): Long {
        val left = (seed * 0x9EF4L) and 0xFFFFFFFFL
        val right = ((seed / 0xCE26L) * 0x7FFFFF07L) and 0xFFFFFFFFL
        val value = (left - right) and 0xFFFFFFFFL
        return if ((value and 0x80000000L) == 0L) value else (value + 0x7FFFFF07L) and 0xFFFFFFFFL
    }

    private fun aesCbcDecrypt(cipherBytes: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(cipherBytes)
    }

    private fun readShareFileItems(sqliteBytes: ByteArray): Map<String, String> {
        val tempFile = Files.createTempFile("musicunlock-kgdb-", ".sqlite").toFile()
        try {
            Files.write(tempFile.toPath(), sqliteBytes)
            val url = "jdbc:sqlite:${tempFile.absolutePath}"
            DriverManager.getConnection(url).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeQuery(
                        """
                        SELECT EncryptionKeyId, EncryptionKey
                        FROM ShareFileItems
                        WHERE EncryptionKeyId IS NOT NULL AND EncryptionKeyId != ''
                          AND EncryptionKey   IS NOT NULL AND EncryptionKey   != ''
                        """.trimIndent(),
                    ).use { rs ->
                        val result = HashMap<String, String>()
                        while (rs.next()) {
                            val id = rs.getString(1) ?: continue
                            val key = rs.getString(2) ?: continue
                            result[id] = key
                            result.putIfAbsent(id.lowercase(Locale.ROOT), key)
                        }
                        return result
                    }
                }
            }
        } catch (e: Exception) {
            throw IllegalArgumentException("读取酷狗数据库 ShareFileItems 失败：${e.message ?: e}", e)
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    private fun decodeHex(hex: String): ByteArray {
        require(hex.length % 2 == 0)
        return ByteArray(hex.length / 2) { idx ->
            hex.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
        }
    }

    private fun readUInt32LE(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFFL) or
            ((b[off + 1].toLong() and 0xFFL) shl 8) or
            ((b[off + 2].toLong() and 0xFFL) shl 16) or
            ((b[off + 3].toLong() and 0xFFL) shl 24)

    private fun writeUInt32LE(b: ByteArray, off: Int, value: Long) {
        b[off] = (value and 0xFFL).toByte()
        b[off + 1] = ((value ushr 8) and 0xFFL).toByte()
        b[off + 2] = ((value ushr 16) and 0xFFL).toByte()
        b[off + 3] = ((value ushr 24) and 0xFFL).toByte()
    }
}
