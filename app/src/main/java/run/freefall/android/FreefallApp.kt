package run.freefall.android

import android.app.Application
import run.freefall.android.agent.AgentCoordinator

class FreefallApp : Application() {
    lateinit var coordinator: AgentCoordinator
        private set

    override fun onCreate() {
        super.onCreate()
        coordinator = AgentCoordinator(this)
    }
}
