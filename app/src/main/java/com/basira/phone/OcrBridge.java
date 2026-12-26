package com.basira.phone;

import com.googlecode.tesseract.android.TessBaseAPI;

/**
 * Java on purpose.
 *
 * Kotlin renames a Java getter to a synthetic property, and the name it picks for getUTF8Text() is
 * not the one you would guess. One small Java call keeps the reader readable and the build honest.
 */
final class OcrBridge {
    private OcrBridge() {
    }

    static String text(TessBaseAPI api) {
        return api.getUTF8Text();
    }
}
