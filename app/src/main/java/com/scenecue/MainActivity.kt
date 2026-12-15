package com.scenecue

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.scenecue.ui.SceneCueRoot
import com.scenecue.ui.theme.SceneCueTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SceneCueTheme {
                SceneCueRoot()
            }
        }
    }
}
