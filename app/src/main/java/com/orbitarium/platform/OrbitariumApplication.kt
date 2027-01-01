package com.orbitarium.platform

import android.app.Application
import com.orbitarium.data.repository.SharedPrefsProgressRepository
import com.orbitarium.engine.OrbitRuntime
import com.orbitarium.mainApp
import com.pico.spatial.ui.foundation.dsl.launch

class OrbitariumApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        OrbitRuntime.engine.attachRepository(SharedPrefsProgressRepository(this))
        launch(::mainApp)
    }
}
