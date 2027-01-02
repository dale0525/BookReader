package io.legado.app.service

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ReadAloudPreCacheRecordFilterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `zero byte explicit download file is not written to audio cache ledger`() {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        val empty = tempFolder.newFile("empty.mp3")
        assertFalse(shouldRecordPreCacheAudioCache(empty))
    }

    @Test
    fun `non empty cache file is recorded`() {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        val file = tempFolder.newFile("real.mp3")
        file.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertTrue(shouldRecordPreCacheAudioCache(file))
    }
}
