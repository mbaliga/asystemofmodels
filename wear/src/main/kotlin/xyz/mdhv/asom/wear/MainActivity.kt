package xyz.mdhv.asom.wear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import xyz.mdhv.asom.wear.ui.WearApp
import xyz.mdhv.asom.wear.ui.theme.WearTheme

/** Standalone Wear OS entry point: Status, Models, Devices, About. */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            WearTheme {
                WearApp(WearServiceLocator.host)
            }
        }
    }
}
