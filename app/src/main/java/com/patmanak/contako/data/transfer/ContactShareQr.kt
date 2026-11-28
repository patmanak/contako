package com.patmanak.contako.data.transfer

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.WriterException
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.patmanak.contako.domain.model.ContactValue
import com.patmanak.contako.domain.model.ContactValueKind

internal fun defaultShareValueIds(values: List<ContactValue>): Set<String> = values.filter {
    it.kind == ContactValueKind.EMAIL || it.kind == ContactValueKind.PHONE
}.mapTo(mutableSetOf(), ContactValue::id)

internal object ContactShareQr {
    // Even an all-numeric version 40-L symbol cannot exceed this size. ZXing decides actual capacity.
    private const val ABSOLUTE_MAX_CHARACTERS = 7089

    fun encode(vcard: String): BitMatrix? {
        if (vcard.isEmpty() || vcard.length > ABSOLUTE_MAX_CHARACTERS) return null
        return try {
            QRCodeWriter().encode(vcard, BarcodeFormat.QR_CODE, 0, 0, mapOf(
                EncodeHintType.CHARACTER_SET to "UTF-8",
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
                EncodeHintType.MARGIN to 4,
            ))
        } catch (_: WriterException) {
            null
        }
    }
}
