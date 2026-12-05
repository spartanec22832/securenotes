package com.sfedu.securenotes.crypto.api

data class CryptoComponents(
    val notes: NoteCryptoService,
    val attachments: AttachmentCryptoService,
    val keys: KeyAdministration
)
