package com.scenecue.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import com.scenecue.SceneCueApp
import com.scenecue.ui.live.LiveScreen
import com.scenecue.ui.live.LiveViewModel

@Composable
fun SceneCueRoot() {
    val context = LocalContext.current
    val app = context.applicationContext as SceneCueApp
    val liveViewModelFactory = remember(app) { LiveViewModel.Factory(app, app.container) }
    val liveViewModel: LiveViewModel = viewModel(factory = liveViewModelFactory)
    LiveScreen(viewModel = liveViewModel)
}
