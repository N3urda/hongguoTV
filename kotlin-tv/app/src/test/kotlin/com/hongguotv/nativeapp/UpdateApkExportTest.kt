package com.hongguotv.nativeapp

import com.hongguotv.core.AppUpdate
import com.hongguotv.core.UpdateFiles
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23])
class UpdateApkExportTest {
    private fun update(bytes: ByteArray) = AppUpdate(100, "1.0.0", 23, "kotlin-v1.0.0",
        "hongguotv-kotlin-1.0.0-android6.apk", bytes.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, "更新")

    @Test fun savedPackageIsCompleteNamedAndCanBeReusedOutsideTheApp() {
        val root = Files.createTempDirectory("apk-export").toFile()
        try {
            val source = File(root, "private.apk").apply { writeText("verified APK fixture") }
            val metadata = update(source.readBytes())
            val saved = UpdateApkExport.saveLegacy(source, File(root, "Download"), metadata)
            assertEquals(metadata.fileName, saved.name)
            assertTrue(UpdateFiles.verify(saved, metadata))
            source.delete()
            assertTrue(saved.isFile)
        } finally { root.deleteRecursively() }
    }

    @Test fun invalidOrInterruptedCopyKeepsTheExistingPackageAndRemovesPartialFile() {
        val root = Files.createTempDirectory("apk-export").toFile()
        try {
            val source = File(root, "private.apk").apply { writeText("bad") }
            val metadata = update("good".toByteArray())
            val existing = File(root, metadata.fileName).apply { writeText("existing") }
            assertThrows(IOException::class.java) { UpdateApkExport.saveLegacy(source, root, metadata) }
            assertEquals("existing", existing.readText())
            assertFalse(File(root, metadata.fileName + ".part").exists())
            source.writeText("good")
            Thread.currentThread().interrupt()
            try {
                assertThrows(IOException::class.java) { UpdateApkExport.saveLegacy(source, root, metadata) }
            } finally { Thread.interrupted() }
            assertEquals("existing", existing.readText())
            assertFalse(File(root, metadata.fileName + ".part").exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun persistedMetadataRetainsTheExactAndroidVariantAndIntegrityFields() {
        val metadata = update("package".toByteArray())
        assertEquals(metadata, AppUpdate.parse(AppUpdater.cachedUpdate(metadata), 23))
        val legacy = metadata.copy(minSdk = 21, fileName = metadata.fileName.replace("android6", "android5"))
        assertEquals(legacy, AppUpdate.parse(AppUpdater.cachedUpdate(legacy), 22))
    }
}
