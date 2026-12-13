package io.github.bierdav.quay

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.viewmodel.compose.viewModel
import quay.ui.shared.home.HomeViewModel
import quay.ui.tv.QuayTvApp

class TvActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val libraryRepository = (application as QuayApplication).profileHost.libraryRepository
        setContent {
            val homeViewModel: HomeViewModel = viewModel { HomeViewModel(libraryRepository) }
            QuayTvApp(homeViewModel = homeViewModel)
        }
    }
}
