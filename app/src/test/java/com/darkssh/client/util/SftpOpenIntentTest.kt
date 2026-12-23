package com.darkssh.client.util

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class SftpOpenIntentTest {
    private val uri = Uri.parse("content://com.darkssh.client.fileprovider/sftp_open/1/id/app.apk")

    @Test
    fun `apk opens the installer directly with read access to the file`() {
        val intent = SftpOpenFileUtils.openIntent(uri, "app.apk")

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertEquals(uri, intent.data)
        assertEquals(uri, intent.clipData?.getItemAt(0)?.uri)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test
    @Suppress("DEPRECATION")
    fun `other files still go through the chooser with read access`() {
        val chooser = SftpOpenFileUtils.openIntent(uri, "notes.md")

        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertTrue(chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val target = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull(target)
        assertEquals(Intent.ACTION_VIEW, target?.action)
        assertEquals("text/markdown", target?.type)
    }

    @Test
    fun `consent is needed only for an apk while installs are not allowed`() {
        assertTrue(SftpOpenFileUtils.needsInstallConsent(contextThatCanInstall(false), "app.apk"))
        assertFalse(SftpOpenFileUtils.needsInstallConsent(contextThatCanInstall(true), "app.apk"))
    }

    @Test
    fun `other files never query the install permission`() {
        val packageManager = mock<PackageManager>()
        val context = mock<Context> { on { this.packageManager } doReturn packageManager }

        assertFalse(SftpOpenFileUtils.needsInstallConsent(context, "notes.md"))
        verify(packageManager, never()).canRequestPackageInstalls()
    }

    private fun contextThatCanInstall(allowed: Boolean): Context {
        val packageManager = mock<PackageManager> { on { canRequestPackageInstalls() } doReturn allowed }
        return mock { on { this.packageManager } doReturn packageManager }
    }
}
