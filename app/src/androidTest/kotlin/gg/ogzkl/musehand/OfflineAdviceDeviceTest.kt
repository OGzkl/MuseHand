package gg.ogzkl.musehand

import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.link.GadgetTools
import gg.ogzkl.musehand.core.link.DeviceGuide
import androidx.test.platform.app.InstrumentationRegistry
import android.os.Bundle
import org.junit.Assert.*
import org.junit.Test

class OfflineAdviceDeviceTest {
    @Test fun pageIdentityAndTransport() {
        val n=ScreenItem("test",0.0,0.0,30.0,40.0,app="demo",windowId=1)
        val s=ScreenSnapshot(300.0,600.0,listOf(n),"demo",activeWindow=1)
        assertNotEquals(TreeSignature.of(s),TreeSignature.of(s.copy(items=listOf(n.copy(enabled=false)))))
        assertTrue(s.prepareAdvice())
        assertFalse(s.copy(incomplete=true).prepareAdvice())
        val q=gg.ogzkl.musehand.link.InboundFrames(1,8)
        val packet=okio.ByteString.of(1,2)
        assertTrue(q.offer(packet))
        assertFalse(q.offer(packet))
    }

    @Test fun exactOcrRegion() {
        val bitmap=android.graphics.Bitmap.createBitmap(540,1200,android.graphics.Bitmap.Config.ARGB_8888)
        try {
            val region=requireNotNull(OcrRegion.parse(null,540,1200))
            val before=gg.ogzkl.musehand.a11y.NativeVision.fingerprint(bitmap,region)
            bitmap.setPixel(17,19,android.graphics.Color.RED)
            assertFalse(before.contentEquals(gg.ogzkl.musehand.a11y.NativeVision.fingerprint(bitmap,region)))
        } finally { bitmap.recycle() }
    }

    @Test fun scaledHardwareFrame() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT>=29)
        val scaler=gg.ogzkl.musehand.a11y.FrameScaler()
        val src=android.graphics.Bitmap.createBitmap(256,256,android.graphics.Bitmap.Config.ARGB_8888)
        try {
            for(color in listOf(android.graphics.Color.RED,android.graphics.Color.BLUE)) {
                src.eraseColor(color)
                val hardware=requireNotNull(src.copy(android.graphics.Bitmap.Config.HARDWARE,false))
                try {
                    val dst=requireNotNull(scaler.scale(hardware,63,63))
                    try { assertEquals(color,dst.getPixel(30,30)) } finally { dst.recycle() }
                } finally { hardware.recycle() }
            }
        } finally { scaler.release();src.recycle() }
    }
    @Test fun periodicTextOnly() {
        val clock=gg.ogzkl.musehand.a11y.PeriodicClock()
        repeat(4) { assertEquals(it==3,clock.update("clock","01:0$it",it*1000L)) }
        assertFalse(clock.update("clock","01:04",3050L))
        assertFalse(clock.update("other","01:04",4000L))
        for(text in listOf("29.99","8.5","50%","39","00:00"))
            assertFalse(clock.update("clock",text,5000L))
    }
    @Test fun offlineIntentAndRegistration() {
        assertEquals(NoteIntent.COMPARE,NoteIntent.parse("去笔记核对之前记录的内容，不修改旧笔记"))
        assertEquals(NoteIntent.CREATE,NoteIntent.parse("将前20记录到笔记里"))
        assertTrue(GadgetTools.names.containsAll(listOf("phone.run","phone.read_list","phone.swipe")))
        assertTrue(DeviceGuide.text.length<3000)
        val bytes=GadgetTools.commands.toString().toByteArray().size
        InstrumentationRegistry.getInstrumentation().sendStatus(2,Bundle().apply {
            putString("offline","commands_v2_bytes=$bytes guide_bytes="+DeviceGuide.text.toByteArray().size)
        })
    }
}
