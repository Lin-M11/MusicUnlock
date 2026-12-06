package musicunlock.core

import musicunlock.settings.SettingsStore
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * 酷狗 KGG (mode 5) 格式解码器。
 *
 * 容器布局：
 *   0x00..0x10  16 字节魔数 (KGM_HEADER / VPR_HEADER)
 *   0x10..0x14  headerLen (uint32 LE，通常为 1024)
 *   0x14..0x18  mode (uint32 LE，须为 5)
 *   0x44..0x48  audioHashLen (uint32 LE)
 *   0x48..      audioHash (ASCII，用于在 KGMusicV3.db 的 ShareFileItems 表查询 EncryptionKey)
 *   0x68..0x6C  可选扩展名长度 (uint32 LE)
 *   0x6C..      可选扩展名提示 (如 "flac" / "mp3" / "ogg")
 *   headerLen.. 使用 QMC2 (Map / RC4) 加密的音频正文
 */
class KggDecoder(
    private val keyLookup: (String) -> String = ::lookupFromConfiguredOrDefaultDb,
) : MusicDecoder {

    private data class KggHeader(
        val headerLen: Int,
        val audioHash: String,
        val extHint: String?,
    )

    override fun decode(data: ByteArray, fileName: String): MusicResult {
        val header = parseHeader(data)
        val ekey = keyLookup(header.audioHash)
        val cipher = buildCipher(ekey)
        val audio = data.copyOfRange(header.headerLen, data.size)
        cipher.decrypt(audio, 0)
        val ext = AudioSniffer.sniff(audio, header.extHint)
        return MusicResult(audio, ext)
    }

    override fun outputExtension(data: ByteArray, fileName: String): String {
        val header = parseHeader(data)
        if (!header.extHint.isNullOrBlank()) {
            return header.extHint
        }
        val ekey = keyLookup(header.audioHash)
        val cipher = buildCipher(ekey)
        val end = minOf(data.size, header.headerLen + PROBE_BYTES)
        val prefix = data.copyOfRange(header.headerLen, end)
        cipher.decrypt(prefix, 0)
        return AudioSniffer.sniff(prefix, null)
    }

    private fun parseHeader(data: ByteArray): KggHeader {
        if (data.size < MIN_HEADER_SIZE) {
            throw IllegalArgumentException("KGG: 文件过小 (${data.size} 字节)")
        }
        val isKgm = startsWith(data, KgmDecoder.KGM_HEADER)
        val isVpr = startsWith(data, KgmDecoder.VPR_HEADER)
        if (!isKgm && !isVpr) {
            throw IllegalArgumentException("KGG: 文件头魔数不匹配，不是有效的酷狗 KGG 文件")
        }

        val headerLenLong = readUInt32LE(data, 0x10)
        if (headerLenLong < MIN_HEADER_SIZE || headerLenLong >= data.size) {
            throw IllegalArgumentException("KGG: 无效的头部长度 $headerLenLong")
        }
        val headerLen = headerLenLong.toInt()

        val mode = readUInt32LE(data, 0x14)
        if (mode != SUPPORTED_MODE) {
            throw IllegalArgumentException("KGG: 不支持的加密模式 mode=$mode（仅支持 mode=5）")
        }

        val hashLenLong = readUInt32LE(data, 0x44)
        if (hashLenLong <= 0 || hashLenLong > 256 || 0x48 + hashLenLong > headerLen) {
            throw IllegalArgumentException("KGG: 无效的 audioHash 长度 $hashLenLong")
        }
        val hashLen = hashLenLong.toInt()
        val audioHash = String(data, 0x48, hashLen, StandardCharsets.US_ASCII).trim()
        if (audioHash.isEmpty()) {
            throw IllegalArgumentException("KGG: audioHash 为空")
        }

        val extHint = readExtHint(data, headerLen)
        return KggHeader(headerLen = headerLen, audioHash = audioHash, extHint = extHint)
    }

    private fun readExtHint(data: ByteArray, headerLen: Int): String? {
        if (0x6C > headerLen) return null
        val extLen = readUInt32LE(data, 0x68)
        if (extLen !in 1..16 || 0x6C + extLen > headerLen) return null
        val candidate = String(data, 0x6C, extLen.toInt(), StandardCharsets.US_ASCII)
            .trim()
            .lowercase(Locale.ROOT)
        return candidate.takeIf { it.isNotEmpty() && it.all(Char::isLetterOrDigit) }
    }

    private fun buildCipher(ekey: String): QmcCipher.StreamCipher {
        val raw = ekey.trim().toByteArray(StandardCharsets.ISO_8859_1)
        val key = QmcKey.deriveKey(raw)
        if (key.isEmpty()) {
            throw IllegalArgumentException("KGG: ekey 解密失败，密钥为空")
        }
        return if (key.size > 300) {
            QmcCipher.RC4Cipher(key)
        } else {
            QmcCipher.MapCipher(key)
        }
    }

    private fun startsWith(data: ByteArray, prefix: IntArray): Boolean {
        if (data.size < prefix.size) return false
        for (i in prefix.indices) {
            if ((data[i].toInt() and 0xFF) != prefix[i]) return false
        }
        return true
    }

    private fun readUInt32LE(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFFL) or
            ((b[off + 1].toLong() and 0xFFL) shl 8) or
            ((b[off + 2].toLong() and 0xFFL) shl 16) or
            ((b[off + 3].toLong() and 0xFFL) shl 24)

    companion object : MusicDecoder {
        private const val MIN_HEADER_SIZE = 0x4C
        private const val SUPPORTED_MODE = 5L
        private const val PROBE_BYTES = 64

        private val defaultDecoder = KggDecoder()

        override fun decode(data: ByteArray, fileName: String): MusicResult =
            defaultDecoder.decode(data, fileName)

        override fun outputExtension(data: ByteArray, fileName: String): String =
            defaultDecoder.outputExtension(data, fileName)

        /** 临时覆盖本进程/CLI 使用的酷狗数据库路径（为空时回落到 SettingsStore 与默认路径）。 */
        @Volatile
        var overrideDbPath: String? = null

        fun lookupFromConfiguredOrDefaultDb(audioHash: String): String {
            val configured = overrideDbPath?.takeIf { it.isNotBlank() }
                ?: runCatching { SettingsStore.load().kugouDbPath }.getOrNull()
            val dbFile: File = KggDatabase.resolveDbFile(configured)
                ?: throw KggDatabaseNotFoundException(
                    "未在常见路径检测到酷狗数据库 (KGMusicV3.db)，请手动选择 .db 文件",
                )
            return KggDatabase.lookupEkey(audioHash, dbFile)
        }
    }
}
