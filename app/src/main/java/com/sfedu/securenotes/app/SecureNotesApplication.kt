package com.sfedu.securenotes.app

import android.app.Application

class SecureNotesApplication : Application() {
    internal val container = AppContainer()
}
