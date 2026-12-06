package com.samanramezani.dina

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.samanramezani.dina.agent.AgentLogStore
import com.samanramezani.dina.ui.DinaAgentScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        AgentLogStore.installCrashHandler(applicationContext)
        super.onCreate(savedInstanceState)
        setContent { DinaAgentScreen(applicationContext) }
    }
}
