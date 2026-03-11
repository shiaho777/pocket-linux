package dev.pocketlinux

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import dev.pocketlinux.core.BootstrapManager
import dev.pocketlinux.ui.navigation.PocketLinuxNavHost
import dev.pocketlinux.ui.theme.PocketLinuxTheme

class MainActivity : ComponentActivity() {
    
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        
        // Check if bootstrap is installed
        val bootstrapManager = BootstrapManager(this)
        val needsSetup = bootstrapManager.checkBootstrap().needsInstallation
        val launchSystemId = intent?.getStringExtra("LAUNCH_SYSTEM_ID")
        
        setContent {
            PocketLinuxTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    PocketLinuxNavHost(
                        startWithSetup = needsSetup,
                        launchSystemId = launchSystemId
                    )
                }
            }
        }
    }
}
