package com.jeerovan.comfer.notes

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LargeGalleryImportTest {
    @Test fun importedImagesCanExceedFormerParentLimit() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        org.junit.Assume.assumeTrue(ctx.packageName.endsWith(".notificationtest"))
        val store = NotesStore(NotesDatabase.get(ctx))
        val scope=com.jeerovan.comfer.LauncherEnrollment(ctx,com.jeerovan.comfer.PlayBillingAccount(ctx)).creationScope()
        if(scope!=null) {
            // An enrolled runner may publish the fixture. Opt in only on the
            // isolated account that already has the supplied synthetic note.
            val fixture=InstrumentationRegistry.getArguments().getString("photo")
            org.junit.Assume.assumeTrue(fixture!=null && runBlocking {
                store.dao.syncHead(scope,fixture)?.cloudRevision?.let { it>0 }==true
            })
        }
        val image = File.createTempFile("gallery-", ".jpg", ctx.cacheDir)
        val marker = "Comfer QA gallery " + java.util.UUID.randomUUID()
        val intent = Intent(ctx, NotesActivity::class.java).setAction(Intent.ACTION_SEND)
            .setType("text/plain").putExtra(Intent.EXTRA_TEXT, marker)
        try {
            val random = Random(93)
            val size = 600
            val bitmap = Bitmap.createBitmap(IntArray(size*size) { random.nextInt() or android.graphics.Color.BLACK },
                size, size, Bitmap.Config.ARGB_8888)
            try { image.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG,95,it)) } }
            finally { bitmap.recycle() }
            ActivityScenario.launch<NotesActivity>(intent).use { activity ->
                lateinit var model: NotesViewModel
                activity.onActivity { model = ViewModelProvider(it)[NotesViewModel::class.java] }
                fun awaitState(condition: () -> Boolean) {
                    val until = android.os.SystemClock.elapsedRealtime()+30000L
                    while (android.os.SystemClock.elapsedRealtime()<until) {
                        var done = false
                        activity.onActivity { done = condition() }
                        if (done) return
                        Thread.sleep(100)
                    }
                    error("Timed out waiting for the gallery editor")
                }
                awaitState { model.ready && model.body.text.contains(marker) }
                lateinit var id: String
                activity.onActivity { id = requireNotNull(model.draft).note.id }
                val uri = Uri.fromFile(image)
                val count = 1_000_000 / NotesImages.read(ctx,uri).jpeg.length + 1
                for (i in 1..count) {
                    activity.onActivity { model.queueImage(uri) }
                    awaitState { !model.importingImage && (model.images.size == i || model.error!=null) }
                    activity.onActivity { assertEquals("Gallery import $i",i,model.images.size) }
                }
                val saved = runBlocking { requireNotNull(store.note(id)) }
                assertEquals(count,saved.content.images.size)
                assertTrue(saved.content.images.sumOf { it.jpeg.length }>1_000_000)
                assertTrue(saved.content.images.all { it.offset!=null })
            }
        } finally { image.delete() }
    }
}
