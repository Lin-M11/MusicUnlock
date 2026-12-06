package musicunlock

import musicunlock.core.Formats
import musicunlock.core.KggDatabase
import musicunlock.core.KggDatabaseNotFoundException
import musicunlock.core.KggDecoder
import musicunlock.core.KggKeyNotFoundException
import musicunlock.core.KggMasterKeyMismatchException
import musicunlock.core.KgmDecoder
import musicunlock.settings.SettingsRepository
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.sql.DriverManager
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class KggDecoderTest {

    private fun load(name: String): ByteArray {
        val stream = checkNotNull(javaClass.getResourceAsStream("/testdata/$name")) { "missing $name" }
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val len = input.read(buf)
                if (len <= 0) break
                out.write(buf, 0, len)
            }
            return out.toByteArray()
        }
    }

    @Test
    fun kggFormatIsRegisteredAsEncrypted() {
        assertTrue(Formats.isSupported("track.kgg"))
        assertTrue(Formats.isSupported("TRACK.KGG"))
        assertTrue(Formats.isEncryptedExtension("kgg"))
        assertSame(KggDecoder, Formats.get("track.kgg"))
    }

    @Test
    fun kggDecoderDecryptsRc4AndMapContainers() {
        val cases = listOf("mflac_rc4", "mflac_map")
        for (name in cases) {
            val ekey = String(load("${name}_key_raw.bin"), StandardCharsets.US_ASCII)
            val encryptedBody = load("${name}_raw.bin")
            val expected = load("${name}_target.bin")
            val audioHash = "35788e612a8a4e8625ede0a0001ea418"
            val kggFile = buildKggContainer(audioHash, "flac", encryptedBody)

            val decoder = KggDecoder { hash ->
                assertEquals(audioHash, hash)
                ekey
            }
            val result = decoder.decode(kggFile, "$name.kgg")
            assertEquals("flac", result.ext)
            assertEquals("flac", decoder.outputExtension(kggFile, "$name.kgg"))
            assertContentEquals(expected, result.data, "KGG decode mismatch for $name")
        }
    }

    @Test
    fun encryptedKugouDbCanBeDecryptedAndQueriedEndToEnd() {
        val dir = Files.createTempDirectory("musicunlock-kgg-db-test").toFile()
        try {
            val plainSqlite = dir.resolve("plain.sqlite")
            val encryptedDb = dir.resolve("KGMusicV3.db")
            val audioHash = "0123456789abcdef0123456789abcdef"
            val ekey = String(load("mflac_rc4_key_raw.bin"), StandardCharsets.US_ASCII)

            DriverManager.getConnection("jdbc:sqlite:${plainSqlite.absolutePath}").use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("PRAGMA page_size = 1024")
                    stmt.execute("CREATE TABLE ShareFileItems (EncryptionKeyId TEXT, EncryptionKey TEXT)")
                    stmt.execute("INSERT INTO ShareFileItems VALUES ('$audioHash', '$ekey')")
                }
            }

            val rawSqlite = Files.readAllBytes(plainSqlite.toPath())
            val encryptedBytes = encryptKugouDb(rawSqlite)
            Files.write(encryptedDb.toPath(), encryptedBytes)

            KggDatabase.clearCache()
            assertEquals(1, KggDatabase.validateAndCount(encryptedDb))
            assertEquals(ekey, KggDatabase.lookupEkey(audioHash, encryptedDb))

            assertFailsWith<KggKeyNotFoundException> {
                KggDatabase.lookupEkey("missing_hash", encryptedDb)
            }

            val kggBytes = buildKggContainer(audioHash, "flac", load("mflac_rc4_raw.bin"))
            val decoder = KggDecoder { hash -> KggDatabase.lookupEkey(hash, encryptedDb) }
            assertContentEquals(load("mflac_rc4_target.bin"), decoder.decode(kggBytes, "song.kgg").data)
        } finally {
            KggDatabase.clearCache()
            dir.deleteRecursively()
        }
    }

    @Test
    fun dbResolverRespectsDynamicNormalPathsAndMissingFallback() {
        val dir = Files.createTempDirectory("musicunlock-kgg-resolve-test").toFile()
        try {
            val fakeAppData = dir.resolve("Roaming")
            val kugouDir = fakeAppData.resolve("KuGou8").apply { mkdirs() }
            val defaultDb = kugouDir.resolve("KGMusicV3.db").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val manualDb = dir.resolve("custom.db").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            val nonDb = dir.resolve("wrong.txt").apply { writeBytes(byteArrayOf(7, 8, 9)) }

            val foundDefault = KggDatabase.resolveDbFile(
                configuredPath = null,
                envProvider = { key -> if (key == "APPDATA") fakeAppData.absolutePath else null },
                homeProvider = { dir.absolutePath },
                osNameProvider = { "Windows 11" },
                workingDir = dir,
            )
            assertEquals(defaultDb.absolutePath, foundDefault?.absolutePath)

            val foundManual = KggDatabase.resolveDbFile(
                configuredPath = manualDb.absolutePath,
                envProvider = { key -> if (key == "APPDATA") fakeAppData.absolutePath else null },
                homeProvider = { dir.absolutePath },
                osNameProvider = { "Windows 11" },
                workingDir = dir,
            )
            assertEquals(manualDb.absolutePath, foundManual?.absolutePath)

            // Non-.db extension must not be accepted
            assertFailsWith<IllegalArgumentException> {
                KggDatabase.validateAndCount(nonDb)
            }

            // Missing in all normal paths returns null (triggers UI popup)
            val missing = KggDatabase.resolveDbFile(
                configuredPath = null,
                envProvider = { null },
                homeProvider = { dir.resolve("empty-home").absolutePath },
                osNameProvider = { "Windows 11" },
                workingDir = dir.resolve("empty-cwd"),
            )
            assertNull(missing)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun missingDbRaisesDedicatedException() {
        assertFailsWith<KggDatabaseNotFoundException> {
            val missing = File("Z:/non-existent-dir-musicunlock/missing.db")
            KggDatabase.loadKeyMap(missing)
        }
    }

    @Test
    fun settingsPersistKugouDbPath() {
        val dir = Files.createTempDirectory("musicunlock-kgg-settings").toFile()
        try {
            val repo = SettingsRepository(dir.resolve("config"))
            assertNull(repo.load().kugouDbPath)
            repo.update { it.copy(kugouDbPath = "  C:/Custom/MyKuGou.db  ") }
            val reloaded = SettingsRepository(dir.resolve("config")).load()
            assertEquals("C:/Custom/MyKuGou.db", reloaded.kugouDbPath)
            val reset = repo.reset()
            assertNull(reset.kugouDbPath)
            assertNotNull(reset.outputDir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rotatedMasterKeyThrowsMismatchAndCanBeUpdated() {
        val dir = Files.createTempDirectory("musicunlock-kgg-masterkey-test").toFile()
        val prevRuntimeKey = KggDatabase.runtimeMasterKeyHex
        val prevProp = System.getProperty(KggDatabase.MASTER_KEY_ENV)
        try {
            val plainSqlite = dir.resolve("plain.sqlite")
            val rotatedDb = dir.resolve("KGMusicV3.db")
            val audioHash = "fedcba9876543210fedcba9876543210"
            val ekey = String(load("mflac_rc4_key_raw.bin"), StandardCharsets.US_ASCII)

            DriverManager.getConnection("jdbc:sqlite:${plainSqlite.absolutePath}").use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("PRAGMA page_size = 1024")
                    stmt.execute("CREATE TABLE ShareFileItems (EncryptionKeyId TEXT, EncryptionKey TEXT)")
                    stmt.execute("INSERT INTO ShareFileItems VALUES ('$audioHash', '$ekey')")
                }
            }

            val rotatedKey = ByteArray(16) { (it + 0x10).toByte() }
            val rotatedHexWithSpaces = rotatedKey.joinToString(" ") { "%02X".format(it) }
            val rotatedHexNormalized = rotatedKey.joinToString("") { "%02x".format(it) }
            Files.write(rotatedDb.toPath(), encryptKugouDb(Files.readAllBytes(plainSqlite.toPath()), rotatedKey))

            KggDatabase.runtimeMasterKeyHex = null
            System.clearProperty(KggDatabase.MASTER_KEY_ENV)
            KggDatabase.clearCache()

            val ex = assertFailsWith<KggMasterKeyMismatchException> {
                KggDatabase.loadKeyMap(rotatedDb)
            }
            assertEquals("数据库密钥已更新，无法使用旧密钥解锁，请联系仓库作者或填入已知的新密钥", ex.message)

            // Reject malformed or wrong 32-hex key
            assertFailsWith<IllegalArgumentException> {
                KggDatabase.applyAndPersistMasterKey("short", rotatedDb, persistToOsEnv = false)
            }
            assertFailsWith<IllegalArgumentException> {
                KggDatabase.applyAndPersistMasterKey("00112233445566778899aabbccddeeff", rotatedDb, persistToOsEnv = false)
            }
            assertNull(KggDatabase.runtimeMasterKeyHex)

            // Apply matching rotated key (with spaces/uppercase)
            val saved = KggDatabase.applyAndPersistMasterKey(rotatedHexWithSpaces, rotatedDb, persistToOsEnv = false)
            assertEquals(rotatedHexNormalized, saved.normalizedHex)
            assertEquals(1, saved.keyCount)
            assertEquals(rotatedHexNormalized, KggDatabase.runtimeMasterKeyHex)
            assertEquals(rotatedHexNormalized, System.getProperty(KggDatabase.MASTER_KEY_ENV))
            assertEquals(ekey, KggDatabase.lookupEkey(audioHash, rotatedDb))
        } finally {
            KggDatabase.runtimeMasterKeyHex = prevRuntimeKey
            if (prevProp == null) {
                System.clearProperty(KggDatabase.MASTER_KEY_ENV)
            } else {
                System.setProperty(KggDatabase.MASTER_KEY_ENV, prevProp)
            }
            KggDatabase.clearCache()
            dir.deleteRecursively()
        }
    }

    @Test
    fun kgmDecoderDelegatesMode5ToKggDecoder() {
        val dir = Files.createTempDirectory("musicunlock-kgm-mode5").toFile()
        val prevOverride = KggDecoder.overrideDbPath
        try {
            val plainSqlite = dir.resolve("plain.sqlite")
            val dbFile = dir.resolve("KGMusicV3.db")
            val audioHash = "11223344556677889900aabbccddeeff"
            val ekey = String(load("mflac_rc4_key_raw.bin"), StandardCharsets.US_ASCII)

            DriverManager.getConnection("jdbc:sqlite:${plainSqlite.absolutePath}").use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("PRAGMA page_size = 1024")
                    stmt.execute("CREATE TABLE ShareFileItems (EncryptionKeyId TEXT, EncryptionKey TEXT)")
                    stmt.execute("INSERT INTO ShareFileItems VALUES ('$audioHash', '$ekey')")
                }
            }
            Files.write(dbFile.toPath(), encryptKugouDb(Files.readAllBytes(plainSqlite.toPath())))
            KggDatabase.clearCache()
            KggDecoder.overrideDbPath = dbFile.absolutePath

            val mode5Kgm = buildKggContainer(audioHash, "flac", load("mflac_rc4_raw.bin"))
            val kgmFile = dir.resolve("sample.kgm").apply { writeBytes(mode5Kgm) }
            val legacyHeader = ByteArray(0x2C).apply {
                for (i in 0 until 16) this[i] = KgmDecoder.KGM_HEADER[i].toByte()
                writeUInt32LE(this, 0x10, 0x2CL)
            }
            val legacyFile = dir.resolve("legacy.kgm").apply { writeBytes(legacyHeader) }

            assertTrue(KgmDecoder.isMode5(mode5Kgm))
            assertTrue(KgmDecoder.isMode5File(kgmFile))
            assertTrue(!KgmDecoder.isMode5File(legacyFile))

            val decoded = KgmDecoder.decode(mode5Kgm, "sample.kgm")
            assertEquals("flac", decoded.ext)
            assertEquals("flac", KgmDecoder.outputExtension(mode5Kgm, "sample.kgm"))
            assertContentEquals(load("mflac_rc4_target.bin"), decoded.data)
        } finally {
            KggDecoder.overrideDbPath = prevOverride
            KggDatabase.clearCache()
            dir.deleteRecursively()
        }
    }

    private fun buildKggContainer(audioHash: String, extHint: String, body: ByteArray): ByteArray {
        val headerLen = 1024
        val out = ByteArray(headerLen + body.size)
        for (i in 0 until 16) {
            out[i] = musicunlock.core.KgmDecoder.KGM_HEADER[i].toByte()
        }
        writeUInt32LE(out, 0x10, headerLen.toLong())
        writeUInt32LE(out, 0x14, 5L)
        val hashBytes = audioHash.toByteArray(StandardCharsets.US_ASCII)
        writeUInt32LE(out, 0x44, hashBytes.size.toLong())
        System.arraycopy(hashBytes, 0, out, 0x48, hashBytes.size)
        val extBytes = extHint.toByteArray(StandardCharsets.US_ASCII)
        writeUInt32LE(out, 0x68, extBytes.size.toLong())
        System.arraycopy(extBytes, 0, out, 0x6C, extBytes.size)
        System.arraycopy(body, 0, out, headerLen, body.size)
        return out
    }

    private fun encryptKugouDb(
        plainSqlite: ByteArray,
        masterKey: ByteArray = byteArrayOf(
            0x1D, 0x61, 0x31, 0x45, 0xB2.toByte(), 0x47, 0xBF.toByte(), 0x7F,
            0x3D, 0x18, 0x96.toByte(), 0x72, 0x14, 0x4F, 0xE4.toByte(), 0xBF.toByte(),
        ),
    ): ByteArray {
        val pageSize = 1024
        require(plainSqlite.size % pageSize == 0)
        val out = plainSqlite.copyOf()
        val pages = out.size / pageSize

        // Page 1: encrypt bytes 0x10..0x400, save plaintext 0x10..0x18 back at 0x10..0x18 and encrypted 0x10..0x18 at 0x08..0x10
        val plainHdr10 = out.copyOfRange(0x10, 0x18)
        val enc1 = aesCbcEncrypt(out.copyOfRange(0x10, pageSize), deriveKey(1, masterKey), deriveIv(1))
        val swapped08 = enc1.copyOfRange(0, 8)
        System.arraycopy(enc1, 0, out, 0x10, enc1.size)
        System.arraycopy(swapped08, 0, out, 0x08, 8)
        System.arraycopy(plainHdr10, 0, out, 0x10, 8)

        for (pageNo in 2..pages) {
            val offset = (pageNo - 1) * pageSize
            val enc = aesCbcEncrypt(out.copyOfRange(offset, offset + pageSize), deriveKey(pageNo, masterKey), deriveIv(pageNo))
            System.arraycopy(enc, 0, out, offset, pageSize)
        }
        return out
    }

    private fun deriveKey(pageNo: Int, masterKey: ByteArray): ByteArray {
        val buf = ByteArray(24)
        System.arraycopy(masterKey, 0, buf, 0, 16)
        writeUInt32LE(buf, 16, pageNo.toLong())
        writeUInt32LE(buf, 20, 0x546C4173L)
        return MessageDigest.getInstance("MD5").digest(buf)
    }

    private fun deriveIv(pageNo: Int): ByteArray {
        val iv = ByteArray(16)
        var seed = (pageNo.toLong() + 1L) and 0xFFFFFFFFL
        for (i in 0 until 16 step 4) {
            val left = (seed * 0x9EF4L) and 0xFFFFFFFFL
            val right = ((seed / 0xCE26L) * 0x7FFFFF07L) and 0xFFFFFFFFL
            val value = (left - right) and 0xFFFFFFFFL
            seed = if ((value and 0x80000000L) == 0L) value else (value + 0x7FFFFF07L) and 0xFFFFFFFFL
            writeUInt32LE(iv, i, seed)
        }
        return MessageDigest.getInstance("MD5").digest(iv)
    }

    private fun aesCbcEncrypt(plain: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(plain)
    }

    private fun writeUInt32LE(b: ByteArray, off: Int, value: Long) {
        b[off] = (value and 0xFFL).toByte()
        b[off + 1] = ((value ushr 8) and 0xFFL).toByte()
        b[off + 2] = ((value ushr 16) and 0xFFL).toByte()
        b[off + 3] = ((value ushr 24) and 0xFFL).toByte()
    }
}
