package com.patmanak.contako.data.transfer

import android.content.Context
import android.content.Intent
import android.provider.OpenableColumns
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileNotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ContactShareFilesDeviceTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val vcard = "BEGIN:VCARD\r\nVERSION:4.0\r\nFN:Fixture\r\nEND:VCARD\r\n"

    @Test fun fileIsReadOnlyAndIndividuallyGrantedWithGenericNameAndFiniteLifetime() {
        val uri = ContactShareFiles.create(context, ContactShareFiles.currentGeneration(), vcard)
        val resolver = context.contentResolver
        val intent = ContactShareFiles.intent(uri)
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals(ContactShareFiles.MIME_TYPE, intent.type)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags)
        assertEquals(uri, intent.clipData?.getItemAt(0)?.uri)
        assertNull(intent.getStringExtra(Intent.EXTRA_TEXT))
        assertFalse(uri.toString().contains("Fixture"))
        assertEquals(vcard, resolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() })
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null).use { cursor ->
            assertNotNull(cursor)
            assertTrue(cursor!!.moveToFirst())
            assertEquals("contact.vcf", cursor.getString(0))
        }
        assertThrows(SecurityException::class.java) { resolver.openFileDescriptor(uri, "rw")?.close() }
        val file = File(File(context.cacheDir, "contact-share"), requireNotNull(uri.lastPathSegment))
        assertTrue(file.setLastModified(System.currentTimeMillis() - ContactShareFiles.LIFETIME_MILLIS - 1000))
        assertThrows(FileNotFoundException::class.java) { resolver.openInputStream(uri)?.close() }
        assertFalse(file.exists())
    }

    @Test fun signOutRemovesBeforeAnyFurtherReadsAndRejectsAnOldPendingWriter() {
        val (generation, uri) = synchronized(ContactShareFiles) {
            assumeTrue("The cache must be isolated for this sign-out test",
                File(context.cacheDir, "contact-share").listFiles().isNullOrEmpty())
            val current = ContactShareFiles.currentGeneration()
            val created = ContactShareFiles.create(context, current, vcard)
            ContactShareFiles.clear(context)
            current to created
        }
        assertThrows(FileNotFoundException::class.java) { context.contentResolver.openInputStream(uri)?.close() }
        assertThrows(IllegalStateException::class.java) { ContactShareFiles.create(context, generation, vcard) }
    }
}
