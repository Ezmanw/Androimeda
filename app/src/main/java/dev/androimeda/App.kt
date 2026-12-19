package dev.androimeda

import android.app.Application
import dev.androimeda.data.InstanceRepository

class App : Application() {
    val repo by lazy { InstanceRepository(this) }
}
