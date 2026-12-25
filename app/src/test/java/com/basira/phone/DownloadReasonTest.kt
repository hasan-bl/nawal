package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Test

/** A download that stops must say why, in words he can act on. */
class DownloadReasonTest {

    @Test
    fun aMissingFileIsNotAnInternetProblem() {
        val line = "download: update gave up: http 404"
        println("TRACE " + Downloader.reasonAr(line))
        assertEquals("الملف غير موجود على الخادم.", Downloader.reasonAr(line))
    }

    @Test
    fun aBrokenFileIsNotASlowConnection() {
        assertEquals("الملف نزل تالفاً.", Downloader.reasonAr("download: model gave up: hash mismatch"))
    }

    @Test
    fun aShortFileSaysItStoppedShort() {
        assertEquals("التنزيل توقف قبل أن يكتمل.", Downloader.reasonAr("download: update gave up: size 1024 of 9000"))
    }

    @Test
    fun noNetworkIsSaidPlainly() {
        assertEquals("لا يوجد اتصال بالإنترنت.", Downloader.reasonAr("download: model attempt 1 threw UnknownHostException: x"))
    }

    @Test
    fun aServerThatRefusesIsSaidPlainly() {
        assertEquals("الخادم لا يستجيب الآن.", Downloader.reasonAr("download: update try=1 code=http 503"))
    }

    @Test
    fun nothingAtAllStillGetsASentence() {
        assertEquals("لم يصل شيء من الخادم.", Downloader.reasonAr(""))
        assertEquals("توقف التنزيل.", Downloader.reasonAr("something unexpected"))
    }
}
