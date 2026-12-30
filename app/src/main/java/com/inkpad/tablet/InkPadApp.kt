package com.inkpad.tablet

import android.app.Application
import com.inkpad.tablet.data.InkDatabase

class InkPadApp : Application() {
    val database: InkDatabase by lazy { InkDatabase.getInstance(this) }
}
